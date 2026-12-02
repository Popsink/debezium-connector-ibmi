/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.retrieve.RetrieveJournalPrefetchTest.FakeFetcher;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeader;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.OffsetStatus;

/**
 * Each call asks for the receiver variable its predecessor says it needs, see {@link ReceiveBufferSize}
 * (Popsink/data-plane#6819).
 */
@Timeout(10)
class RetrieveJournalBufferSizeTest {
    private static final int KIB = 1024;
    private static final int CEILING = 1024 * KIB;
    private static final JournalReceiver RECEIVER = new JournalReceiver("receiver", "receiverLibrary");
    private static final JournalPosition END = new JournalPosition(BigInteger.valueOf(100), RECEIVER);

    private final FakeFetcher fetcher = new FakeFetcher();

    private RetrieveJournal retrieveJournal(boolean prefetch) {
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(() -> mock(AS400.class))
                .withJournalInfo(new JournalInfo("JRN", "LIB", false)).withPrefetch(prefetch).withJournalBufferSize(CEILING)
                .build();
        return new RetrieveJournal(config, mock(JournalInfoRetrieval.class), fetcher);
    }

    private static JournalProcessedPosition position(long offset) {
        return new JournalProcessedPosition(BigInteger.valueOf(offset), RECEIVER, Instant.EPOCH, false);
    }

    private static PositionRange range(long from) {
        return new PositionRange(false, position(from), END);
    }

    private static FirstHeader bufferFull(long next) {
        return new FirstHeader(1000, 64, 10, OffsetStatus.MORE_DATA_NEW_OFFSET, position(next));
    }

    /** the whole range fitted, in {@code bytes} */
    private static FirstHeader rangeRead(int bytes) {
        return new FirstHeader(bytes, 64, 10, OffsetStatus.DATA, new JournalProcessedPosition(END, Instant.EPOCH, true));
    }

    private static FirstHeader rangeRead() {
        return rangeRead(1000);
    }

    private static FirstHeader nothing() {
        return new FirstHeader(0, 0, 0, OffsetStatus.NO_DATA, new JournalProcessedPosition(END, Instant.EPOCH, true));
    }

    @Test
    void aFullCallGoesToTheCeilingAndTheNextIsSizedByWhatTheLastOneReturned() throws Exception {
        final RetrieveJournal rj = retrieveJournal(false);
        fetcher.answer(bufferFull(10));
        fetcher.answer(bufferFull(20));
        fetcher.answer(rangeRead(300 * KIB));
        fetcher.answer(rangeRead());
        fetcher.answer(nothing());

        rj.retrieveJournal(position(1), range(1));
        rj.retrieveJournal(position(10));
        rj.retrieveJournal(position(20));
        rj.retrieveJournal(position(50), range(50));
        rj.retrieveJournal(position(60), range(60));

        assertEquals(List.of(128 * KIB, CEILING, CEILING, 600 * KIB, 128 * KIB), fetcher.bufferLengths,
                "twice the 300 KiB the burst ended with, then the floor for a few entries");
        assertEquals(128 * KIB, rj.bufferSize(), "and the floor after a call that found nothing");
    }

    @Test
    void thePrefetchIsSizedByTheFullBlockItContinues() throws Exception {
        final RetrieveJournal rj = retrieveJournal(true);
        fetcher.answer(bufferFull(10));
        fetcher.answer(rangeRead(200 * KIB));

        rj.retrieveJournal(position(1), range(1));
        assertTrue(fetcher.awaitCalls(2));
        assertEquals(RetrievalState.Success, rj.retrieveJournal(position(10)));

        assertEquals(List.of(128 * KIB, CEILING), fetcher.bufferLengths);
        assertEquals(400 * KIB, rj.bufferSize(), "twice what the prefetched block returned");
    }

    @Test
    void anEntryLargerThanTheBufferIsRetriedWithALargerOneRatherThanSkipped() throws Exception {
        final RetrieveJournal rj = retrieveJournal(true);
        // the server returns no entry at all and a continuation at the entry that did not fit
        fetcher.answer(new FirstHeader(100, 0, 0, OffsetStatus.MORE_DATA_NEW_OFFSET, position(1)));
        fetcher.answer(rangeRead());

        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(1), range(1)),
                "the caller asks again straight away");
        assertEquals(position(1), rj.getPosition(), "the position does not move past the entry, nor to the end of the range");
        assertFalse(rj.prefetchInFlight(), "nothing to prefetch, the retry starts from the position");

        assertEquals(RetrievalState.Success, rj.retrieveJournal(position(1), range(1)));
        assertEquals(List.of(128 * KIB, CEILING), fetcher.bufferLengths);
    }
}
