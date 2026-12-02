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
 * The receiver variable is sized to what the reads need (Popsink/data-plane#6819): a catch-up is read at
 * {@code buffer.size} from its second call and every entry is read, and the first trickled row afterwards
 * brings it back down to the floor. Reads
 * like the connector does, with the table filtered on the server, no head delay and the prefetch on. Needs
 * {@code ISERIES_HOST}, {@code ISERIES_USER}, {@code ISERIES_PASSWORD}, {@code ISERIES_SCHEMA};
 * {@code ISERIES_JOURNAL} defaults to {@code JRNTEST}.
 */
class RetrieveJournalBufferSizeIT {
    private static final Logger log = LoggerFactory.getLogger(RetrieveJournalBufferSizeIT.class);
    private static final String TABLE = "BUFSIZE";
    private static final int CEILING = 1024 * 1024;
    /** ~1.3 KB of journal entry per row, so the burst needs several full blocks at the ceiling */
    private static final int BURST = 5000;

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

    @Test
    void aCatchUpClimbsToTheCeilingAndATrickleBringsItBackDown() throws Exception {
        final JournalInfoRetrieval retrieval = new JournalInfoRetrieval(textFactory, 0, 0, 2000);
        final JournalInfo journal = retrieval.getJournal(as400Connect.connection(), schema, TABLE);
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(as400Connect).withTextFactory(textFactory)
                .withJournalInfo(journal).withJournalBufferSize(CEILING).withServerFiltering(true)
                .withIncludeFiles(List.of(new FileFilter(schema, TABLE))).withPrefetch(true).build();
        final RetrieveJournal rj = new RetrieveJournal(config, retrieval);
        final JournalProcessedPosition position = new JournalProcessedPosition(
                retrieval.getCurrentPosition(as400Connect.connection(), journal), Instant.EPOCH, true);

        insert(1, BURST);
        final List<Integer> sizes = new ArrayList<>();
        final List<BigInteger> inserts = new ArrayList<>();
        RetrievalState state;
        do {
            sizes.add(rj.bufferSize());
            state = rj.retrieveJournal(position);
            inserts.addAll(read(rj, position));
        } while (state == RetrievalState.MoreDataAvailable);
        log.info("catch-up: {} inserts read in {} calls asking for {}", inserts.size(), sizes.size(), sizes);

        assertEquals(BURST, inserts.size(), "every row of the burst, none skipped");
        assertEquals(inserts.stream().distinct().sorted().toList(), inserts, "in order, none twice");
        assertEquals(ReceiveBufferSize.FLOOR, sizes.get(0), "a call starts small");
        assertTrue(sizes.subList(1, sizes.size()).stream().allMatch(s -> s == CEILING),
                "and the rest of the burst is read at the ceiling: " + sizes);

        // a row a poll, as a source that has caught up sees: each call returns an entry or two
        final List<Integer> trickle = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            insert(BURST + i, 1);
            trickle.add(rj.bufferSize());
            rj.retrieveJournal(position);
            assertEquals(1, read(rj, position).size(), "the trickled row");
        }
        log.info("trickle: calls asked for {}, the next one {}", trickle, rj.bufferSize());
        assertTrue(trickle.subList(1, trickle.size()).stream().allMatch(s -> s == ReceiveBufferSize.FLOOR),
                "the first trickled row is enough to come back down to the floor: " + trickle);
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
