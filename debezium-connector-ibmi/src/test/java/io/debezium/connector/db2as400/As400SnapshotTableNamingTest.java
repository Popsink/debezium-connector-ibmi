/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Types;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.debezium.config.CommonConnectorConfig;
import io.debezium.config.Configuration;
import io.debezium.jdbc.MainConnectionProvidingConnectionFactory;
import io.debezium.pipeline.EventDispatcher;
import io.debezium.pipeline.notification.NotificationService;
import io.debezium.pipeline.source.spi.ChangeEventSource.ChangeEventSourceContext;
import io.debezium.pipeline.source.spi.SnapshotProgressListener;
import io.debezium.relational.Column;
import io.debezium.relational.RelationalSnapshotChangeEventSource.RelationalSnapshotContext;
import io.debezium.relational.Table;
import io.debezium.relational.TableId;
import io.debezium.relational.Tables;
import io.debezium.relational.Tables.TableFilter;
import io.debezium.snapshot.SnapshotterService;
import io.debezium.util.Clock;

/**
 * Snapshot discovery under each table-naming convention (Popsink/data-plane#4600): the catalog lists and keys a
 * table by its long name, and under {@code system} it is captured, and its schema registered, by its system name.
 */
class As400SnapshotTableNamingTest {

    private static final TableId CUSTOMER_MASTER = new TableId("RDB", "LIB", "CustomerMaster");
    private static final TableId CUSTMST = new TableId("RDB", "LIB", "CUSTMST");

    private final As400JdbcConnection connection = mock(As400JdbcConnection.class);
    private final As400DatabaseSchema schema = mock(As400DatabaseSchema.class);

    @SuppressWarnings("unchecked")
    private As400SnapshotChangeEventSource source(String includeList) {
        final As400ConnectorConfig config = new As400ConnectorConfig(Configuration.create()
                .with(CommonConnectorConfig.TOPIC_PREFIX, "serverX")
                .with(As400ConnectorConfig.DATABASE_NAME, "serverX")
                .with(As400ConnectorConfig.SCHEMA, "LIB")
                .with(As400ConnectorConfig.TABLE_INCLUDE_LIST, includeList)
                .build());
        final MainConnectionProvidingConnectionFactory<As400JdbcConnection> factory = mock(MainConnectionProvidingConnectionFactory.class);
        when(factory.mainConnection()).thenReturn(connection);
        return new As400SnapshotChangeEventSource(config, mock(As400RpcConnection.class), factory, schema,
                mock(EventDispatcher.class), Clock.SYSTEM, mock(SnapshotProgressListener.class),
                mock(NotificationService.class), mock(SnapshotterService.class), new SnapshotActivity());
    }

    /** The catalog as jt400 reads it: long names only, CustomerMaster keyed on its ID column. */
    private void catalogListsCustomerMaster(boolean systemNaming) throws Exception {
        doReturn("RDB").when(connection).getRealDatabaseName();
        doReturn(new LinkedHashSet<>(List.of(CUSTOMER_MASTER))).when(connection).readTableNames(any(), any(), any(), any());
        when(connection.isSystemNaming()).thenReturn(systemNaming);
        when(connection.capturedId(CUSTOMER_MASTER)).thenReturn(systemNaming ? CUSTMST : CUSTOMER_MASTER);
        when(connection.catalogId(CUSTMST)).thenReturn(systemNaming ? CUSTOMER_MASTER : CUSTMST);
        when(connection.catalogId(CUSTOMER_MASTER)).thenReturn(CUSTOMER_MASTER);
        doAnswer(invocation -> {
            final Tables tables = invocation.getArgument(0);
            final TableFilter filter = invocation.getArgument(3);
            if (filter.isIncluded(CUSTOMER_MASTER)) {
                tables.overwriteTable(CUSTOMER_MASTER,
                        List.of(Column.editor().name("ID").type("INTEGER").jdbcType(Types.INTEGER).position(1).create()),
                        List.of("ID"), null, List.of());
            }
            return null;
        }).when(connection).readSchema(any(), any(), any(), any(), any(), anyBoolean());
    }

    private Table registeredSchema(As400SnapshotChangeEventSource source, Set<TableId> captured) throws Exception {
        final RelationalSnapshotContext<As400Partition, As400OffsetContext> context = new RelationalSnapshotContext<>(null, "RDB", false);
        context.capturedTables = captured;
        final ChangeEventSourceContext running = mock(ChangeEventSourceContext.class);
        when(running.isRunning()).thenReturn(true);

        source.readTableStructure(running, context, null, null);

        final ArgumentCaptor<Table> registered = ArgumentCaptor.forClass(Table.class);
        verify(schema).addSchema(registered.capture());
        assertThat(context.tables.forTable(registered.getValue().id())).isEqualTo(registered.getValue());
        return registered.getValue();
    }

    @Test
    void systemNamingDiscoversATableUnderItsSystemName() throws Exception {
        catalogListsCustomerMaster(true);

        assertThat(source("LIB.CUSTMST").getAllTableIds(null)).containsExactly(CUSTMST);
    }

    @Test
    void longNamingDiscoversATableUnderItsLongName() throws Exception {
        catalogListsCustomerMaster(false);

        assertThat(source("LIB.CustomerMaster").getAllTableIds(null)).containsExactly(CUSTOMER_MASTER);
    }

    /** Its key read under the long name, the only one jt400's metadata knows, survives the move to the system name. */
    @Test
    void systemNamingRegistersTheSchemaUnderTheSystemNameWithTheKeyReadUnderTheLongOne() throws Exception {
        catalogListsCustomerMaster(true);

        final Table table = registeredSchema(source("LIB.CUSTMST"), Set.of(CUSTMST));

        assertThat(table.id()).isEqualTo(CUSTMST);
        assertThat(table.primaryKeyColumnNames()).containsExactly("ID");
    }

    @Test
    void longNamingRegistersTheSchemaUnderTheLongName() throws Exception {
        catalogListsCustomerMaster(false);

        final Table table = registeredSchema(source("LIB.CustomerMaster"), Set.of(CUSTOMER_MASTER));

        assertThat(table.id()).isEqualTo(CUSTOMER_MASTER);
        assertThat(table.primaryKeyColumnNames()).containsExactly("ID");
        verify(connection).readSchema(any(), eq("RDB"), eq("LIB"), any(), any(), anyBoolean());
    }
}
