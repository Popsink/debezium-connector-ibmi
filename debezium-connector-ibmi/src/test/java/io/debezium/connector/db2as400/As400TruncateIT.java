/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.SQLException;
import java.util.List;

import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.source.SourceRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.debezium.config.CommonConnectorConfig;
import io.debezium.config.Configuration;
import io.debezium.data.Envelope;
import io.debezium.embedded.async.AbstractAsyncEngineConnectorTest;
import io.debezium.jdbc.JdbcConfiguration;
import io.debezium.jdbc.JdbcConnection;

/**
 * A {@code CLRPFM} on a captured file reaches the consumer as one truncate event, and only once
 * {@code skipped.operations} lets it through (Popsink/data-plane#7024). Embedded engine, live system.
 *
 * <p>
 * Needs {@code ISERIES_HOST}, {@code ISERIES_USER}, {@code ISERIES_PASSWORD} and {@code ISERIES_SCHEMA},
 * with at least one table of the schema journaled: the test creates {@code TTRC7024}, journals it to the same
 * journal, and drops it afterwards.
 * </p>
 */
public class As400TruncateIT extends AbstractAsyncEngineConnectorTest {

    private static final String TABLE = "TTRC7024";

    private String schema;
    private JdbcConnection jdbc;

    @BeforeEach
    public void before() throws SQLException {
        assumeTrue(System.getenv("ISERIES_HOST") != null && System.getenv("ISERIES_PASSWORD") != null,
                "needs ISERIES_HOST, ISERIES_USER, ISERIES_PASSWORD and ISERIES_SCHEMA for a live system");
        schema = System.getenv("ISERIES_SCHEMA");
        jdbc = new As400JdbcConnection(JdbcConfiguration.create()
                .with(JdbcConfiguration.HOSTNAME, System.getenv("ISERIES_HOST"))
                .with(JdbcConfiguration.USER, System.getenv("ISERIES_USER"))
                .with(JdbcConfiguration.PASSWORD, System.getenv("ISERIES_PASSWORD"))
                .with(JdbcConfiguration.DATABASE, "DTEST")
                .with(JdbcConfiguration.PORT, "")
                .with("secure", "false")
                .build());
        initializeConnectorTestFramework();
        dropTable();
        jdbc.execute(String.format("CREATE TABLE %s.%s (ID INT NOT NULL PRIMARY KEY)", schema, TABLE));
        final String[] journal = jdbc.queryAndMap(String.format("""
                SELECT JOURNAL_LIBRARY, JOURNAL_NAME FROM TABLE(QSYS2.OBJECT_STATISTICS('%s', '*FILE'))
                    WHERE JOURNALED = 'YES' AND OBJNAME <> '%s' FETCH FIRST ROW ONLY
                """, schema, TABLE), rs -> rs.next() ? new String[]{ rs.getString(1).trim(), rs.getString(2).trim() } : null);
        assertThat(journal).as("a journaled table in %s to take the journal from", schema).isNotNull();
        command(String.format("STRJRNPF FILE(%s/%s) JRN(%s/%s) IMAGES(*BOTH) OMTJRNE(*NONE)", schema, TABLE, journal[0], journal[1]));
        jdbc.execute(String.format("INSERT INTO %s.%s VALUES (1)", schema, TABLE));
    }

    @AfterEach
    public void after() throws SQLException {
        stopConnector();
        if (jdbc != null) {
            dropTable();
            jdbc.close();
        }
    }

    @Test
    public void aClearedFileIsOneTruncateEventBeforeTheReloadedRows() throws Exception {
        start(As400RpcConnector.class, config().with(CommonConnectorConfig.SKIPPED_OPERATIONS, "none").build());
        assertThat(consumeRecordsByTopic(1).allRecordsInOrder()).as("the snapshot").hasSize(1);

        command(String.format("CLRPFM FILE(%s/%s)", schema, TABLE));
        jdbc.execute(String.format("INSERT INTO %s.%s VALUES (2)", schema, TABLE));

        final List<SourceRecord> records = consumeRecordsByTopic(2).allRecordsInOrder();
        assertThat(records).extracting(As400TruncateIT::operation).containsExactly("t", "c");
        assertThat(records.get(0).key()).isNull();
        assertThat(((Struct) records.get(0).value()).get(Envelope.FieldName.BEFORE)).isNull();
        assertNoRecordsToConsume();
    }

    @Test
    public void byDefaultTheTruncateIsSkipped() throws Exception {
        start(As400RpcConnector.class, config().build());
        assertThat(consumeRecordsByTopic(1).allRecordsInOrder()).as("the snapshot").hasSize(1);

        command(String.format("CLRPFM FILE(%s/%s)", schema, TABLE));
        jdbc.execute(String.format("INSERT INTO %s.%s VALUES (2)", schema, TABLE));

        assertThat(consumeRecordsByTopic(1).allRecordsInOrder()).extracting(As400TruncateIT::operation).containsExactly("c");
        assertNoRecordsToConsume();
    }

    private Configuration.Builder config() {
        return Configuration.create()
                .with(CommonConnectorConfig.TOPIC_PREFIX, "server1")
                .with("database.hostname", System.getenv("ISERIES_HOST"))
                .with("database.user", System.getenv("ISERIES_USER"))
                .with("database.password", System.getenv("ISERIES_PASSWORD"))
                .with("database.dbname", "DTEST")
                .with("database.port", "")
                .with("secure", "false")
                .with(As400ConnectorConfig.SCHEMA, schema)
                .with(As400ConnectorConfig.TABLE_INCLUDE_LIST, schema + "." + TABLE);
    }

    private static String operation(SourceRecord record) {
        return ((Struct) record.value()).getString(Envelope.FieldName.OPERATION);
    }

    private void command(String command) throws SQLException {
        jdbc.execute(String.format("CALL QSYS2.QCMDEXC('%s')", command));
    }

    private void dropTable() {
        try {
            jdbc.execute(String.format("DROP TABLE %s.%s", schema, TABLE));
        }
        catch (final SQLException e) {
            // not there yet
        }
    }
}
