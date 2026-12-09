/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.data.types.As400TextFactory;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalCriteria.JournalCode;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalCriteria.JournalEntryType;

/**
 * A transaction-buffered source reads its journal filtered on its files like every other source, and asks
 * for the commit entries with {@code *IGNFILSLT}: they belong to no file, so {@code *ALLSLT} would drop
 * every transaction boundary (data-plane#6799). Without transaction management nothing changes.
 */
class RetrieveJournalReadCriteriaTest {
    private static final As400TextFactory EBCDIC = As400TextFactory.forCcsid(37);
    private static final List<FileFilter> FILES = List.of(new FileFilter("LIB", "ORDERS"));
    private static final JournalReceiver RECEIVER = new JournalReceiver("RCV1", "LIB");
    private static final PositionRange RANGE = new PositionRange(false,
            new JournalProcessedPosition(BigInteger.ONE, RECEIVER, Instant.EPOCH, false), new JournalPosition(BigInteger.TEN, RECEIVER));

    @Test
    void aTransactionBufferedReadIsFilteredAndKeepsEveryCommitEntry() {
        final String criteria = text(criteria(true, FILES));
        assertTrue(criteria.contains("ORDERS    LIB       *ALL      "), "the read carries the file list");
        assertTrue(criteria.contains("C         *IGNFILSLT"), criteria);
        assertTrue(criteria.contains("D         *ALLSLT   R         *ALLSLT   "), "row and file entries stay restricted to the files");
    }

    @Test
    void withoutTransactionManagementTheCriteriaAreUnchanged() {
        final ParameterListBuilder before = new ParameterListBuilder(EBCDIC);
        before.init();
        before.filterJournalEntryType(new JournalEntryType[]{ JournalEntryType.PT, JournalEntryType.PX, JournalEntryType.UP,
                JournalEntryType.UB, JournalEntryType.DL, JournalEntryType.DR, JournalEntryType.CT, JournalEntryType.CG,
                JournalEntryType.SC, JournalEntryType.CM, JournalEntryType.RB, JournalEntryType.CR });
        before.filterJournalCodes(new JournalCode[]{ JournalCode.D, JournalCode.R, JournalCode.C, JournalCode.F });
        before.withFileFilters(FILES);
        before.withRange(RANGE);

        assertArrayEquals(before.build()[4].getInputData(), criteria(false, FILES));
        assertFalse(text(criteria(false, FILES)).contains("*IGNFILSLT"));
    }

    /** A file emptied in one operation journals only an {@code F.CR} (Popsink/data-plane#7024). */
    @Test
    void aMemberClearIsReadForTheCapturedFilesOnly() {
        for (final boolean transactions : new boolean[]{ false, true }) {
            final String criteria = text(criteria(transactions, FILES));
            assertTrue(criteria.contains("F         *ALLSLT   "), criteria);
            assertTrue(criteria.contains("CR        "), criteria);
        }
    }

    /** Past 300 files there is no file selection for the commit entries to ignore. */
    @Test
    void anUnfilteredTransactionBufferedReadSelectsEveryCodeTheSameWay() {
        assertFalse(text(criteria(true, List.of())).contains("*IGNFILSLT"));
    }

    private static byte[] criteria(boolean transactions, List<FileFilter> files) {
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(() -> mock(AS400.class)).withTextFactory(EBCDIC)
                .withJournalInfo(new JournalInfo("JRN", "LIB", false)).withServerFiltering(true).withTransactions(transactions)
                .withIncludeFiles(files).withPointerHandleThreshold(1L).build();
        return new RetrieveJournal(config, mock(JournalInfoRetrieval.class)).readParameters(RANGE, ParameterListBuilder.DEFAULT_JOURNAL_BUFFER_SIZE)[4].getInputData();
    }

    private static String text(byte[] bytes) {
        return (String) EBCDIC.text(bytes.length).toObject(bytes);
    }
}
