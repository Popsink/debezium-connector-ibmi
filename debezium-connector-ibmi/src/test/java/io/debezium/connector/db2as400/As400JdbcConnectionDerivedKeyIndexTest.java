/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.debezium.relational.TableId;

/**
 * A unique index with a key naming no column, as a derived key ({@code UPPER(B)}) can, is no record key
 * (data-plane#7091): Debezium's {@code readTableUniqueIndices} drops such a row, so a trailing one kept the
 * index's other columns as a key that is not unique. Driven through Debezium's own method over a
 * {@code getIndexInfo} result; what jt400 returns for a derived key was not checked on a host.
 */
class As400JdbcConnectionDerivedKeyIndexTest {

    private static final TableId ORDERS = new TableId(null, "MYLIB", "ORDERS");

    private final As400JdbcConnection connection = mock(As400JdbcConnection.class, CALLS_REAL_METHODS);

    /** {@code getIndexInfo} rows as {@code {index name, key position, column name}}. */
    private static DatabaseMetaData indexInfo(Object[]... rows) throws Exception {
        final AtomicInteger row = new AtomicInteger(-1);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenAnswer(i -> row.incrementAndGet() < rows.length);
        when(rs.getString(6)).thenAnswer(i -> rows[row.get()][0]);
        when(rs.getInt(8)).thenAnswer(i -> rows[row.get()][1]);
        when(rs.getString(9)).thenAnswer(i -> rows[row.get()][2]);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(metadata.getIndexInfo(any(), any(), any(), anyBoolean(), anyBoolean())).thenReturn(rs);
        return metadata;
    }

    @Test
    void aTrailingDerivedKeyLeavesTheTableUnkeyed() throws Exception {
        final DatabaseMetaData metadata = indexInfo(
                new Object[]{ "UQ_A_UPPER_B", 1, "A" },
                new Object[]{ "UQ_A_UPPER_B", 2, null });

        assertThat(connection.readTableUniqueIndices(metadata, ORDERS)).isEmpty();
    }

    @Test
    void aDerivedKeyIndexGivesWayToTheNextUniqueIndex() throws Exception {
        final DatabaseMetaData metadata = indexInfo(
                new Object[]{ "UQ_A_UPPER_B", 1, "A" },
                new Object[]{ "UQ_A_UPPER_B", 2, null },
                new Object[]{ "UQ_C", 1, "C" });

        assertThat(connection.readTableUniqueIndices(metadata, ORDERS)).containsExactly("C");
    }
}
