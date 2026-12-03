/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.math.BigInteger;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.data.types.As400TextFactory;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.DetailedJournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalReceiverInfo;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalStatus;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * On a caching journal the range end is the newest entry the server has proven readable, not a head aged
 * by the cache wait time (issue #104): the stretch from the proven head to live is asked for and the last
 * entry returned becomes the proven head.
 */
@ExtendWith(MockitoExtension.class)
class JournalInfoRetrievalVerifiedHeadTest {
    @Mock
    AS400 as400;
    private final JournalInfo caching = new JournalInfo("JRN", "LIB", true);
    private final JournalReceiver receiver = new JournalReceiver("RCV1", "LIB");
    private JournalInfoRetrieval retrieval;
    private long nowMs;
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(JournalInfoRetrieval.class);

    @BeforeEach
    void setup() throws Exception {
        // a cache wait and an additional delay that would hold the head back a long way if they were applied
        retrieval = spy(new JournalInfoRetrieval(As400TextFactory.forCcsid(37), 30_000L, 5_000L, 250L));
        retrieval.clockMs = () -> nowMs;
        // no receiver detached before the attached one, unless a test says otherwise
        lenient().doReturn(List.of()).when(retrieval).getReceivers(any(), any());
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLog() {
        logger.detachAppender(logs);
    }

    private List<String> infos() {
        return logs.list.stream().filter(e -> e.getLevel() == Level.INFO).map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static DetailedJournalReceiver detached(JournalReceiver rcv, long attachedAt, long start, long end) {
        return new DetailedJournalReceiver(
                new JournalReceiverInfo(rcv, new Date(attachedAt), JournalStatus.OnlineSavedDetached, Optional.of(1)),
                BigInteger.valueOf(start), BigInteger.valueOf(end), Optional.empty(), 1000, end - start + 1);
    }

    private DetailedJournalReceiver head(long end) {
        return head(receiver, end);
    }

    private DetailedJournalReceiver head(JournalReceiver rcv, long end) {
        return new DetailedJournalReceiver(new JournalReceiverInfo(rcv, new Date(), JournalStatus.Attached, Optional.of(1)),
                BigInteger.ONE, BigInteger.valueOf(end), Optional.empty(), 1000, end);
    }

    private void live(DetailedJournalReceiver head) throws Exception {
        doReturn(head).when(retrieval).getCurrentDetailedJournalReceiver(as400, caching);
    }

    /** what the server returns for the unfiltered stretch {@code [from, to]}: the newest entry flushed, or nothing */
    private void flushedUpTo(JournalReceiver rcv, long from, long to, Long newest) throws Exception {
        doReturn(Optional.ofNullable(newest).map(BigInteger::valueOf)).when(retrieval)
                .newestRetrievable(as400, caching, rcv, BigInteger.valueOf(from), BigInteger.valueOf(to));
    }

    private BigInteger end(Optional<DetailedJournalReceiver> head) {
        return head.orElseThrow().end();
    }

    @Test
    void aFlushedLiveHeadIsUsedAsIsWithNoDelay() throws Exception {
        final DetailedJournalReceiver live = head(100);
        live(live);
        flushedUpTo(receiver, 100, 100, 100L);

        assertEquals(Optional.of(live), retrieval.getDelayedDetailedJournalReceiver(as400, caching));
    }

    @Test
    void aCachedLiveHeadIsReadUpToTheNewestEntryFlushed() throws Exception {
        final DetailedJournalReceiver first = head(100);
        live(first);
        flushedUpTo(receiver, 100, 100, 100L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        final DetailedJournalReceiver second = head(120);
        live(second);
        flushedUpTo(receiver, 101, 120, 112L);
        // the stretch above the proven head is asked for once; the range grows to the last entry it held
        final Optional<DetailedJournalReceiver> grown = retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertEquals(BigInteger.valueOf(112), end(grown));
        assertTrue(grown.get().isSameReceiver(second));

        final DetailedJournalReceiver third = head(140);
        live(third);
        flushedUpTo(receiver, 113, 140, 140L);
        // everything below the live head has flushed meanwhile: the range reaches it
        assertEquals(BigInteger.valueOf(140), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));
        verify(retrieval, times(3)).newestRetrievable(any(), any(), any(), any(), any());
    }

    @Test
    void nothingProvenYetMeansNothingToReadUntilTheFirstHeadSeenFlushes() throws Exception {
        final DetailedJournalReceiver first = head(100);
        live(first);
        flushedUpTo(receiver, 100, 100, null);
        assertTrue(retrieval.getDelayedDetailedJournalReceiver(as400, caching).isEmpty());

        // the stretch keeps starting at the first head seen until something in it flushes
        final DetailedJournalReceiver second = head(120);
        live(second);
        flushedUpTo(receiver, 100, 120, null);
        assertTrue(retrieval.getDelayedDetailedJournalReceiver(as400, caching).isEmpty());

        flushedUpTo(receiver, 100, 120, 110L);
        assertEquals(BigInteger.valueOf(110), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));
    }

    /** as {@link #flushedUpTo}, saying whether the probe's buffer filled up before the flushed entries ran out */
    private void flushedUpTo(JournalReceiver rcv, long from, long to, long newest, boolean bufferFull) throws Exception {
        doAnswer(invocation -> {
            retrieval.lastStretchCutShort = bufferFull;
            return Optional.of(BigInteger.valueOf(newest));
        }).when(retrieval).newestRetrievable(as400, caching, rcv, BigInteger.valueOf(from), BigInteger.valueOf(to));
    }

    /**
     * A busy journal can flush more than one probe buffer between two polls: the head proven is then only as far
     * as the buffer went, more is readable past it, and reaching it is not catching up (Popsink/data-plane#6818).
     * Stopping at the cache is: what is past it cannot be read yet.
     */
    @Test
    void aProvenHeadCutShortByTheProbeBufferIsReportedAsSuch() throws Exception {
        live(head(100));
        flushedUpTo(receiver, 100, 100, 100, false);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertFalse(retrieval.headCutShort(caching));

        live(head(5000));
        flushedUpTo(receiver, 101, 5000, 3000, true);
        assertEquals(BigInteger.valueOf(3000), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));
        assertTrue(retrieval.headCutShort(caching));

        flushedUpTo(receiver, 3001, 5000, 4800, false);
        assertEquals(BigInteger.valueOf(4800), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));
        assertFalse(retrieval.headCutShort(caching), "stopped by the cache");

        live(head(4800));
        // proven up to live: no probe, and nothing left over from an earlier poll
        retrieval.lastStretchCutShort = true;
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertFalse(retrieval.headCutShort(caching));
    }

    @Test
    void anUnmovedHeadIsNotAskedForAgainOnceProven() throws Exception {
        final DetailedJournalReceiver live = head(100);
        live(live);
        flushedUpTo(receiver, 100, 100, 100L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        live(head(100));
        assertEquals(BigInteger.valueOf(100), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));
        verify(retrieval, times(1)).newestRetrievable(any(), any(), any(), any(), any());
    }

    @Test
    void theProvenHeadIsKeptWhileNothingAboveItHasFlushed() throws Exception {
        final DetailedJournalReceiver first = head(100);
        live(first);
        flushedUpTo(receiver, 100, 100, 100L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        final DetailedJournalReceiver second = head(120);
        live(second);
        flushedUpTo(receiver, 101, 120, null);
        assertEquals(Optional.of(first), retrieval.getDelayedDetailedJournalReceiver(as400, caching));
    }

    @Test
    void aStretchCutShortByTheBufferStillAdvancesAndIsAskedForAgain() throws Exception {
        final DetailedJournalReceiver first = head(100);
        live(first);
        flushedUpTo(receiver, 100, 100, 100L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        final DetailedJournalReceiver burst = head(1000);
        live(burst);
        flushedUpTo(receiver, 101, 1000, 500L);
        assertEquals(BigInteger.valueOf(500), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));

        // the head has not moved but is not proven yet: the rest of the stretch is asked for on the next poll
        flushedUpTo(receiver, 501, 1000, 1000L);
        assertEquals(BigInteger.valueOf(1000), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));
    }

    @Test
    void aRolledReceiverStartsProvingAgainOnTheNewOne() throws Exception {
        final DetailedJournalReceiver old = head(100);
        live(old);
        flushedUpTo(receiver, 100, 100, 100L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        final JournalReceiver next = new JournalReceiver("RCV2", "LIB");
        final DetailedJournalReceiver rolled = head(next, 5);
        live(rolled);
        flushedUpTo(next, 5, 5, null);
        // the proven head is on another receiver and cannot anchor a stretch on this one: it is kept as is
        assertEquals(Optional.of(old), retrieval.getDelayedDetailedJournalReceiver(as400, caching));

        final DetailedJournalReceiver grown = head(next, 50);
        live(grown);
        flushedUpTo(next, 5, 50, 30L);
        final Optional<DetailedJournalReceiver> proven = retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertEquals(BigInteger.valueOf(30), end(proven));
        assertTrue(proven.get().isSameReceiver(grown));
    }

    @Test
    void aJournalThatDoesNotCacheIsNotAskedAnything() throws Exception {
        final JournalInfo plain = new JournalInfo("JRN", "LIB", false);
        doReturn(head(100)).when(retrieval).getCurrentDetailedJournalReceiver(as400, plain);

        retrieval.getDelayedDetailedJournalReceiver(as400, plain);
        verify(retrieval, never()).newestRetrievable(any(), any(), any(), any(), any());
    }

    @Test
    void aJournalSwitchedToCachingWhileRunningIsReadUpToTheProvenHead() throws Exception {
        final JournalInfo startedPlain = new JournalInfo("JRN", "LIB", false);
        doReturn(head(100)).when(retrieval).getCurrentDetailedJournalReceiver(as400, startedPlain);
        retrieval.getDelayedDetailedJournalReceiver(as400, startedPlain);
        verify(retrieval, never()).newestRetrievable(any(), any(), any(), any(), any());
        assertEquals(5_000L, retrieval.headDelayMs(startedPlain));

        // CHGJRN JRNCACHE(*YES) while running: the flag read with the next poll's receiver switches the regime
        retrieval.observeCaching(startedPlain, true);
        final DetailedJournalReceiver live = head(120);
        doReturn(live).when(retrieval).getCurrentDetailedJournalReceiver(as400, startedPlain);
        doReturn(Optional.of(BigInteger.valueOf(120))).when(retrieval)
                .newestRetrievable(as400, startedPlain, receiver, BigInteger.valueOf(120), BigInteger.valueOf(120));

        assertEquals(Optional.of(live), retrieval.getDelayedDetailedJournalReceiver(as400, startedPlain));
        assertEquals(35_000L, retrieval.headDelayMs(startedPlain));
    }

    @Test
    void aFlagReadBetweenTwoRangesOnlyTakesEffectWithTheNextRange() throws Exception {
        final JournalInfo startedPlain = new JournalInfo("JRN", "LIB", false);
        doReturn(head(100)).when(retrieval).getCurrentDetailedJournalReceiver(as400, startedPlain);
        retrieval.getDelayedDetailedJournalReceiver(as400, startedPlain);

        // e.g. read by getCurrentPosition for the diagnostics while the range resolved on the timer is read
        retrieval.observeCaching(startedPlain, true);
        assertEquals(5_000L, retrieval.headDelayMs(startedPlain), "the range in progress keeps the regime it was resolved with");
        verify(retrieval, never()).newestRetrievable(any(), any(), any(), any(), any());
    }

    @Test
    void aJournalThatStopsCachingWhileRunningGoesBackToTheTimer() throws Exception {
        live(head(100));
        flushedUpTo(receiver, 100, 100, 100L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        retrieval.observeCaching(caching, false);
        live(head(120));
        // the timer starts again from now, so nothing is old enough yet, and nothing is asked of the server
        assertTrue(retrieval.getDelayedDetailedJournalReceiver(as400, caching).isEmpty());
        verify(retrieval, times(1)).newestRetrievable(any(), any(), any(), any(), any());
        assertEquals(5_000L, retrieval.headDelayMs(caching));
    }

    /**
     * The captured files are quiet while the rest of the journal is busy: the filtered probe proves nothing. A
     * receiver change writes the cache out, so the receiver it detaches is proven whole and the position follows
     * the change instead of staying pinned on it (Popsink/data-plane#6400).
     */
    @Test
    void aReceiverChangeProvesTheDetachedReceiverWholeWithoutAProbe() throws Exception {
        live(head(100));
        flushedUpTo(receiver, 100, 100, 100L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        // other files write 100 -> 560, none of the captured ones
        live(head(560));
        flushedUpTo(receiver, 101, 560, null);
        assertEquals(BigInteger.valueOf(100), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));

        final JournalReceiver next = new JournalReceiver("RCV2", "LIB");
        final DetailedJournalReceiver rolled = head(next, 3);
        live(rolled);
        doReturn(List.of(detached(receiver, 1, 1, 561), rolled)).when(retrieval).getReceivers(as400, caching);
        flushedUpTo(next, 3, 3, null);
        final Optional<DetailedJournalReceiver> proven = retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertTrue(proven.get().isSameReceiver(detached(receiver, 1, 1, 561)));
        assertEquals(BigInteger.valueOf(561), end(proven));

        // the receiver list is read once per receiver change, not with every poll
        live(head(next, 40));
        flushedUpTo(next, 3, 40, null);
        assertEquals(BigInteger.valueOf(561), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));
        verify(retrieval, times(2)).getReceivers(as400, caching);
    }

    /**
     * After a restart nothing is proven and the anchor is the head at restart: every receiver detached before
     * the attached one is readable all the same, whatever the probe finds above the anchor.
     */
    @Test
    void aRestartProvesTheReceiversDetachedBeforeTheAttachedOne() throws Exception {
        final JournalReceiver rcv3 = new JournalReceiver("RCV3", "LIB");
        final DetailedJournalReceiver live = head(rcv3, 50);
        live(live);
        final JournalReceiver rcv2 = new JournalReceiver("RCV2", "LIB");
        doReturn(List.of(detached(receiver, 1, 1, 100), detached(rcv2, 2, 1, 300), live)).when(retrieval)
                .getReceivers(as400, caching);
        flushedUpTo(rcv3, 50, 50, null);

        final Optional<DetailedJournalReceiver> proven = retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertEquals(rcv2, proven.get().info().receiver());
        assertEquals(BigInteger.valueOf(300), end(proven));
        assertEquals(Optional.of(new JournalPosition(BigInteger.valueOf(300), rcv2)), retrieval.provenHead(caching));
    }

    @Test
    void aProbeThatFindsSomethingOnTheAttachedReceiverStillWins() throws Exception {
        final JournalReceiver rcv2 = new JournalReceiver("RCV2", "LIB");
        final DetailedJournalReceiver live = head(rcv2, 50);
        live(live);
        doReturn(List.of(detached(receiver, 1, 1, 100), live)).when(retrieval).getReceivers(as400, caching);
        flushedUpTo(rcv2, 50, 50, 50L);

        assertEquals(Optional.of(live), retrieval.getDelayedDetailedJournalReceiver(as400, caching));
    }

    @Test
    void aFailureToReadTheReceiverListIsTriedAgainWithTheNextPoll() throws Exception {
        final JournalReceiver rcv2 = new JournalReceiver("RCV2", "LIB");
        final DetailedJournalReceiver live = head(rcv2, 50);
        live(live);
        doThrow(new Exception("connection reset")).doReturn(List.of(detached(receiver, 1, 1, 100), live)).when(retrieval)
                .getReceivers(as400, caching);
        flushedUpTo(rcv2, 50, 50, null);

        assertThrows(Exception.class, () -> retrieval.getDelayedDetailedJournalReceiver(as400, caching));
        assertEquals(BigInteger.valueOf(100), end(retrieval.getDelayedDetailedJournalReceiver(as400, caching)));
    }

    /** A head that stops moving while live moves on is said once at INFO, and so is its moving again. */
    @Test
    void aStalledProvenHeadIsReportedOnceAtInfo() throws Exception {
        live(head(100));
        flushedUpTo(receiver, 100, 100, 100L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        live(head(200));
        flushedUpTo(receiver, 101, 200, null);
        nowMs = 29_999;
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertTrue(infos().isEmpty(), "within the cache wait the cache may still hold it");

        nowMs = 30_000;
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        nowMs = 90_000;
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertEquals(1, infos().size(), infos().toString());
        assertTrue(infos().get(0).contains("has not moved for 30000ms"), infos().get(0));

        flushedUpTo(receiver, 101, 200, 150L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertEquals(2, infos().size(), infos().toString());
        assertTrue(infos().get(1).contains("moves again"), infos().get(1));
    }

    /** An idle journal is not a stall: the first entry written after a long quiet spell is not reported at once. */
    @Test
    void aHeadProvenUpToLiveDoesNotAgeIntoAStall() throws Exception {
        live(head(100));
        flushedUpTo(receiver, 100, 100, 100L);
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        nowMs = 3_600_000;
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        live(head(101));
        flushedUpTo(receiver, 101, 101, null);
        nowMs = 3_600_500;
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);
        assertTrue(infos().isEmpty(), infos().toString());
    }
}
