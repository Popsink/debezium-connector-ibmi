/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.retrieve.RetrieveJournal.Block;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeader;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.OffsetStatus;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.DetailedJournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalReceiverInfo;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalStatus;

/**
 * {@link RetrieveJournal#reachedHead()} is what the streaming loop waits {@code poll.interval.ms} on
 * (Popsink/data-plane#6818). {@code Success} alone does not say it: a range is also cut at {@code max.entries}
 * and at the end of every receiver, and pausing there would slow a catch-up by a poll interval per range.
 */
class RetrieveJournalReachedHeadTest {

    private static final JournalReceiver OLDER = new JournalReceiver("RCV0001", "LIB");
    private static final JournalReceiver ATTACHED = new JournalReceiver("RCV0002", "LIB");
    private static final long HEAD = 100;

    private final JournalInfoRetrieval journalInfoRetrieval = mock(JournalInfoRetrieval.class);
    private final Deque<FirstHeader> answers = new ArrayDeque<>();
    private final List<PositionRange> ranges = new ArrayList<>();

    private static DetailedJournalReceiver receiver(JournalReceiver receiver, JournalStatus status, long end) {
        return new DetailedJournalReceiver(new JournalReceiverInfo(receiver, new Date(1), status, Optional.of(1)),
                BigInteger.ONE, BigInteger.valueOf(end), Optional.empty(), 1, 1);
    }

    private RetrieveJournal retrieveJournal(int maxServerSideEntries) throws Exception {
        final DetailedJournalReceiver older = receiver(OLDER, JournalStatus.OnlineSavedDetached, 50);
        final DetailedJournalReceiver head = receiver(ATTACHED, JournalStatus.Attached, HEAD);
        when(journalInfoRetrieval.getDelayedDetailedJournalReceiver(any(), any())).thenReturn(Optional.of(head));
        when(journalInfoRetrieval.getReceivers(any(), any())).thenAnswer(invocation -> new ArrayList<>(List.of(older, head)));
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(() -> mock(AS400.class))
                .withJournalInfo(new JournalInfo("JRN", "LIB", false)).withPrefetch(false)
                .withMaxServerSideEntries(maxServerSideEntries).build();
        return new RetrieveJournal(config, journalInfoRetrieval, (as400, from, range, bufferLength) -> {
            ranges.add(range);
            final JournalProcessedPosition end = new JournalProcessedPosition(range.end(), Instant.EPOCH, true);
            return new Block(new byte[0], answers.remove(), end, range, "123456/QUSER/QZRCSRVS");
        });
    }

    private static JournalProcessedPosition at(JournalReceiver receiver, long offset) {
        return new JournalProcessedPosition(BigInteger.valueOf(offset), receiver, Instant.EPOCH, true);
    }

    /** the range was read to its end */
    private static FirstHeader rangeRead() {
        return new FirstHeader(1000, 64, 10, OffsetStatus.DATA, at(ATTACHED, HEAD));
    }

    /** a filtered read where none of the range was ours: CPF7062 */
    private static FirstHeader nothingOfOurs() {
        return new FirstHeader(0, 0, 0, OffsetStatus.NO_DATA, at(ATTACHED, HEAD));
    }

    /** the buffer filled up before the end of the range, the rest starts at {@code next} */
    private static FirstHeader bufferFull(long next) {
        return new FirstHeader(1000, 64, 10, OffsetStatus.MORE_DATA_NEW_OFFSET, at(ATTACHED, next));
    }

    @Test
    void aRangeReadToTheHeadReachedIt() throws Exception {
        final RetrieveJournal rj = retrieveJournal(RetrieveConfig.DEFAULT_MAX_SERVER_SIDE_ENTRIES);
        answers.add(rangeRead());

        assertEquals(RetrievalState.Success, rj.retrieveJournal(at(ATTACHED, 10)));
        assertEquals(BigInteger.valueOf(HEAD), ranges.get(0).end().offset());
        assertTrue(rj.reachedHead());
    }

    /** The case that spun: a live head moved by other tables, a filtered read that found none of ours. */
    @Test
    void aFilteredReadThatFoundNothingUpToTheHeadReachedIt() throws Exception {
        final RetrieveJournal rj = retrieveJournal(RetrieveConfig.DEFAULT_MAX_SERVER_SIDE_ENTRIES);
        answers.add(nothingOfOurs());

        assertEquals(RetrievalState.Success, rj.retrieveJournal(at(ATTACHED, 10)));
        assertTrue(rj.reachedHead());
    }

    /** On a caching journal, a proven head the probe's buffer stopped short of what is already readable. */
    @Test
    void aProvenHeadCutShortByTheProbeIsNotTheHead() throws Exception {
        final RetrieveJournal rj = retrieveJournal(RetrieveConfig.DEFAULT_MAX_SERVER_SIDE_ENTRIES);
        when(journalInfoRetrieval.headCutShort(any())).thenReturn(true);
        answers.add(rangeRead());

        assertEquals(RetrievalState.Success, rj.retrieveJournal(at(ATTACHED, 10)));
        assertEquals(BigInteger.valueOf(HEAD), ranges.get(0).end().offset());
        assertFalse(rj.reachedHead(), "more is readable past it, the next read follows straight on");
    }

    @Test
    void aRangeCutAtMaxEntriesDidNotReachTheHead() throws Exception {
        final RetrieveJournal rj = retrieveJournal(20);
        answers.add(rangeRead());

        assertEquals(RetrievalState.Success, rj.retrieveJournal(at(ATTACHED, 10)));
        assertEquals(BigInteger.valueOf(30), ranges.get(0).end().offset());
        assertFalse(rj.reachedHead(), "the next range follows straight on");
    }

    @Test
    void aRangeEndingWithAnOlderReceiverDidNotReachTheHead() throws Exception {
        final RetrieveJournal rj = retrieveJournal(RetrieveConfig.DEFAULT_MAX_SERVER_SIDE_ENTRIES);
        answers.add(rangeRead());

        assertEquals(RetrievalState.Success, rj.retrieveJournal(at(OLDER, 10)));
        assertEquals(new JournalPosition(BigInteger.valueOf(50), OLDER), ranges.get(0).end());
        assertFalse(rj.reachedHead(), "the attached receiver is read next, without waiting");
    }

    @Test
    void aFullBufferDidNotReachTheHeadButItsContinuationDoes() throws Exception {
        final RetrieveJournal rj = retrieveJournal(RetrieveConfig.DEFAULT_MAX_SERVER_SIDE_ENTRIES);
        answers.add(bufferFull(60));
        answers.add(rangeRead());

        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(at(ATTACHED, 10)));
        assertFalse(rj.reachedHead());

        // the continuation reuses the range, so the head it ends at is the one it was resolved against
        assertEquals(RetrievalState.Success, rj.retrieveJournal(at(ATTACHED, 60)));
        assertEquals(2, ranges.size());
        assertEquals(ranges.get(0).end(), ranges.get(1).end());
        assertTrue(rj.reachedHead());
    }

    @Test
    void nothingToReadIsNotMistakenForReachingTheHeadByAnEarlierRead() throws Exception {
        final RetrieveJournal rj = retrieveJournal(RetrieveConfig.DEFAULT_MAX_SERVER_SIDE_ENTRIES);
        answers.add(rangeRead());
        rj.retrieveJournal(at(ATTACHED, 10));
        assertTrue(rj.reachedHead());

        // already at the head: no call is made, and the flag says nothing about a read that did not happen
        assertEquals(RetrievalState.NotCalled, rj.retrieveJournal(at(ATTACHED, HEAD)));
        assertFalse(rj.reachedHead());
        assertEquals(1, ranges.size());
    }
}
