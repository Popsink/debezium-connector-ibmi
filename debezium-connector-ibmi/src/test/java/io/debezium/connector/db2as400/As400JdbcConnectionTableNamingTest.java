/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.debezium.config.CommonConnectorConfig;
import io.debezium.config.Configuration;
import io.debezium.connector.db2as400.As400ConnectorConfig.TableNamingConvention;
import io.debezium.jdbc.JdbcConnection.BlockingResultSetConsumer;
import io.debezium.relational.TableId;

/**
 * Under {@code system} naming a table is captured under its system name while every catalog lookup keeps its long
 * one (Popsink/data-plane#4600); under {@code long}, the default, nothing moves.
 */
class As400JdbcConnectionTableNamingTest {

    private static final TableId CUSTOMER_MASTER = new TableId("RDB", "LIB", "CustomerMaster");
    private static final TableId CUSTMST = new TableId("RDB", "LIB", "CUSTMST");

    /** A connection whose catalog maps {@code (system name, long name, type)} rows, under the given convention. */
    private static As400JdbcConnection connection(TableNamingConvention convention, String[]... rows) throws Exception {
        final As400JdbcConnection connection = mock(As400JdbcConnection.class, CALLS_REAL_METHODS);
        // CALLS_REAL_METHODS skips the constructor
        for (final String name : new String[]{ "systemToLongTableName", "longToSystemTableName", "tableTypeByUpperName" }) {
            set(connection, name, new HashMap<>());
        }
        set(connection, "tableNamingConvention", convention);
        doAnswer(invocation -> {
            invocation.getArgument(2, BlockingResultSetConsumer.class).accept(resultSetOf(rows));
            return connection;
        }).when(connection).prepareQueryWithBlockingConsumer(anyString(), any(), any());
        return connection;
    }

    private static void set(As400JdbcConnection connection, String name, Object value) throws Exception {
        final Field field = As400JdbcConnection.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(connection, value);
    }

    private static ResultSet resultSetOf(String[]... rows) throws Exception {
        final ResultSet resultSet = mock(ResultSet.class);
        final Iterator<String[]> remaining = Arrays.asList(rows).iterator();
        final String[][] current = { null };
        doAnswer(next -> remaining.hasNext() && (current[0] = remaining.next()) != null).when(resultSet).next();
        doAnswer(get -> current[0][get.getArgument(0, Integer.class) - 1]).when(resultSet).getString(any(Integer.class));
        return resultSet;
    }

    @Test
    void aSystemNamedIncludeEntryResolvesToItselfAndKeepsItsLongName() throws Exception {
        // Given the prefetch resolved the entry, and a catalog with no table whose long name is CUSTMST (PUB400, #4600)
        final As400JdbcConnection connection = connection(TableNamingConvention.SYSTEM, new String[]{ "CUSTMST", "CustomerMaster", "T" });
        doAnswer(invocation -> {
            throw new IllegalStateException("Could not retrieve system table name");
        }).when(connection).prepareQueryAndMap(anyString(), any(), any());
        connection.getAllSystemNames("LIB", Set.of("CUSTMST"));

        // When the journal filters resolve the entry as they resolve every include entry
        assertThat(connection.getSystemName("LIB", "CUSTMST")).contains("CUSTMST");

        // Then the catalog is still read under the long name: the snapshot finds the table's structure
        assertThat(connection.catalogId(CUSTMST)).isEqualTo(CUSTOMER_MASTER);
    }

    @Test
    void systemNamingCapturesATableUnderItsSystemNameAndReadsTheCatalogUnderItsLongOne() throws Exception {
        final As400JdbcConnection connection = connection(TableNamingConvention.SYSTEM, new String[]{ "CUSTMST", "CustomerMaster", "T" });
        // the include list names it by its system name; the prefetch matches either
        connection.getAllSystemNames("LIB", Set.of("CUSTMST"));

        assertThat(connection.capturedId(CUSTOMER_MASTER)).isEqualTo(CUSTMST);
        assertThat(connection.catalogId(CUSTMST)).isEqualTo(CUSTOMER_MASTER);
        verify(connection, never()).prepareQueryAndMap(anyString(), any(), any());
    }

    @Test
    void longNamingLeavesEveryIdAsTheCatalogNamesIt() throws Exception {
        final As400JdbcConnection connection = connection(TableNamingConvention.LONG, new String[]{ "CUSTMST", "CustomerMaster", "T" });
        connection.getAllSystemNames("LIB", Set.of("CustomerMaster"));

        assertThat(connection.capturedId(CUSTOMER_MASTER)).isEqualTo(CUSTOMER_MASTER);
        assertThat(connection.catalogId(CUSTOMER_MASTER)).isEqualTo(CUSTOMER_MASTER);
    }

    /** A library holds hundreds of tables nobody captures: resolving each would cost a round trip apiece (#71). */
    @Test
    void aTableTheIncludeListDoesNotNameKeepsItsLongIdWithoutACatalogRoundTrip() throws Exception {
        final As400JdbcConnection connection = connection(TableNamingConvention.SYSTEM);
        final TableId uncaptured = new TableId("RDB", "LIB", "SomeOtherTable");

        assertThat(connection.capturedId(uncaptured)).isEqualTo(uncaptured);
        verify(connection, never()).prepareQueryAndMap(anyString(), any(), any());
    }

    /** The journal names a delimited system name bare, so the captured id must too, and still find its long name. */
    @Test
    void aDelimitedSystemNameIsCapturedBareAndStillResolvesToItsLongName() throws Exception {
        final As400JdbcConnection connection = connection(TableNamingConvention.SYSTEM, new String[]{ "\"Vue10002\"", "Vue1", "T" });
        connection.getAllSystemNames("LIB", Set.of("Vue10002"));
        final TableId bare = new TableId("RDB", "LIB", "Vue10002");

        assertThat(connection.capturedId(new TableId("RDB", "LIB", "Vue1"))).isEqualTo(bare);
        assertThat(connection.catalogId(bare)).isEqualTo(new TableId("RDB", "LIB", "Vue1"));
        verify(connection, never()).prepareQueryAndMap(anyString(), any(), any());
    }

    private static As400ConnectorConfig config(String convention) {
        final Configuration.Builder builder = Configuration.create()
                .with(CommonConnectorConfig.TOPIC_PREFIX, "serverX")
                .with(As400ConnectorConfig.DATABASE_NAME, "serverX");
        if (convention != null) {
            builder.with(As400ConnectorConfig.TABLE_NAMING_CONVENTION, convention);
        }
        return new As400ConnectorConfig(builder.build());
    }

    @Test
    void anAbsentConventionIsLong() {
        assertThat(config(null).getTableNamingConvention()).isEqualTo(TableNamingConvention.LONG);
    }

    @Test
    void theConventionReachesTheConnectionWhichIsBuiltFromTheJdbcConfigAlone() {
        final As400ConnectorConfig config = config("system");

        assertThat(config.getTableNamingConvention()).isEqualTo(TableNamingConvention.SYSTEM);
        assertThat(config.getJdbcConfig().getString(As400ConnectorConfig.TABLE_NAMING_CONVENTION)).isEqualTo("system");
    }

    /** Read as long, a mistyped value would capture a source meant to go by system names under long ones. */
    @Test
    void anUnknownConventionIsRefusedRatherThanReadAsLong() {
        assertThatThrownBy(() -> TableNamingConvention.of("short"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'long' or 'system'");
    }
}
