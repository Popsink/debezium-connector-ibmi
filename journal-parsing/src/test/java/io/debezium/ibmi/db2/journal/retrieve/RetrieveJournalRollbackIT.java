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
 * A rolled back transaction comes with its rollback entry ({@code C.RB}), which is what lets a
 * transaction-buffered source drop the rows it buffered for it. Without it the transaction stays
 * buffered, with its rows, until the task restarts.
 *
 * <p>
 * Needs {@code ISERIES_HOST}, {@code ISERIES_USER}, {@code ISERIES_PASSWORD} and {@code ISERIES_SCHEMA},
 * with at least one table of the schema journaled: the test creates {@code TXRBK}, journals it to the
 * same journal, and drops it afterwards.
 * </p>
 */
class RetrieveJournalRollbackIT {
    private static final Logger log = LoggerFactory.getLogger(RetrieveJournalRollbackIT.class);

    private static final String TABLE = "TXRBK";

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
        create();
        startJournaling(journal);
    }

    @AfterAll
    static void cleanup() {
        if (sqlConnect != null) {
            try (Statement stmt = sqlConnect.connection().createStatement()) {
                stmt.executeUpdate(String.format("DROP TABLE %s.%s", schema, TABLE));
            }
            catch (final SQLException e) {
                log.warn("could not drop {}.{}", schema, TABLE, e);
            }
        }
    }

    record Entry(JournalEntryType type, BigInteger commitCycle) {
    }

    @Test
    void aRolledBackTransactionComesWithItsRollbackEntry() throws Exception {
        final JournalInfo journal = retrieval.getJournal(as400Connect.connection(), schema, TABLE);
        final JournalProcessedPosition from = new JournalProcessedPosition(retrieval.getCurrentPosition(as400Connect.connection(), journal),
                Instant.now(), true);

        final Connection connection = sqlConnect.connection();
        connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        connection.setAutoCommit(false);
        try {
            insert(1);
            insert(2);
            connection.rollback();
            // a committed one after it, which the read waits for
            insert(3);
            connection.commit();
        }
        finally {
            connection.setAutoCommit(true);
        }

        final List<Entry> entries = read(journal, from);
        log.info("entries: {}", entries);

        final List<Entry> rows = entries.stream().filter(e -> e.type() == JournalEntryType.ADD_ROW1 || e.type() == JournalEntryType.ADD_ROW2).toList();
        assertEquals(3, rows.size(), () -> "the two rolled back inserts and the committed one, got " + entries);
        final BigInteger rolledBack = rows.get(0).commitCycle();
        assertEquals(rolledBack, rows.get(1).commitCycle(), "both rolled back inserts in one commit cycle");

        final int rollback = entries.indexOf(new Entry(JournalEntryType.ROLLBACK, rolledBack));
        assertTrue(rollback > entries.indexOf(rows.get(1)), () -> "a rollback entry for " + rolledBack + " after its rows, got " + entries);
        assertEquals(-1, entries.indexOf(new Entry(JournalEntryType.END_COMMIT, rolledBack)), "and no end commit for it");
    }

    /**
     * Reads from {@code from} unfiltered, as a transaction-buffered source does, until the committed
     * insert's transaction has ended.
     */
    private static List<Entry> read(JournalInfo journal, JournalProcessedPosition from) throws Exception {
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(as400Connect).withTextFactory(textFactory)
                .withJournalInfo(journal).withServerFiltering(false).build();
        final RetrieveJournal rj = new RetrieveJournal(config, retrieval);
        final JournalProcessedPosition position = new JournalProcessedPosition(from);
        final List<Entry> entries = new ArrayList<>();
        // journal entries are not available straight away, and on a caching journal not for a while
        for (int i = 0; i < 600 && !committedInsertEnded(entries); i++) {
            final RetrievalState state = rj.retrieveJournal(position);
            while (state.hasData() && rj.nextEntry()) {
                final EntryHeader header = rj.getEntryHeader();
                if (header.getJournalCode() == 'C' || (TABLE.equals(header.getFile()) && schema.equals(header.getLibrary()))) {
                    entries.add(new Entry(header.getJournalEntryType(), header.getCommitCycle()));
                }
                position.setPosition(rj.getPosition());
            }
            if (state != RetrievalState.MoreDataAvailable) {
                Thread.sleep(100);
            }
        }
        assertTrue(committedInsertEnded(entries), () -> "the committed insert's transaction never ended: " + entries);
        return entries;
    }

    private static boolean committedInsertEnded(List<Entry> entries) {
        final List<Entry> rows = entries.stream().filter(e -> e.type() == JournalEntryType.ADD_ROW1 || e.type() == JournalEntryType.ADD_ROW2).toList();
        return rows.size() >= 3 && entries.contains(new Entry(JournalEntryType.END_COMMIT, rows.get(2).commitCycle()));
    }

    private static void insert(int id) throws SQLException {
        try (var ps = sqlConnect.connection().prepareStatement(String.format("INSERT INTO %s.%s (ID) VALUES (?)", schema, TABLE))) {
            ps.setInt(1, id);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private static void create() throws SQLException {
        try (Statement stmt = sqlConnect.connection().createStatement()) {
            try {
                stmt.executeUpdate(String.format("DROP TABLE %s.%s", schema, TABLE));
            }
            catch (final SQLException e) {
                log.debug("{}.{} did not exist", schema, TABLE);
            }
            stmt.executeUpdate(String.format("CREATE TABLE %s.%s (ID INT NOT NULL PRIMARY KEY)", schema, TABLE));
        }
    }

    private static void startJournaling(String[] journal) throws Exception {
        final String command = String.format("STRJRNPF FILE(%s/%s) JRN(%s/%s) IMAGES(*BOTH) OMTJRNE(*NONE)",
                schema, TABLE, journal[0], journal[1]);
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
                    WHERE JOURNALED = 'YES' AND OBJNAME <> ? FETCH FIRST ROW ONLY
                """;
        try (var ps = sqlConnect.connection().prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, TABLE);
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next(), "no journaled table in " + schema + " to take the journal from");
                return new String[]{ rs.getString(1).trim(), rs.getString(2).trim() };
            }
        }
    }
}
