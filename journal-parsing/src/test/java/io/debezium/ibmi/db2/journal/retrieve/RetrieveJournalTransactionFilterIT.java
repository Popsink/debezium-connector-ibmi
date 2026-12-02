/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400;
import com.ibm.as400.access.AS400Message;
import com.ibm.as400.access.CommandCall;

import io.debezium.ibmi.db2.journal.data.types.As400TextFactory;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.EntryHeader;
import io.debezium.ibmi.db2.journal.test.TestConnector;

/**
 * A transaction-buffered source reads its journal filtered on its files, like every other source, and
 * still gets every transaction boundary (data-plane#6799). Two tables on the same journal are written
 * under commitment control; the read captures one of them. Its rows arrive between their transaction's
 * start and end commit entries, the other table's rows are never retrieved, and the read transfers fewer
 * bytes than the unfiltered read transaction-buffered sources used to make.
 *
 * <p>
 * Needs {@code ISERIES_HOST}, {@code ISERIES_USER}, {@code ISERIES_PASSWORD} and {@code ISERIES_SCHEMA},
 * with at least one table of the schema journaled: the test creates {@code TXCAPT} and {@code TXOTHER},
 * journals them to the same journal, and drops them afterwards.
 * </p>
 */
class RetrieveJournalTransactionFilterIT {
    private static final Logger log = LoggerFactory.getLogger(RetrieveJournalTransactionFilterIT.class);

    private static final String CAPTURED = "TXCAPT";
    private static final String OTHER = "TXOTHER";
    /** rows written to the uncaptured table by the bulk transaction, enough to tell the reads apart by size */
    private static final int OTHER_ROWS = 200;
    private static final Set<JournalEntryType> ROWS = Set.of(JournalEntryType.ADD_ROW1, JournalEntryType.ADD_ROW2,
            JournalEntryType.BEFORE_IMAGE, JournalEntryType.AFTER_IMAGE, JournalEntryType.DELETE_ROW);

    private static Connect<AS400, IOException> as400Connect;
    private static Connect<Connection, SQLException> sqlConnect;
    private static As400TextFactory textFactory;
    private static String schema;
    private static JournalInfoRetrieval retrieval;

    @BeforeAll
    static void setup() throws Exception {
        assumeTrue(System.getenv("ISERIES_HOST") != null && System.getenv("ISERIES_PASSWORD") != null,
                "needs ISERIES_HOST, ISERIES_USER, ISERIES_PASSWORD and ISERIES_SCHEMA for a live system");
        final TestConnector connector = new TestConnector();
        as400Connect = connector.getAs400();
        sqlConnect = connector.getJdbc();
        textFactory = connector.getTextFactory();
        schema = connector.getSchema();
        retrieval = new JournalInfoRetrieval(textFactory, 0, 0, 1000);
        final String[] journal = journalOfSchema();
        for (final String table : List.of(CAPTURED, OTHER)) {
            create(table);
            startJournaling(table, journal);
        }
    }

    @AfterAll
    static void cleanup() {
        if (sqlConnect != null) {
            drop(CAPTURED);
            drop(OTHER);
        }
    }

    record Entry(JournalEntryType type, String file, BigInteger commitCycle) {
    }

    record Read(List<Entry> entries, long bytes) {
        List<Entry> rowsOf(String table) {
            return entries.stream().filter(e -> ROWS.contains(e.type()) && table.equals(e.file())).toList();
        }

        long count(JournalEntryType type, BigInteger commitCycle) {
            return entries.stream().filter(e -> e.type() == type && e.commitCycle().equals(commitCycle)).count();
        }

        long count(JournalEntryType type) {
            return entries.stream().filter(e -> e.type() == type).count();
        }
    }

    @Test
    void aTransactionBufferedReadIsFilteredAndKeepsItsTransactionBoundaries() throws Exception {
        final JournalInfo journal = retrieval.getJournal(as400Connect.connection(), schema, CAPTURED);
        final JournalProcessedPosition from = new JournalProcessedPosition(retrieval.getCurrentPosition(as400Connect.connection(), journal),
                Instant.now(), true);

        final Connection connection = sqlConnect.connection();
        connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        connection.setAutoCommit(false);
        try {
            // a transaction on the uncaptured table only
            insert(OTHER, 1, 3);
            connection.commit();
            // one on both: the captured rows, and an uncaptured one inside the same transaction
            insert(CAPTURED, 1, 2);
            insert(OTHER, 10, 1);
            connection.commit();
            // a rolled back one on the uncaptured table
            insert(OTHER, 20, 1);
            connection.rollback();
            // a bulk one on the uncaptured table
            insert(OTHER, 100, OTHER_ROWS);
            connection.commit();
            // a last one on the captured table, which the reads wait for
            insert(CAPTURED, 3, 1);
            connection.commit();
        }
        finally {
            connection.setAutoCommit(true);
        }

        final Read filtered = read(journal, from, true);
        final Read unfiltered = read(journal, from, false);
        log.info("filtered on {}: {} entries, {} bytes; unfiltered: {} entries, {} bytes", CAPTURED, filtered.entries().size(),
                filtered.bytes(), unfiltered.entries().size(), unfiltered.bytes());

        assertEquals(List.of(), filtered.rowsOf(OTHER), "the uncaptured table's rows are never retrieved");
        assertTrue(unfiltered.rowsOf(OTHER).size() >= OTHER_ROWS + 4, "the unfiltered read does retrieve them");

        final List<Entry> captured = filtered.rowsOf(CAPTURED);
        assertEquals(unfiltered.rowsOf(CAPTURED), captured, "the captured rows, as the unfiltered read sees them");
        assertEquals(3, captured.size(), () -> "the three captured rows, got " + filtered.entries());
        for (final Entry row : captured) {
            final BigInteger cycle = row.commitCycle();
            final int at = filtered.entries().indexOf(row);
            final int start = filtered.entries().indexOf(new Entry(JournalEntryType.START_COMMIT, null, cycle));
            final int end = filtered.entries().indexOf(new Entry(JournalEntryType.END_COMMIT, null, cycle));
            assertTrue(start >= 0 && start < at, () -> "start commit of " + cycle + " before " + row + " in " + filtered.entries());
            assertTrue(end > at, () -> "end commit of " + cycle + " after " + row + " in " + filtered.entries());
        }
        // the transactions on the uncaptured table only still show their boundaries: commit entries ignore the file filter
        assertEquals(unfiltered.count(JournalEntryType.END_COMMIT), filtered.count(JournalEntryType.END_COMMIT),
                "every end commit comes through");
        assertTrue(filtered.count(JournalEntryType.END_COMMIT) >= 4, () -> "four commits, got " + filtered.entries());
        assertTrue(filtered.bytes() < unfiltered.bytes(), "the filtered read transfers less");
    }

    /**
     * Reads from {@code from} until the last captured row's transaction has ended, the way a
     * transaction-buffered source does now ({@code filtered}) or did before data-plane#6799.
     */
    private static Read read(JournalInfo journal, JournalProcessedPosition from, boolean filtered) throws Exception {
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(as400Connect).withTextFactory(textFactory)
                .withJournalInfo(journal).withServerFiltering(filtered).withTransactions(true)
                .withIncludeFiles(List.of(new FileFilter(schema, CAPTURED))).build();
        final RetrieveJournal rj = new RetrieveJournal(config, retrieval);
        final JournalProcessedPosition position = new JournalProcessedPosition(from);
        final List<Entry> entries = new ArrayList<>();
        // journal entries are not available straight away, and on a caching journal not for a while
        for (int i = 0; i < 600 && !lastCapturedTransactionEnded(entries); i++) {
            final RetrievalState state = rj.retrieveJournal(position);
            while (state.hasData() && rj.nextEntry()) {
                final EntryHeader header = rj.getEntryHeader();
                final JournalEntryType type = header.getJournalEntryType();
                if (header.getJournalCode() == 'C') {
                    entries.add(new Entry(type, null, header.getCommitCycle()));
                }
                else if (ROWS.contains(type) && schema.equals(header.getLibrary())) {
                    entries.add(new Entry(type, header.getFile(), header.getCommitCycle()));
                }
                position.setPosition(rj.getPosition());
            }
            if (state != RetrievalState.MoreDataAvailable) {
                Thread.sleep(100);
            }
        }
        assertTrue(lastCapturedTransactionEnded(entries), () -> "the last captured transaction never ended: " + entries);
        return new Read(entries, rj.getTotalTransferred());
    }

    private static boolean lastCapturedTransactionEnded(List<Entry> entries) {
        final List<Entry> captured = entries.stream().filter(e -> CAPTURED.equals(e.file())).toList();
        if (captured.size() < 3) {
            return false;
        }
        return entries.contains(new Entry(JournalEntryType.END_COMMIT, null, captured.get(captured.size() - 1).commitCycle()));
    }

    private static void insert(String table, int firstId, int rows) throws SQLException {
        try (var ps = sqlConnect.connection().prepareStatement(String.format("INSERT INTO %s.%s (ID, PAD) VALUES (?, ?)", schema, table))) {
            for (int id = firstId; id < firstId + rows; id++) {
                ps.setInt(1, id);
                ps.setString(2, "row " + id);
                assertEquals(1, ps.executeUpdate());
            }
        }
    }

    private static void create(String table) throws SQLException {
        try (Statement stmt = sqlConnect.connection().createStatement()) {
            try {
                stmt.executeUpdate(String.format("DROP TABLE %s.%s", schema, table));
            }
            catch (final SQLException e) {
                log.debug("{}.{} did not exist", schema, table);
            }
            // a wide row, so the uncaptured table's entries weigh in the bytes transferred
            stmt.executeUpdate(String.format("CREATE TABLE %s.%s (ID INT NOT NULL PRIMARY KEY, PAD CHAR(1000))", schema, table));
        }
    }

    private static void drop(String table) {
        try (Statement stmt = sqlConnect.connection().createStatement()) {
            stmt.executeUpdate(String.format("DROP TABLE %s.%s", schema, table));
        }
        catch (final SQLException e) {
            log.warn("could not drop {}.{}", schema, table, e);
        }
    }

    /** Journals {@code table} to {@code journal}, so both tables share it. */
    private static void startJournaling(String table, String[] journal) throws Exception {
        final String command = String.format("STRJRNPF FILE(%s/%s) JRN(%s/%s) IMAGES(*BOTH) OMTJRNE(*NONE)",
                schema, table, journal[0], journal[1]);
        final CommandCall call = new CommandCall(as400Connect.connection());
        final boolean ok = call.run(command);
        for (final AS400Message message : call.getMessageList()) {
            log.info("{} -> {}", command, message.getText());
        }
        assertTrue(ok, command);
    }

    /** @return the library and name of the journal the schema's other tables are journaled to */
    private static String[] journalOfSchema() throws SQLException {
        final String sql = """
                SELECT JOURNAL_LIBRARY, JOURNAL_NAME FROM TABLE(QSYS2.OBJECT_STATISTICS(?, '*FILE'))
                    WHERE JOURNALED = 'YES' AND OBJNAME NOT IN (?, ?) FETCH FIRST ROW ONLY
                """;
        try (var ps = sqlConnect.connection().prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, CAPTURED);
            ps.setString(3, OTHER);
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next(), "no journaled table in " + schema + " to take the journal from");
                return new String[]{ rs.getString(1).trim(), rs.getString(2).trim() };
            }
        }
    }
}
