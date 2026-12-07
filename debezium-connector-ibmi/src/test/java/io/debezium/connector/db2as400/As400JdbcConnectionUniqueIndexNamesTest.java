/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.debezium.relational.TableId;

/**
 * How the columns of a unique index become the record key of a table with no other key (data-plane#7091).
 * The rows stand for {@code QSYS2.SYSCOLUMNS} as {@link As400JdbcConnection#GET_INDEX_COLUMN_NAMES} returns
 * them: {@code {long name, system name}} in ordinal order. The cases were measured on PUB400 (7.5).
 */
class As400JdbcConnectionUniqueIndexNamesTest {

    private static final TableId ORDERS = new TableId(null, "MYLIB", "ORDERS");

    private static String[] col(String longName, String systemName) {
        return new String[]{ longName, systemName };
    }

    /** {@code SYSCOLUMNS2} does not exist before 7.3 TR11 / 7.4 TR5: naming it failed the schema read there (SQL0206). */
    @Test
    void theQueryReadsOnlyACatalogEveryReleaseHas() {
        assertThat(As400JdbcConnection.GET_INDEX_COLUMN_NAMES)
                .doesNotContainIgnoringCase("SYSCOLUMNS2")
                .doesNotContainIgnoringCase("INTERNAL_FIELD_NAME")
                .contains("qsys2.SYSCOLUMNS ")
                .contains("ORDER BY ORDINAL_POSITION");
    }

    /**
     * Given columns ZCOL, ACOL, MCOL and an index on (MCOL, ZCOL, ACOL), the key comes out in ordinal order, the
     * order it had before #7091: the key schema follows this list, so another order changes every key's bytes.
     */
    @Test
    void shortNamesKeepTheirOrdinalOrder() {
        final List<String[]> rows = List.of(col("ZCOL", "ZCOL"), col("ACOL", "ACOL"), col("MCOL", "MCOL"));

        assertThat(As400JdbcConnection.resolveIndexColumns(ORDERS, List.of("MCOL", "ZCOL", "ACOL"), rows))
                .containsExactly("ZCOL", "ACOL", "MCOL");
    }

    /** jt400's {@code getIndexInfo} returns long names; matching them on system names only left the table keyless. */
    @Test
    void longIndexNamesResolve() {
        final List<String[]> rows = List.of(col("CUSTOMER_REFERENCE_CODE", "CUSTREF"), col("ORDER_LINE_SEQUENCE_NUMBER", "ORDSEQ"));

        assertThat(As400JdbcConnection.resolveIndexColumns(ORDERS, List.of("ORDER_LINE_SEQUENCE_NUMBER", "CUSTOMER_REFERENCE_CODE"), rows))
                .containsExactly("CUSTOMER_REFERENCE_CODE", "ORDER_LINE_SEQUENCE_NUMBER");
    }

    /** A driver returning system names gets the long names the schema uses (DBZ-7959). */
    @Test
    void systemIndexNamesResolveToLongNames() {
        final List<String[]> rows = List.of(col("CUSTOMER_REFERENCE_CODE", "CUSTREF"), col("ORDER_LINE_SEQUENCE_NUMBER", "ORDSEQ"));

        assertThat(As400JdbcConnection.resolveIndexColumns(ORDERS, List.of("ORDSEQ", "CUSTREF"), rows))
                .containsExactly("CUSTOMER_REFERENCE_CODE", "ORDER_LINE_SEQUENCE_NUMBER");
    }

    /** A mixed index kept only its short-named column before: a partial key that merges distinct rows. */
    @Test
    void aMixedIndexKeepsEveryColumn() {
        final List<String[]> rows = List.of(col("SHORTK", "SHORTK"), col("LONG_KEY_COLUMN_NAME", "LKCOL"), col("LABEL", "LABEL"));

        assertThat(As400JdbcConnection.resolveIndexColumns(ORDERS, List.of("LONG_KEY_COLUMN_NAME", "SHORTK"), rows))
                .containsExactly("SHORTK", "LONG_KEY_COLUMN_NAME");
    }

    /** Column A is named B's system name: the index's long name means A, the name the driver returns. */
    @Test
    void aLongNameWinsOverAnotherColumnsSystemName() {
        final List<String[]> rows = List.of(col("ABC", "XYZ"), col("XYZ", "ABC"));

        assertThat(As400JdbcConnection.resolveIndexColumns(ORDERS, List.of("XYZ"), rows)).containsExactly("XYZ");
    }

    /** Debezium does not trim {@code getIndexInfo}'s column names; a padded one must still match. */
    @Test
    void paddedNamesStillMatch() {
        final List<String[]> rows = List.<String[]> of(col("UK", "UK"));

        assertThat(As400JdbcConnection.resolveIndexColumns(ORDERS, List.of("UK        "), rows)).containsExactly("UK");
    }

    /**
     * B's long name is X's system name: a driver returning system names gives (X, B), both resolving to B. A key
     * on B alone is short of the index's second column.
     */
    @Test
    void twoNamesLandingOnOneColumnLeaveTheTableUnkeyed() {
        final List<String[]> rows = List.of(col("B", "X"), col("LONG_NAME", "B"));

        assertThat(As400JdbcConnection.resolveIndexColumns(ORDERS, List.of("X", "B"), rows)).isEmpty();
    }

    /** Debezium leaves a null where {@code getIndexInfo} names no column, as a derived key can: no key, not a crash. */
    @Test
    void aNullIndexColumnLeavesTheTableUnkeyed() {
        final List<String[]> rows = List.<String[]> of(col("SHORTK", "SHORTK"));

        assertThat(As400JdbcConnection.resolveIndexColumns(ORDERS, Arrays.asList(null, "SHORTK"), rows)).isEmpty();
    }

    /** A key short of one index column is not unique; no key at all is the honest answer. */
    @Test
    void anUnmatchedIndexColumnLeavesTheTableUnkeyed() {
        final List<String[]> rows = List.<String[]> of(col("SHORTK", "SHORTK"));

        assertThat(As400JdbcConnection.resolveIndexColumns(ORDERS, List.of("SHORTK", "GONE"), rows)).isEmpty();
    }
}
