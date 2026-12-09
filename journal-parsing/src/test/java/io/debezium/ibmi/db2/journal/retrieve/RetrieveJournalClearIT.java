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
import org.junit.jupiter.api.BeforeEach;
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
 * Every way of emptying a file in one operation journals no row delete, only one file-level entry
 * (Popsink/data-plane#7024): outside commitment control an {@code F.CR}, inside it a {@code D.CG} whose change
 * type says what emptied it. Read through the connector's own server-side filter, so an entry it does not
 * request is missing here too.
 *
 * <p>
 * Needs {@code ISERIES_HOST}, {@code ISERIES_USER}, {@code ISERIES_PASSWORD} and {@code ISERIES_SCHEMA},
 * with at least one table of the schema journaled: the test creates {@code TCLR7024}, journals it to the same
 * journal, and drops it afterwards. Each case first loads {@value #ROWS} rows: below the fast-delete
 * threshold a {@code DELETE} without {@code WHERE} deletes row by row.
 * </p>
 */
class RetrieveJournalClearIT {
    private static final Logger log = LoggerFactory.getLogger(RetrieveJournalClearIT.class);

    private static final String TABLE = "TCLR7024";
    private static final int ROWS = 1200;
    private static final int SENTINEL = -1;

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

    @BeforeEach
    void load() throws SQLException {
        final Connection connection = sqlConnect.connection();
        connection.setAutoCommit(true);
        connection.setTransactionIsolation(Connection.TRANSACTION_NONE);
        try (Statement stmt = connection.createStatement()) {
            stmt.executeUpdate(String.format("DELETE FROM %s.%s", schema, TABLE));
            assertEquals(ROWS, stmt.executeUpdate(String.format(
                    "INSERT INTO %s.%s (ID) WITH N(I) AS (SELECT 1 FROM SYSIBM.SYSDUMMY1 UNION ALL SELECT I + 1 FROM N WHERE I < %d) SELECT I FROM N",
                    schema, TABLE, ROWS)));
        }
    }

    /** @param changeType of a {@code D.CG}, else blank */
    record Entry(JournalEntryType type, BigInteger commitCycle, char changeType) {
        boolean deletesRow() {
            return type == JournalEntryType.DELETE_ROW;
        }
    }

    @Test
    void clrpfmJournalsAMemberClear() throws Exception {
        final List<Entry> entries = afterwards(() -> command(String.format("CLRPFM FILE(%s/%s)", schema, TABLE)));

        assertMemberCleared(entries);
    }

    @Test
    void aFastDeleteOutsideCommitmentControlJournalsAMemberClear() throws Exception {
        final List<Entry> entries = afterwards(() -> outsideCommitmentControl(String.format("DELETE FROM %s.%s", schema, TABLE)));

        assertMemberCleared(entries);
    }

    @Test
    void aTruncateOutsideCommitmentControlJournalsAMemberClear() throws Exception {
        final List<Entry> entries = afterwards(() -> outsideCommitmentControl(String.format("TRUNCATE TABLE %s.%s", schema, TABLE)));

        assertMemberCleared(entries);
    }

    @Test
    void aCommittedFastDeleteJournalsAFileChangeOfType3() throws Exception {
        final List<Entry> entries = afterwards(() -> inTransaction(String.format("DELETE FROM %s.%s", schema, TABLE), true));

        assertFileEmptiedInATransaction(entries, '3', JournalEntryType.END_COMMIT);
    }

    @Test
    void aCommittedTruncateJournalsAFileChangeOfType8() throws Exception {
        final List<Entry> entries = afterwards(() -> inTransaction(String.format("TRUNCATE TABLE %s.%s", schema, TABLE), true));

        assertFileEmptiedInATransaction(entries, '8', JournalEntryType.END_COMMIT);
    }

    @Test
    void aRolledBackFastDeleteJournalsItsFileChangeThenARollback() throws Exception {
        final List<Entry> entries = afterwards(() -> inTransaction(String.format("DELETE FROM %s.%s", schema, TABLE), false));

        assertFileEmptiedInATransaction(entries, '3', JournalEntryType.ROLLBACK);
        assertEquals(ROWS, count(), "the rollback restored every row");
    }

    private static void assertMemberCleared(List<Entry> entries) throws SQLException {
        log.info("entries: {}", entries);
        assertEquals(0, count(), "the operation emptied the table");
        final List<Entry> clears = entries.stream().filter(e -> e.type() == JournalEntryType.MEMBER_CLEARED).toList();
        assertEquals(1, clears.size(), () -> "one member clear, got " + entries);
        assertEquals(BigInteger.ZERO, clears.get(0).commitCycle(), "outside any commit cycle");
        assertTrue(entries.stream().noneMatch(Entry::deletesRow), () -> "and no row delete, got " + entries);
    }

    private static void assertFileEmptiedInATransaction(List<Entry> entries, char changeType, JournalEntryType end) {
        log.info("entries: {}", entries);
        final List<Entry> changes = entries.stream().filter(e -> e.type() == JournalEntryType.FILE_CHANGE).toList();
        assertEquals(1, changes.size(), () -> "one file change, got " + entries);
        final Entry change = changes.get(0);
        assertEquals(changeType, change.changeType(), () -> "change type of " + change);
        assertTrue(change.commitCycle().signum() > 0, () -> "inside a commit cycle: " + change);
        assertTrue(entries.indexOf(new Entry(end, change.commitCycle(), ' ')) > entries.indexOf(change),
                () -> end + " of " + change.commitCycle() + " after the change, got " + entries);
        assertTrue(entries.stream().noneMatch(e -> e.type() == JournalEntryType.MEMBER_CLEARED || e.deletesRow()),
                () -> "neither a member clear nor a row delete, got " + entries);
    }

    interface Operation {
        void run() throws Exception;
    }

    /**
     * The entries of {@code operation} as the connector reads them: server-filtered on the table, with the
     * commit entries a transaction-buffered source asks for. A sentinel insert afterwards marks the end.
     */
    private static List<Entry> afterwards(Operation operation) throws Exception {
        final JournalInfo journal = retrieval.getJournal(as400Connect.connection(), schema, TABLE);
        final JournalProcessedPosition position = new JournalProcessedPosition(retrieval.getCurrentPosition(as400Connect.connection(), journal),
                Instant.now(), true);
        operation.run();
        outsideCommitmentControl(String.format("INSERT INTO %s.%s (ID) VALUES (%d)", schema, TABLE, SENTINEL));

        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(as400Connect).withTextFactory(textFactory)
                .withJournalInfo(journal).withServerFiltering(true).withTransactions(true)
                .withIncludeFiles(List.of(new FileFilter(schema, TABLE))).build();
        final RetrieveJournal rj = new RetrieveJournal(config, retrieval);
        final FileChangeDecoder fileChanges = new FileChangeDecoder();
        final List<Entry> entries = new ArrayList<>();
        // journal entries are not available straight away, and on a caching journal not for a while
        for (int i = 0; i < 600 && !sentinelRead(entries); i++) {
            final RetrievalState state = rj.retrieveJournal(position);
            while (state.hasData() && rj.nextEntry()) {
                final EntryHeader header = rj.getEntryHeader();
                final JournalEntryType type = header.getJournalEntryType();
                if (header.getJournalCode() == 'C') {
                    entries.add(new Entry(type, header.getCommitCycle(), ' '));
                }
                else if (TABLE.equals(header.getFile()) && schema.equals(header.getLibrary())) {
                    final char changeType = type == JournalEntryType.FILE_CHANGE ? rj.decode(fileChanges) : ' ';
                    entries.add(new Entry(type, header.getCommitCycle(), changeType));
                }
                position.setPosition(rj.getPosition());
            }
            if (state != RetrievalState.MoreDataAvailable) {
                Thread.sleep(100);
            }
        }
        assertTrue(sentinelRead(entries), () -> "the sentinel insert never came: " + entries);
        return entries;
    }

    private static boolean sentinelRead(List<Entry> entries) {
        return entries.stream().anyMatch(e -> e.type() == JournalEntryType.ADD_ROW1 || e.type() == JournalEntryType.ADD_ROW2);
    }

    private static void outsideCommitmentControl(String sql) throws SQLException {
        final Connection connection = sqlConnect.connection();
        connection.setAutoCommit(true);
        connection.setTransactionIsolation(Connection.TRANSACTION_NONE);
        try (Statement stmt = connection.createStatement()) {
            stmt.executeUpdate(sql);
        }
    }

    private static void inTransaction(String sql, boolean commit) throws SQLException {
        final Connection connection = sqlConnect.connection();
        connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        connection.setAutoCommit(false);
        try (Statement stmt = connection.createStatement()) {
            stmt.executeUpdate(sql);
            if (commit) {
                connection.commit();
            }
            else {
                connection.rollback();
            }
        }
        finally {
            connection.setAutoCommit(true);
        }
    }

    /** the rows the operation left, the sentinel inserted after it aside */
    private static int count() throws SQLException {
        try (Statement stmt = sqlConnect.connection().createStatement();
                var rs = stmt.executeQuery(String.format("SELECT COUNT(*) FROM %s.%s WHERE ID <> %d", schema, TABLE, SENTINEL))) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void command(String command) throws Exception {
        final CommandCall call = new CommandCall(as400Connect.connection());
        final boolean ok = call.run(command);
        for (final AS400Message message : call.getMessageList()) {
            log.info("{} -> {}", command, message.getText());
        }
        assertTrue(ok, command);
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
        command(String.format("STRJRNPF FILE(%s/%s) JRN(%s/%s) IMAGES(*BOTH) OMTJRNE(*NONE)", schema, TABLE, journal[0], journal[1]));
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
