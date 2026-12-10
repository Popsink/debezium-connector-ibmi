/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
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
 * A backlog read over several connections delivers the same entries as one read on one connection, once each and in
 * order (Popsink/data-plane#6878). Reads like the connector does, with the table filtered on the server and no head
 * delay. The timings are logged, not asserted: from a well-connected workstation one connection is already link bound.
 * Needs {@code ISERIES_HOST}, {@code ISERIES_USER}, {@code ISERIES_PASSWORD}, {@code ISERIES_SCHEMA};
 * {@code ISERIES_JOURNAL} defaults to {@code JRNTEST}.
 */
class RetrieveJournalParallelReadIT {
    private static final Logger log = LoggerFactory.getLogger(RetrieveJournalParallelReadIT.class);
    private static final String TABLE = "PARREAD";
    private static final int BUFFER = Integer.getInteger("parallel.buffer", 256 * 1024);
    /** ~1.3 KB of journal entry per row: a few dozen full blocks at the buffer above */
    private static final int BURST = Integer.getInteger("parallel.burst", 6000);
    private static final int CONNECTIONS = Integer.getInteger("parallel.connections", 3);

    private static Connect<AS400, IOException> as400Connect;
    private static Connect<Connection, SQLException> sqlConnect;
    private static As400TextFactory textFactory;
    private static String schema;

    @BeforeAll
    static void setup() throws Exception {
        assumeTrue(System.getenv("ISERIES_HOST") != null && System.getenv("ISERIES_PASSWORD") != null,
                "needs ISERIES_HOST, ISERIES_USER, ISERIES_PASSWORD and ISERIES_SCHEMA for a live system");
        final TestConnector connector = new TestConnector();
        as400Connect = connector.getAs400();
        sqlConnect = connector.getJdbc();
        textFactory = connector.getTextFactory();
        schema = connector.getSchema();
        try (Statement stmt = sqlConnect.connection().createStatement()) {
            try {
                stmt.executeUpdate(String.format("DROP TABLE %s.%s", schema, TABLE));
            }
            catch (final SQLException e) {
                // not there
            }
            stmt.executeUpdate(String.format("CREATE TABLE %s.%s (ID INT NOT NULL PRIMARY KEY, FILLER CHAR(1000))", schema, TABLE));
        }
        final String journal = System.getenv().getOrDefault("ISERIES_JOURNAL", "JRNTEST");
        final CommandCall cc = new CommandCall(as400Connect.connection());
        if (!cc.run(String.format("STRJRNPF FILE(%s/%s) JRN(%s/%s) IMAGES(*BOTH) OMTJRNE(*NONE)", schema, TABLE, schema, journal))) {
            final StringBuilder sb = new StringBuilder();
            for (final AS400Message m : cc.getMessageList()) {
                sb.append(m.getID()).append(' ').append(m.getText()).append(' ');
            }
            throw new IllegalStateException("could not journal the table: " + sb);
        }
    }

    @AfterAll
    static void cleanup() {
        if (sqlConnect == null) {
            return;
        }
        try (Statement stmt = sqlConnect.connection().createStatement()) {
            stmt.executeUpdate(String.format("DROP TABLE %s.%s", schema, TABLE));
        }
        catch (final Exception e) {
            log.warn("could not drop {}.{}", schema, TABLE, e);
        }
    }

    record Run(List<BigInteger> inserts, int polls, long ms, int extraConnections) {
    }

    @Test
    void aBacklogReadOverSeveralConnectionsIsTheSameAsOnOne() throws Exception {
        final JournalInfoRetrieval retrieval = new JournalInfoRetrieval(textFactory, 0, 0, 2000);
        final JournalInfo journal = retrieval.getJournal(as400Connect.connection(), schema, TABLE);
        assumeFalse(retrieval.isCaching(journal), "the attached receiver of a caching journal is never cut");
        final JournalProcessedPosition from = new JournalProcessedPosition(
                retrieval.getCurrentPosition(as400Connect.connection(), journal), Instant.EPOCH, true);
        insert(1, BURST);

        final Run one = run(retrieval, journal, from, 1);
        final Run several = run(retrieval, journal, from, CONNECTIONS);
        log.info("{} inserts: 1 connection {} polls {}ms; {} connections {} polls {}ms, {} more connections opened", BURST,
                one.polls(), one.ms(), CONNECTIONS, several.polls(), several.ms(), several.extraConnections());

        assertEquals(BURST, one.inserts().size(), "every row of the burst on one connection");
        assertEquals(one.inserts().stream().distinct().sorted().toList(), one.inserts(), "in order, none twice");
        assertEquals(one.inserts(), several.inserts(), "the same entries in the same order over several connections");
        assertTrue(several.extraConnections() > 0, "the backlog was read over more than one connection");
    }

    private static Run run(JournalInfoRetrieval retrieval, JournalInfo journal, JournalProcessedPosition from, int connections)
            throws Exception {
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(as400Connect).withTextFactory(textFactory)
                .withJournalInfo(journal).withJournalBufferSize(BUFFER).withServerFiltering(true)
                .withIncludeFiles(List.of(new FileFilter(schema, TABLE))).withPrefetch(true)
                .withReadConnections(connections, RetrieveJournalParallelReadIT::openConnection).build();
        final RetrieveJournal rj = new RetrieveJournal(config, retrieval);
        final JournalProcessedPosition position = new JournalProcessedPosition(from);
        final List<BigInteger> inserts = new ArrayList<>();
        int extraConnections = 0;
        int polls = 0;
        final long started = System.nanoTime();
        try {
            RetrievalState state;
            do {
                state = rj.retrieveJournal(position);
                polls++;
                if (state.hasData()) {
                    inserts.addAll(read(rj, position));
                }
                extraConnections = Math.max(extraConnections, rj.extraConnectionsOpen());
            } while (state != RetrievalState.NotCalled && !rj.reachedHead());
        }
        finally {
            rj.cancelJob();
        }
        return new Run(inserts, polls, (System.nanoTime() - started) / 1_000_000, extraConnections);
    }

    /** a new object, so a host job of its own, signed on as the test connection */
    private static AS400 openConnection() throws IOException {
        try {
            final AS400 opened = new AS400(as400Connect.connection());
            opened.connectService(AS400.COMMAND);
            return opened;
        }
        catch (final Exception e) {
            throw new IOException("could not open a read connection", e);
        }
    }

    /** the sequence numbers of the table's inserts in the block, moving the position along as the connector does */
    private static List<BigInteger> read(RetrieveJournal rj, JournalProcessedPosition position) {
        final List<BigInteger> inserts = new ArrayList<>();
        while (rj.nextEntry()) {
            final EntryHeader h = rj.getEntryHeader();
            if (h.getJournalCode() == 'R' && TABLE.equals(h.getFile().trim())) {
                inserts.add(h.getSequenceNumber());
            }
        }
        position.setPosition(rj.getPosition());
        return inserts;
    }

    /** rows {@code from} to {@code from + count - 1}, generated on the server in one statement */
    private static void insert(int from, int count) throws SQLException {
        try (Statement stmt = sqlConnect.connection().createStatement()) {
            stmt.executeUpdate(String.format("INSERT INTO %s.%s WITH G(N) AS (SELECT %d FROM SYSIBM.SYSDUMMY1 UNION ALL "
                    + "SELECT N + 1 FROM G WHERE N < %d) SELECT N, 'x' FROM G", schema, TABLE, from, from + count - 1));
        }
    }
}
