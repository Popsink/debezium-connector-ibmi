/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.data.types.As400TextFactory;
import io.debezium.ibmi.db2.journal.retrieve.RetrieveJournal.Block;
import io.debezium.ibmi.db2.journal.retrieve.exception.InvalidJournalRangeException;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeader;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.OffsetStatus;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.DetailedJournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalReceiverInfo;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalStatus;

/**
 * A source behind the journal head reads the rest of a range that filled the buffer in consecutive sub-ranges, each on
 * a connection of its own, and installs the blocks in sequence order (Popsink/data-plane#6878). A fake server holds one
 * receiver of entries numbered from 1; what is checked is that every entry is read once and in order, that the calls
 * do overlap on distinct connections, and when no other connection is used.
 */
@Timeout(20)
class RetrieveJournalParallelReadTest {
    private static final JournalReceiver RCV1 = new JournalReceiver("RCV1", "LIB");
    private static final JournalReceiver RCV2 = new JournalReceiver("RCV2", "LIB");
    /** the RJNE0200 entry header up to and including its bit flags */
    private static final int ENTRY_LENGTH = 219;
    private static final int FIRST_ENTRY = 64;
    /** a buffer that 40 entries fill */
    private static final int BUFFER = FIRST_ENTRY + 40 * ENTRY_LENGTH;

    private final JournalInfoRetrieval retrieval = mock(JournalInfoRetrieval.class);
    private final AS400 main = mock(AS400.class);
    /** the connections opened past the main one, in order */
    private final List<AS400> opened = new CopyOnWriteArrayList<>();
    private final FakeServer server = new FakeServer();
    private final AtomicLong nanos = new AtomicLong();
    private JournalInfo journal = new JournalInfo("JRN", "LIB", false);
    /** journal.read.connections.initial */
    private int initial = 1;
    /** journal.read.connections.backlog.buffers */
    private int backlogBuffers = RetrieveConfig.DEFAULT_CATCH_UP_BACKLOG_BUFFERS;
    /** how many times a connection past the main one was asked for */
    private final AtomicInteger opening = new AtomicInteger();
    /** the host refuses connections past the main one */
    private volatile boolean refuseOpening;
    /** run each time the main connection is looked up */
    private volatile Runnable onMainLookup = () -> {
    };

    @BeforeEach
    void setup() {
        when(main.isConnected(AS400.COMMAND)).thenReturn(true);
    }

    private void headAt(long end) throws Exception {
        final DetailedJournalReceiver head = receiver(RCV1, 1, JournalStatus.Attached, end);
        when(retrieval.getDelayedDetailedJournalReceiver(any(), any())).thenReturn(Optional.of(head));
        when(retrieval.getReceivers(any(), any())).thenReturn(List.of(head));
    }

    private static DetailedJournalReceiver receiver(JournalReceiver rcv, long attachedAt, JournalStatus status, long end) {
        return new DetailedJournalReceiver(new JournalReceiverInfo(rcv, new Date(attachedAt), status, Optional.empty()),
                BigInteger.ONE, BigInteger.valueOf(end), Optional.empty(), 1000, end);
    }

    private RetrieveJournal retrieveJournal(int connections) {
        return retrieveJournal(connections, PointerHandles.DEFAULT_THRESHOLD);
    }

    private RetrieveJournal retrieveJournal(int connections, long pointerHandleThreshold) {
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(() -> {
            onMainLookup.run();
            return main;
        }).withTextFactory(As400TextFactory.forCcsid(37)).withJournalInfo(journal)
                .withJournalBufferSize(BUFFER).withPointerHandleThreshold(pointerHandleThreshold)
                .withReadConnections(connections, () -> {
                    opening.incrementAndGet();
                    if (refuseOpening) {
                        throw new IOException("Failed to reconnect");
                    }
                    final AS400 extra = mock(AS400.class);
                    when(extra.isConnected(AS400.COMMAND)).thenReturn(true);
                    opened.add(extra);
                    return extra;
                }).withInitialReadConnections(initial).withCatchUpBacklogBuffers(backlogBuffers).build();
        return new RetrieveJournal(config, retrieval, server, System::currentTimeMillis, as400 -> "0", nanos::get);
    }

    private static JournalProcessedPosition position(long offset, boolean processed) {
        return new JournalProcessedPosition(BigInteger.valueOf(offset), RCV1, Instant.EPOCH, processed);
    }

    private static PositionRange range(long from, boolean processed, long to) {
        return new PositionRange(false, position(from, processed), new JournalPosition(BigInteger.valueOf(to), RCV1));
    }

    /** Polls as the streaming loop does, until the read reaches the head, and returns the entries read in order. */
    private static List<Long> readToHead(RetrieveJournal rj, JournalProcessedPosition from) throws Exception {
        final List<Long> read = new ArrayList<>();
        JournalProcessedPosition position = from;
        for (int poll = 0; poll < 10_000; poll++) {
            final RetrievalState state = rj.retrieveJournal(position);
            if (state.hasData()) {
                while (rj.nextEntry()) {
                    read.add(rj.getEntryHeader().getSequenceNumber().longValue());
                }
            }
            position = new JournalProcessedPosition(rj.getPosition());
            if (state == RetrievalState.NotCalled || rj.reachedHead()) {
                return read;
            }
        }
        throw new AssertionError("never reached the head");
    }

    /** the whole backlog is one range: resolved once, and never again because a block came in the wrong order */
    private void noRangeRecalculated() throws Exception {
        verify(retrieval, times(1)).getDelayedDetailedJournalReceiver(any(), any());
    }

    private static List<Long> sequence(long from, long to) {
        return LongStream.rangeClosed(from, to).boxed().toList();
    }

    @Test
    void aBacklogIsReadOverSeveralConnectionsOnceAndInOrder() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        server.delayMs = 5;
        final RetrieveJournal rj = retrieveJournal(3);

        assertEquals(sequence(1, 1000), readToHead(rj, position(0, true)));
        assertEquals(2, opened.size(), "the main connection and two more");
        assertEquals(3, server.connectionsUsed.size());
        assertTrue(server.maxInFlight.get() >= 2, "calls overlapped: " + server.maxInFlight.get());
        assertTrue(server.maxInFlight.get() <= 3, "never more calls than connections: " + server.maxInFlight.get());
        noRangeRecalculated();
    }

    @Test
    void subRangesThatFillTheBufferHaveTheirRestReadBeforeTheNextOnes() throws Exception {
        headAt(1500);
        server.entriesPerCall = 40;
        // a denser stretch: the sub-ranges cut for 40 entries a call no longer fit in one there
        server.limitWhere = from -> from >= 300 && from < 900;
        server.limitedEntriesPerCall = 7;
        final RetrieveJournal rj = retrieveJournal(4);

        assertEquals(sequence(1, 1500), readToHead(rj, position(0, true)));
        assertTrue(server.calls.stream().anyMatch(c -> !c.range().start().processed() && c.range().start().getOffset().longValue() > 1),
                "the rest of a sub-range was read from its continuation");
        noRangeRecalculated();
    }

    @Test
    void aSubRangeWhoseBufferFillsJustBeforeItsLastEntryIsFollowedByTheNextOne() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        // the sub-range 41..71 fills its buffer with 41..70: the server says to carry on from 71, its end
        server.limitWhere = from -> from == 41;
        server.limitedEntriesPerCall = 30;
        final RetrieveJournal rj = retrieveJournal(2);

        assertEquals(sequence(1, 1000), readToHead(rj, position(0, true)));
        assertFalse(server.calls.stream().anyMatch(c -> c.range().start().equals(position(71, false))),
                "71 comes with the sub-range fetched from it already");
        noRangeRecalculated();
    }

    @Test
    void aFilteredSubRangeWithNothingInItMovesOnToTheNext() throws Exception {
        headAt(2000);
        server.entriesPerCall = 40;
        // the captured files have no entries in this stretch: the server answers CPF7062, no data
        server.skipWhere = seq -> seq > 400 && seq <= 1200;
        final RetrieveJournal rj = retrieveJournal(2);

        final List<Long> expected = new ArrayList<>(sequence(1, 400));
        expected.addAll(sequence(1201, 2000));
        assertEquals(expected, readToHead(rj, position(0, true)));
        noRangeRecalculated();
    }

    @Test
    void theSubRangesAreFetchedAtOnceOnDistinctConnections() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(2);
        server.gate = new CountDownLatch(1);
        server.gateAfterCalls = 1;

        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertTrue(server.awaitInFlight(2), "both sub-ranges are asked for before the first is read");
        // the first block covered 1..40: three quarters of that a call
        assertEquals(range(1, false, 1000), server.calls.get(0).range());
        assertEquals(Set.of(range(41, false, 71), range(71, true, 101)), Set.of(server.calls.get(1).range(), server.calls.get(2).range()));
        final Set<AS400> onConnections = server.connectionsUsed;
        assertEquals(2, onConnections.size());
        assertTrue(onConnections.contains(main));
        assertTrue(onConnections.contains(opened.get(0)));
        server.gate.countDown();
    }

    @Test
    void oneConnectionReadsTheRestOfTheRangeInOneCall() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(1);

        assertEquals(sequence(1, 1000), readToHead(rj, position(0, true)));
        assertTrue(opened.isEmpty());
        assertEquals(1000, server.calls.get(1).range().end().getOffset().longValue(), "the prefetch asks for the rest of the range");
        assertEquals(1, server.maxInFlight.get());
    }

    @Test
    void aSourceAtTheHeadOpensNoOtherConnection() throws Exception {
        headAt(30);
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(4);

        assertEquals(sequence(1, 30), readToHead(rj, position(0, true)));
        assertTrue(rj.reachedHead());
        assertTrue(opened.isEmpty());
        assertEquals(0, rj.extraConnectionsOpen());
        assertEquals(1, server.calls.size());
    }

    @Test
    void theOtherConnectionsAreClosedOnceUnusedForTwoMinutes() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(3);
        readToHead(rj, position(0, true));
        assertEquals(2, rj.extraConnectionsOpen());

        // at the head: polls that read little, a few seconds apart
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(90));
        assertEquals(RetrievalState.NotCalled, rj.retrieveJournal(position(1000, true)));
        assertEquals(2, rj.extraConnectionsOpen(), "kept for a catch-up that comes back soon");

        nanos.addAndGet(TimeUnit.SECONDS.toNanos(31));
        rj.retrieveJournal(position(1000, true));
        assertEquals(0, rj.extraConnectionsOpen(), "an idle source holds the main connection only");
        opened.forEach(c -> verify(c).disconnectAllServices());
        verify(main, never()).disconnectAllServices();
    }

    @Test
    void aCachingJournalsAttachedReceiverIsNotCut() throws Exception {
        journal = new JournalInfo("JRN", "LIB", true);
        when(retrieval.isCaching(any())).thenReturn(true);
        headAt(1000);
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(3);

        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertTrue(server.awaitCalls(2));
        assertFalse(server.awaitCalls(3, 200), "the rest is read in one call: entries past its proven head may still be in the cache");
        assertEquals(range(41, false, 1000), server.calls.get(1).range());
        assertTrue(opened.isEmpty());
    }

    @Test
    void aDetachedReceiverOfACachingJournalIsCut() throws Exception {
        journal = new JournalInfo("JRN", "LIB", true);
        when(retrieval.isCaching(any())).thenReturn(true);
        final DetailedJournalReceiver detached = receiver(RCV1, 1, JournalStatus.OnlineSavedDetached, 1000);
        final DetailedJournalReceiver attached = receiver(RCV2, 2, JournalStatus.Attached, 5);
        when(retrieval.getDelayedDetailedJournalReceiver(any(), any())).thenReturn(Optional.of(attached));
        when(retrieval.getReceivers(any(), any())).thenReturn(List.of(detached, attached));
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(3);

        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertTrue(server.awaitCalls(4), "a receiver change wrote the cache out: the detached receiver is read to its end, in sub-ranges");
    }

    @Test
    void aPositionThatIsNotWhereTheSubRangesStartThrowsThemAllAway() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(3);
        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertTrue(server.awaitCalls(4));

        // e.g. reset by recovery: the range is worked out again from there, and read from there
        assertEquals(sequence(501, 1000), readToHead(rj, position(500, true)));
        assertEquals(range(500, true, 1000), server.calls.get(4).range(), "the next call after the three thrown away");
    }

    @Test
    void cancellingClosesTheOtherConnections() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        server.gate = new CountDownLatch(1);
        server.gateAfterCalls = 1;
        final RetrieveJournal rj = retrieveJournal(3);
        rj.retrieveJournal(position(0, true));
        assertTrue(server.awaitInFlight(3));

        rj.cancelJob();
        assertFalse(rj.prefetchInFlight());
        assertEquals(0, rj.extraConnectionsOpen());
        opened.forEach(c -> verify(c).disconnectAllServices());
        server.gate.countDown();

        // the next read waits for the abandoned calls, then works on new connections
        assertEquals(sequence(1, 1000), readToHead(rj, position(0, true)));
        assertEquals(4, opened.size(), "two more opened after the two closed");
    }

    @Test
    void aFailureOnAnotherConnectionIsReadAgainOnTheMainOneAndThatConnectionRests() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(2);
        server.failOnConnection = () -> opened.isEmpty() ? null : opened.get(0);

        // nothing reaches the streaming loop, whose reconnect would replace the healthy main connection
        assertEquals(sequence(1, 1000), readToHead(rj, position(0, true)));
        assertEquals(1, opened.size(), "not opened again while it rests");
        verify(opened.get(0)).disconnectAllServices();
        verify(main, never()).disconnectAllServices();
        verify(retrieval, times(2)).getDelayedDetailedJournalReceiver(any(), any());
    }

    @Test
    void aHostRefusingMoreSessionsCostsOneFailedSignOnNotOneAPoll() throws Exception {
        headAt(3000);
        server.entriesPerCall = 40;
        refuseOpening = true;
        final RetrieveJournal rj = retrieveJournal(3);

        assertEquals(sequence(1, 3000), readToHead(rj, position(0, true)));
        assertEquals(2, opening.get(), "each connection past the main one tried once, then rested");
        assertEquals(0, rj.extraConnectionsOpen());

        // once rested, a later catch-up tries again
        refuseOpening = false;
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(121));
        headAt(6000);
        assertEquals(sequence(3001, 6000), readToHead(rj, position(3000, true)));
        assertEquals(2, opened.size());
    }

    @Test
    void aShortBacklogIsReadOnTheMainConnectionOneCallAtATime() throws Exception {
        // 50 entries left after the first block: under the default two buffers of 40
        headAt(90);
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(4);

        assertEquals(sequence(1, 90), readToHead(rj, position(0, true)));
        assertEquals(range(41, false, 90), server.calls.get(1).range(), "the rest in one call, as with one connection");
        assertTrue(opened.isEmpty(), "no connection opened for a burst");
        assertEquals(1, server.maxInFlight.get());
    }

    @Test
    void theConnectionsInUseFollowTheBacklog() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        server.gate = new CountDownLatch(1);
        server.gateAfterCalls = 1;
        // ~24 buffers left after the first block: one connection, and one more per 10 buffers
        backlogBuffers = 10;
        final RetrieveJournal rj = retrieveJournal(4);

        rj.retrieveJournal(position(0, true));
        assertTrue(server.awaitInFlight(3));
        assertFalse(server.awaitCalls(5, 200), "a fourth connection is not worth it for this backlog");
        assertEquals(2, opened.size());
        server.gate.countDown();
        rj.cancelJob();
    }

    @Test
    void theInitialConnectionsAreOpenedAtStartAndClosedLikeTheOthers() throws Exception {
        headAt(30);
        server.entriesPerCall = 40;
        initial = 3;
        final RetrieveJournal rj = retrieveJournal(4);
        final long deadline = System.currentTimeMillis() + 5000;
        while (opened.size() < 2 && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5);
        }
        assertEquals(2, opened.size(), "two more than the main connection, ahead of a backlog");
        assertEquals(2, rj.extraConnectionsOpen());

        nanos.addAndGet(TimeUnit.SECONDS.toNanos(121));
        assertEquals(sequence(1, 30), readToHead(rj, position(0, true)));
        assertEquals(0, rj.extraConnectionsOpen(), "no backlog came: closed after two minutes");
    }

    @Test
    void noInitialConnectionWithoutPrefetch() throws Exception {
        initial = 3;
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(() -> main).withJournalInfo(journal).withPrefetch(false)
                .withReadConnections(4, () -> {
                    opening.incrementAndGet();
                    return mock(AS400.class);
                }).withInitialReadConnections(initial).build();
        new RetrieveJournal(config, retrieval, server, System::currentTimeMillis, as400 -> "0", nanos::get);
        TimeUnit.MILLISECONDS.sleep(100);
        assertEquals(0, opening.get());
    }

    @Test
    void anotherConnectionIsReplacedOnceItsPointerHandleBudgetIsSpentOrACallOnItFailed() throws Exception {
        final ReadConnections connections = new ReadConnections(2, () -> {
            final AS400 extra = mock(AS400.class);
            when(extra.isConnected(AS400.COMMAND)).thenReturn(true);
            opened.add(extra);
            return extra;
        }, new PointerHandles(1), 1, nanos::get);
        connections.acquire();
        final ReadConnections.Lane other = connections.acquire();
        final AS400 first = connections.open(other, connections.generation());
        assertSame(first, connections.open(other, connections.generation()), "kept while healthy");

        other.handles().observeJob("job1");
        other.handles().record(7L);
        final AS400 second = connections.open(other, connections.generation());
        assertNotSame(first, second, "a new object lands on a new host job, which frees the handles");
        verify(first).disconnectAllServices();

        connections.release(other, true);
        assertSame(other, connections.acquire());
        final AS400 third = connections.open(other, connections.generation());
        assertNotSame(second, third, "not used again once a call on it failed");
        verify(second).disconnectAllServices();
    }

    @Test
    void aConnectionOpenedWhileTheyAreClosedIsNotKept() throws Exception {
        final CountDownLatch openingStarted = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final AS400 late = mock(AS400.class);
        final ReadConnections connections = new ReadConnections(2, () -> {
            openingStarted.countDown();
            try {
                closed.await();
            }
            catch (InterruptedException e) {
                throw new IOException(e);
            }
            return late;
        }, new PointerHandles(1), 1, nanos::get);
        connections.acquire();
        final ReadConnections.Lane other = connections.acquire();
        final Thread closer = new Thread(() -> {
            try {
                openingStarted.await();
                connections.invalidate();
                connections.closeExtras();
                closed.countDown();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        closer.start();

        final long queuedIn = connections.generation();
        assertThrows(ReadConnections.ClosedWhileOpening.class, () -> connections.open(other, queuedIn));
        verify(late).disconnectAllServices();
        assertEquals(0, connections.openExtras());
    }

    @Test
    void nothingIsHandedOutBetweenACancelAndTheNextPoll() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        final RetrieveJournal rj = retrieveJournal(3);
        // the task stops while the reading thread hands out the sub-ranges of the block it just read
        onMainLookup = () -> {
            onMainLookup = () -> {
            };
            rj.cancelJob();
        };
        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertFalse(server.awaitCalls(2, 200), "nothing queued after the cancel");
        assertTrue(opened.isEmpty(), "no connection opened after the cancel, that nothing would close");
        assertFalse(rj.prefetchInFlight());

        // the next poll reads on from the block
        assertEquals(sequence(41, 1000), readToHead(rj, new JournalProcessedPosition(readBlock(rj))));
        noRangeRecalculated();
    }

    @Test
    void aConnectionQueuedBeforeACancelIsNotOpenedAfterIt() throws Exception {
        final ReadConnections connections = new ReadConnections(2, () -> mock(AS400.class), new PointerHandles(1), 1, nanos::get);
        connections.acquire();
        final ReadConnections.Lane other = connections.acquire();
        final long queuedIn = connections.generation();
        connections.invalidate();
        assertThrows(ReadConnections.ClosedWhileOpening.class, () -> connections.open(other, queuedIn));
        assertEquals(0, connections.openExtras());
    }

    @Test
    void aRestingConnectionIsNotHandedOutForTwoMinutes() {
        final ReadConnections connections = new ReadConnections(2, () -> mock(AS400.class), new PointerHandles(1), 1, nanos::get);
        final ReadConnections.Lane main = connections.acquire();
        final ReadConnections.Lane other = connections.acquire();
        connections.release(other, true);
        connections.rest(other);
        assertEquals(null, connections.acquire());
        connections.rest(main);
        connections.release(main, true);
        assertSame(main, connections.acquire(), "the main connection never rests");
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(121));
        assertSame(other, connections.acquire());
    }

    @Test
    void nothingStartsInTheBackgroundWhileTheMainConnectionsBudgetIsSpent() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        // no job named: observing one would start the budget again
        server.jobNames = false;
        final RetrieveJournal rj = retrieveJournal(3, 1);
        rj.pointerHandles().record(42L);

        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertFalse(server.awaitCalls(2, 200), "nothing may be using the main connection when it is replaced");
        assertTrue(opened.isEmpty());
    }

    @Test
    void theRestOfASubRangeReadOnThisThreadWaitsForTheCallOnTheMainConnection() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        server.delayMs = 100;
        // the second sub-range fills its buffer
        server.limitWhere = from -> from == 71;
        server.limitedEntriesPerCall = 10;
        server.jobNames = false;
        final RetrieveJournal rj = retrieveJournal(2, 1);

        // the first block, then 41..71 on the main connection and 71..101 on the other
        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        JournalProcessedPosition position = new JournalProcessedPosition(readBlock(rj));
        // 41..71 taken, 101..131 handed to the main connection
        rj.retrieveJournal(position);
        position = new JournalProcessedPosition(readBlock(rj));
        // the main connection is to be replaced: the rest of 71..101 is not handed out but read on this thread
        rj.pointerHandles().record(42L);
        rj.retrieveJournal(position);
        position = new JournalProcessedPosition(readBlock(rj));
        assertEquals(81, position.getOffset().longValue());
        assertFalse(position.processed());

        // the fake server fails a call made on a connection that carries one already
        rj.retrieveJournal(position);
        final Call rest = server.calls.get(4);
        assertEquals(range(81, false, 101), rest.range(), "the rest, read on this thread");
        assertSame(main, rest.as400());
        final List<Long> read = new ArrayList<>();
        while (rj.nextEntry()) {
            read.add(rj.getEntryHeader().getSequenceNumber().longValue());
        }
        read.addAll(readToHead(rj, new JournalProcessedPosition(rj.getPosition())));
        assertEquals(sequence(81, 1000), read, "81 is where the full block stopped, still to read");
    }

    @Test
    void aBlocksPointerHandlesAreCountedWhenItIsTakenBeforeItsConnectionIsHandedOutAgain() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        server.pointerHandles = true;
        server.jobNames = false;
        final RetrieveJournal rj = retrieveJournal(1, 1000);

        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertEquals(40, rj.pointerHandles().outstanding(), "every entry the server returned, none read yet");
        readBlock(rj);
        assertEquals(40, rj.pointerHandles().outstanding(), "not counted again as they are read");

        rj.retrieveJournal(new JournalProcessedPosition(rj.getPosition()));
        assertEquals(80, rj.pointerHandles().outstanding(), "the block that skips the entry it starts on: 40 handed out all the same");
    }

    @Test
    void anotherConnectionIsReplacedOnTheCallAfterTheBlockThatSpentItsBudget() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        // only 71..101, read on the other connection, comes with handles: 31 of them, over the budget of 30
        server.pointerHandlesWhere = from -> from == 71;
        final RetrieveJournal rj = retrieveJournal(2, 30);
        // the first block, then 41..71 on the main connection and 71..101 on the other
        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertTrue(server.awaitCalls(3));
        // 41..71 taken: 101..131 to the main connection
        rj.retrieveJournal(new JournalProcessedPosition(readBlock(rj)));
        assertTrue(server.awaitCalls(4));

        // 71..101 taken: its handles are counted before its connection is handed 131..161, which then needs a new one
        rj.retrieveJournal(new JournalProcessedPosition(readBlock(rj)));
        assertTrue(server.awaitCalls(5));
        assertEquals(range(131, true, 161), server.calls.get(4).range());
        assertEquals(2, opened.size(), "replaced before the call after the block that spent its budget, not one later");
        assertSame(opened.get(1), server.calls.get(4).as400());
        verify(opened.get(0)).disconnectAllServices();
        assertEquals(0, rj.pointerHandles().outstanding(), "the main connection's own budget untouched");
    }

    @Test
    void aCancelWhileWaitingForACallOnAnotherConnectionReachesTheCaller() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        server.hold = new CountDownLatch(1);
        server.holdOn = () -> opened.isEmpty() ? null : opened.get(0);
        // closed by the cancel: the call fails
        server.failOnConnection = server.holdOn;
        final RetrieveJournal rj = retrieveJournal(2);
        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertTrue(server.awaitCalls(3));
        // 41..71, from the main connection
        rj.retrieveJournal(new JournalProcessedPosition(readBlock(rj)));
        final JournalProcessedPosition position = new JournalProcessedPosition(readBlock(rj));

        // waits for 71..101, held on the other connection
        final CompletableFuture<RetrievalState> poll = CompletableFuture.supplyAsync(() -> {
            try {
                return rj.retrieveJournal(position);
            }
            catch (Exception e) {
                throw new CompletionException(e);
            }
        });
        TimeUnit.MILLISECONDS.sleep(200);
        final AtomicInteger lookups = new AtomicInteger();
        onMainLookup = lookups::incrementAndGet;
        rj.cancelJob();
        server.hold.countDown();

        final ExecutionException failed = assertThrows(ExecutionException.class, () -> poll.get(5, TimeUnit.SECONDS));
        assertEquals("connection reset", failed.getCause().getMessage(), "the cancellation, not a recalculation");
        assertEquals(0, lookups.get(), "the main connection the stop closed is not reconnected");
        noRangeRecalculated();
    }

    @Test
    void aStaleRangeOnAnotherConnectionKeepsThatConnection() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        server.staleOn = () -> opened.isEmpty() ? null : opened.get(0);
        final RetrieveJournal rj = retrieveJournal(2);
        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        assertTrue(server.awaitCalls(3));
        rj.retrieveJournal(new JournalProcessedPosition(readBlock(rj)));
        final JournalProcessedPosition at = new JournalProcessedPosition(readBlock(rj));
        server.staleOn = () -> null;

        // 71..101 found stale: the range is worked out again from the position, and read from there
        assertEquals(sequence(72, 1000), readToHead(rj, at));
        verify(retrieval, times(2)).getDelayedDetailedJournalReceiver(any(), any());
        assertEquals(1, opened.size(), "a range error says nothing about the connection: no new sign-on");
        verify(opened.get(0), never()).disconnectAllServices();
    }

    @Test
    void aConnectionClosedDuringItsCallIsClosedAgainWhenTheCallEnds() throws Exception {
        final AS400 extra = mock(AS400.class);
        when(extra.isConnected(AS400.COMMAND)).thenReturn(true);
        final ReadConnections connections = new ReadConnections(2, () -> extra, new PointerHandles(1), 1, nanos::get);
        connections.acquire();
        final ReadConnections.Lane other = connections.acquire();
        final long queuedIn = connections.generation();
        final AS400 as400 = connections.open(other, queuedIn);

        connections.afterCall(other, as400, queuedIn);
        verify(extra, never()).disconnectAllServices();

        // the cancel closes it while the call has it: jt400 would sign it on again when the call uses it
        connections.invalidate();
        connections.closeExtras();
        connections.afterCall(other, as400, queuedIn);
        verify(extra, times(2)).disconnectAllServices();
    }

    @Test
    void anInterruptWhileWaitingForTheMainConnectionIsAnInterrupt() throws Exception {
        headAt(1000);
        server.entriesPerCall = 40;
        server.limitWhere = from -> from == 71;
        server.limitedEntriesPerCall = 10;
        server.jobNames = false;
        server.hold = new CountDownLatch(1);
        // 101..131, the call on the main connection the rest of 71..101 waits for
        server.holdWhere = from -> from == 101;
        final RetrieveJournal rj = retrieveJournal(2, 1);
        assertEquals(RetrievalState.MoreDataAvailable, rj.retrieveJournal(position(0, true)));
        rj.retrieveJournal(new JournalProcessedPosition(readBlock(rj)));
        rj.pointerHandles().record(42L);
        rj.retrieveJournal(new JournalProcessedPosition(readBlock(rj)));
        final JournalProcessedPosition position = new JournalProcessedPosition(readBlock(rj));

        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final Thread reader = new Thread(() -> {
            try {
                rj.retrieveJournal(position);
            }
            catch (Throwable t) {
                thrown.set(t);
            }
        });
        reader.start();
        TimeUnit.MILLISECONDS.sleep(200);
        reader.interrupt();
        reader.join(5000);
        server.hold.countDown();
        // the streaming loop's InterruptedException branch, not its reconnect on a lost connection
        assertTrue(thrown.get() instanceof InterruptedException, "thrown: " + thrown.get());
        rj.cancelJob();
    }

    @Test
    void aConnectionUnusedForAMinuteIsPingedBeforeACall() throws Exception {
        final AS400 first = mock(AS400.class);
        final AS400 second = mock(AS400.class);
        when(first.isConnected(AS400.COMMAND)).thenReturn(true);
        final List<AS400> next = new ArrayList<>(List.of(first, second));
        final ReadConnections connections = new ReadConnections(2, () -> next.remove(0), new PointerHandles(1), 1, nanos::get);
        connections.acquire();
        final ReadConnections.Lane other = connections.acquire();
        assertSame(first, connections.open(other, connections.generation()));
        connections.release(other, false);

        nanos.addAndGet(TimeUnit.SECONDS.toNanos(30));
        assertSame(other, connections.acquire());
        assertSame(first, connections.open(other, connections.generation()));
        verify(first, never()).isConnectionAlive(AS400.COMMAND);
        connections.release(other, false);

        // e.g. NAT dropped it silently: replaced before the call, which would otherwise fail and cost a recalculation
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(61));
        assertSame(other, connections.acquire());
        assertSame(second, connections.open(other, connections.generation()));
        verify(first).isConnectionAlive(AS400.COMMAND);
        verify(first).disconnectAllServices();
    }

    @Test
    void aConnectionThatAnswersThePingIsKept() throws Exception {
        final AS400 first = mock(AS400.class);
        when(first.isConnected(AS400.COMMAND)).thenReturn(true);
        when(first.isConnectionAlive(AS400.COMMAND)).thenReturn(true);
        final ReadConnections connections = new ReadConnections(2, () -> first, new PointerHandles(1), 1, nanos::get);
        connections.acquire();
        final ReadConnections.Lane other = connections.acquire();
        connections.open(other, connections.generation());
        connections.release(other, false);
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(61));
        assertSame(other, connections.acquire());
        assertSame(first, connections.open(other, connections.generation()));
        verify(first, never()).disconnectAllServices();
    }

    @Test
    void theInitialConnectionsCloseWhenUnusedEvenWithoutAPoll() throws Exception {
        final AS400 extra = mock(AS400.class);
        when(extra.isConnected(AS400.COMMAND)).thenReturn(true);
        final ReadConnections connections = new ReadConnections(2, () -> extra, new PointerHandles(1), 1, nanos::get);
        connections.idleCheckMs = 10;
        connections.warmUp(2);
        final long deadline = System.currentTimeMillis() + 5000;
        while (connections.openExtras() == 0 && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5);
        }
        assertEquals(1, connections.openExtras());

        // e.g. a snapshot of several hours: no poll comes to close it
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(121));
        while (connections.openExtras() > 0 && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5);
        }
        assertEquals(0, connections.openExtras());
        verify(extra).disconnectAllServices();
    }

    @Test
    void theConnectionsWantedFollowTheBacklogWithoutOverflowing() {
        final BigInteger span = BigInteger.valueOf(30);
        assertEquals(1, RetrieveJournal.lanesFor(BigInteger.valueOf(110), span, 0, 4, 4), "three buffers: one connection");
        assertEquals(4, RetrieveJournal.lanesFor(BigInteger.valueOf(600), span, 0, 8, 4), "fifteen buffers: one, plus one per four");
        assertEquals(2, RetrieveJournal.lanesFor(BigInteger.valueOf(600), span, 0, 2, 4), "never more than the connections");
        assertEquals(1, RetrieveJournal.lanesFor(BigInteger.valueOf(-5), span, 0, 4, 4));
        assertEquals(4, RetrieveJournal.lanesFor(BigInteger.TWO.pow(80), BigInteger.ONE, 0, 4, 4), "a huge backlog, a span of one");
        assertEquals(4, RetrieveJournal.lanesFor(BigInteger.TWO.pow(64), BigInteger.ONE, Integer.MAX_VALUE, 4, 1));
    }

    @Test
    void theReadConnectionsAreBoundedByTheConfiguredNumber() {
        final PointerHandles handles = new PointerHandles(1);
        assertEquals(1, new ReadConnections(4, null, handles, 1, System::nanoTime).size(), "no opener, no other connection");
        assertEquals(1, new ReadConnections(0, () -> main, handles, 1, System::nanoTime).size());
        final ReadConnections connections = new ReadConnections(2, () -> main, handles, 1, System::nanoTime);
        assertSame(connections.main(), connections.acquire(), "the main connection first");
        final ReadConnections.Lane other = connections.acquire();
        assertNotSame(connections.main(), other);
        assertEquals(null, connections.acquire(), "every connection carries a call");
        connections.release(other, false);
        assertSame(other, connections.acquire());
    }

    @Test
    void theSubRangeSpanIsThreeQuartersOfWhatAFullBlockCovered() {
        assertEquals(BigInteger.valueOf(30), RetrieveJournal.measuredSpan(position(0, true), position(40, false), BUFFER, BUFFER));
        assertEquals(BigInteger.ONE, RetrieveJournal.measuredSpan(position(10, true), position(11, false), BUFFER, BUFFER));
        assertEquals(BigInteger.valueOf(240), RetrieveJournal.measuredSpan(position(0, true), position(40, false), 128 * 1024, 1024 * 1024),
                "a catch-up's first block, read with a small buffer: the sub-ranges are cut for the buffer their calls ask for");
        assertEquals(null, RetrieveJournal.measuredSpan(new JournalProcessedPosition(), position(11, false), BUFFER, BUFFER),
                "no offset to measure from");
        assertEquals(null, RetrieveJournal.measuredSpan(position(10, true),
                new JournalProcessedPosition(BigInteger.valueOf(20), RCV2, Instant.EPOCH, false), BUFFER, BUFFER));
    }

    @Test
    void aSubRangeNeverEndsPastThePlannedEnd() {
        final RetrieveJournal.MoreData planned = new RetrieveJournal.MoreData(position(41, false), new JournalPosition(BigInteger.valueOf(100), RCV1));
        final PositionRange first = RetrieveJournal.nextSubRange(planned, BigInteger.valueOf(30));
        assertEquals(range(41, false, 71), first);
        final RetrieveJournal.MoreData rest = RetrieveJournal.after(first, planned);
        assertEquals(range(71, true, 100), RetrieveJournal.nextSubRange(rest, BigInteger.valueOf(30)), "the last is cut short at the end");
        assertEquals(null, RetrieveJournal.after(range(71, true, 100), rest));
        assertEquals(range(41, false, 100), RetrieveJournal.nextSubRange(planned, null), "unbounded: all of it");
    }

    private static JournalProcessedPosition readBlock(RetrieveJournal rj) {
        while (rj.nextEntry()) {
            // dispatched
        }
        return rj.getPosition();
    }

    record Call(AS400 as400, PositionRange range) {
    }

    /** A journal whose entries are numbered from 1, all of them captured unless {@link #skipWhere} says otherwise. */
    final class FakeServer implements RetrieveJournal.BlockFetcher {
        final List<Call> calls = new CopyOnWriteArrayList<>();
        final Set<AS400> connectionsUsed = ConcurrentHashMap.newKeySet();
        final AtomicInteger maxInFlight = new AtomicInteger();
        private final AtomicInteger inFlight = new AtomicInteger();
        private final Map<AS400, Boolean> busy = new ConcurrentHashMap<>();
        volatile int entriesPerCall;
        volatile LongPredicate limitWhere = from -> false;
        volatile int limitedEntriesPerCall;
        volatile LongPredicate skipWhere = seq -> false;
        volatile long delayMs;
        volatile boolean jobNames = true;
        /** calls on this connection, or for ranges starting there, wait for {@link #hold} */
        volatile Supplier<AS400> holdOn = () -> null;
        volatile LongPredicate holdWhere = from -> false;
        volatile CountDownLatch hold;
        /** calls on this connection find their range stale */
        volatile Supplier<AS400> staleOn = () -> null;
        /** each entry comes with a pointer handle, as one of a table with a LOB column */
        volatile boolean pointerHandles;
        /** or only those of the calls for ranges starting there */
        volatile LongPredicate pointerHandlesWhere = from -> false;
        /** calls after the first {@code gateAfterCalls} wait for it */
        volatile CountDownLatch gate;
        volatile int gateAfterCalls;
        volatile java.util.function.Supplier<AS400> failOnConnection = () -> null;

        boolean awaitCalls(int n) throws InterruptedException {
            return awaitCalls(n, 5000);
        }

        boolean awaitCalls(int n, long timeoutMs) throws InterruptedException {
            final long deadline = System.currentTimeMillis() + timeoutMs;
            while (calls.size() < n) {
                if (System.currentTimeMillis() > deadline) {
                    return false;
                }
                TimeUnit.MILLISECONDS.sleep(5);
            }
            return true;
        }

        boolean awaitInFlight(int n) throws InterruptedException {
            final long deadline = System.currentTimeMillis() + 5000;
            while (inFlight.get() < n) {
                if (System.currentTimeMillis() > deadline) {
                    return false;
                }
                TimeUnit.MILLISECONDS.sleep(5);
            }
            return true;
        }

        @Override
        public Block fetch(AS400 as400, JournalProcessedPosition from, PositionRange range, int bufferLength) throws Exception {
            if (busy.putIfAbsent(as400, Boolean.TRUE) != null) {
                throw new AssertionError("two calls at once on one connection");
            }
            final int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            final int callNumber;
            synchronized (calls) {
                calls.add(new Call(as400, range));
                callNumber = calls.size();
            }
            connectionsUsed.add(as400);
            try {
                final CountDownLatch g = gate;
                if (g != null && callNumber > gateAfterCalls) {
                    g.await();
                }
                if (delayMs > 0) {
                    TimeUnit.MILLISECONDS.sleep(delayMs);
                }
                if (as400 == holdOn.get() || holdWhere.test(range.start().getOffset().longValue())) {
                    hold.await();
                }
                if (as400 == failOnConnection.get()) {
                    throw new IOException("connection reset");
                }
                if (as400 == staleOn.get()) {
                    throw new InvalidJournalRangeException("CPF7054 stale range");
                }
                return answer(as400, range);
            }
            finally {
                inFlight.decrementAndGet();
                busy.remove(as400);
            }
        }

        private Block answer(AS400 as400, PositionRange range) {
            final long start = range.start().getOffset().longValue();
            final long end = range.end().getOffset().longValue();
            final int limit = limitWhere.test(start) ? limitedEntriesPerCall : entriesPerCall;
            final List<Long> found = new ArrayList<>();
            Long continuation = null;
            for (long seq = Math.max(1, start); seq <= end; seq++) {
                if (skipWhere.test(seq)) {
                    continue;
                }
                if (found.size() == limit) {
                    continuation = seq;
                    break;
                }
                found.add(seq);
            }
            final JournalProcessedPosition endPosition = new JournalProcessedPosition(range.end(), Instant.EPOCH, true);
            final String job = jobNames ? "job-" + System.identityHashCode(as400) : null;
            if (found.isEmpty()) {
                return new Block(new byte[0], new FirstHeader(0, 0, 0, OffsetStatus.NO_DATA, endPosition), endPosition, range, job);
            }
            final int count = found.size();
            final byte[] data = new byte[FIRST_ENTRY + count * ENTRY_LENGTH];
            for (int i = 0; i < count; i++) {
                final int at = FIRST_ENTRY + i * ENTRY_LENGTH;
                final ByteBuffer entry = ByteBuffer.wrap(data, at, ENTRY_LENGTH).slice();
                entry.putInt(0, i + 1 < count ? ENTRY_LENGTH : 0);
                entry.putLong(24, found.get(i));
                if (pointerHandles || pointerHandlesWhere.test(start)) {
                    entry.putInt(RetrieveJournal.POINTER_HANDLE, 1000 + i);
                }
                // journal code, entry type, names: EBCDIC 'A'
                Arrays.fill(data, at + 82, at + 218, (byte) 0xC1);
            }
            final FirstHeader header = continuation == null
                    ? new FirstHeader(data.length, FIRST_ENTRY, count, OffsetStatus.DATA, endPosition)
                    : new FirstHeader(data.length, FIRST_ENTRY, count, OffsetStatus.MORE_DATA_NEW_OFFSET,
                            new JournalProcessedPosition(BigInteger.valueOf(continuation), range.end().receiver(), Instant.EPOCH, false));
            return new Block(data, header, endPosition, range, job);
        }
    }
}
