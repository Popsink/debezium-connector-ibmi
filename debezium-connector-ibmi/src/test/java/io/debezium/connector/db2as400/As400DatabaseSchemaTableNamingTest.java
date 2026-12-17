/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Types;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.debezium.config.CommonConnectorConfig;
import io.debezium.config.Configuration;
import io.debezium.connector.common.CdcSourceTaskContext;
import io.debezium.relational.Column;
import io.debezium.relational.CustomConverterRegistry;
import io.debezium.relational.Table;
import io.debezium.relational.TableId;
import io.debezium.schema.SchemaNameAdjuster;

/**
 * The journal decodes a row with the structure the snapshot registered under the file's system name
 * (Popsink/data-plane#4600): under {@code system} naming the captured id already is that name, under {@code long}
 * it is looked up.
 */
class As400DatabaseSchemaTableNamingTest {

    private static final String DATABASE = "RDB";

    @SuppressWarnings("unchecked")
    private static As400DatabaseSchema schema(As400JdbcConnection jdbcConnection) {
        final Configuration raw = Configuration.create()
                .with(CommonConnectorConfig.TOPIC_PREFIX, "server1")
                .with(As400ConnectorConfig.DATABASE_NAME, DATABASE)
                .with(As400ConnectorConfig.SCHEMA, "LIB")
                .build();
        final As400ConnectorConfig config = new As400ConnectorConfig(raw);
        final CdcSourceTaskContext<As400ConnectorConfig> taskContext = mock(CdcSourceTaskContext.class);
        when(taskContext.getRawConfig()).thenReturn(raw);
        when(jdbcConnection.getRealDatabaseName()).thenReturn(DATABASE);
        return new As400DatabaseSchema(config, jdbcConnection, config.getTopicNamingStrategy(As400ConnectorConfig.TOPIC_NAMING_STRATEGY, true),
                SchemaNameAdjuster.NO_OP, new CustomConverterRegistry(List.of()), taskContext);
    }

    private static Table table(String name) {
        return Table.editor()
                .tableId(new TableId(DATABASE, "LIB", name))
                .addColumn(Column.editor().name("ID").type("INTEGER").jdbcType(Types.INTEGER).position(1).create())
                .setPrimaryKeyNames("ID")
                .create();
    }

    @Test
    void systemNamingKeysTheStructureByTheCapturedIdWithoutALookup() {
        final As400JdbcConnection jdbcConnection = mock(As400JdbcConnection.class);
        when(jdbcConnection.isSystemNaming()).thenReturn(true);
        final As400DatabaseSchema schema = schema(jdbcConnection);

        schema.addSchema(table("CUSTMST"));

        assertThat(schema.retrieve(DATABASE, "LIB", "CUSTMST")).isNotNull();
        assertThat(schema.tableFor(new TableId(DATABASE, "LIB", "CUSTMST"))).isNotNull();
        verify(jdbcConnection, never()).getSystemName(anyString(), anyString());
    }

    @Test
    void longNamingKeysTheStructureByTheSystemNameItLooksUp() {
        final As400JdbcConnection jdbcConnection = mock(As400JdbcConnection.class);
        when(jdbcConnection.getSystemName("LIB", "CustomerMaster")).thenReturn(Optional.of("CUSTMST"));
        final As400DatabaseSchema schema = schema(jdbcConnection);

        schema.addSchema(table("CustomerMaster"));

        assertThat(schema.retrieve(DATABASE, "LIB", "CUSTMST")).isNotNull();
        assertThat(schema.retrieve(DATABASE, "LIB", "CustomerMaster")).isNull();
        assertThat(schema.tableFor(new TableId(DATABASE, "LIB", "CustomerMaster"))).isNotNull();
    }
}
