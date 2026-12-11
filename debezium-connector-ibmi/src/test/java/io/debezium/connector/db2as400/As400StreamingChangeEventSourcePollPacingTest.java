/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import io.debezium.ibmi.db2.journal.retrieve.JournalProcessedPosition;
import io.debezium.ibmi.db2.journal.retrieve.JournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalState;
import io.debezium.pipeline.ErrorHandler;
import io.debezium.pipeline.EventDispatcher;
import io.debezium.pipeline.source.spi.ChangeEventSource.ChangeEventSourceContext;
import io.debezium.relational.TableId;
import io.debezium.service.spi.ServiceRegistry;
import io.debezium.util.Clock;

/**
 * The streaming loop waits {@code poll.interval.ms} once a read has caught up with the journal head, and only
 * then (Popsink/data-plane#6818). Before, it only waited when the head had not moved at all, so with a live
 * head on a journal shared with busy tables it called the IBM i back to back at round-trip speed.
 */
class As400StreamingChangeEventSourcePollPacingTest {

    private static final Duration POLL_INTERVAL = Duration.ofMillis(40);
    private static final int POLLS = 10;

    private final As400ConnectorConfig config = mock(As400ConnectorConfig.class);
    private final As400RpcConnection dataConnection = mock(As400RpcConnection.class);
    private final As400JdbcConnection jdbcConnection = mock(As400JdbcConnection.class);
    private final As400OffsetContext offsetContext = mock(As400OffsetContext.class);

    /** Runs the streaming loop for a bounded number of iterations, never pausing for a snapshot. */
    private static final class BoundedContext implements ChangeEventSourceContext {
        private final AtomicInteger iterations = new AtomicInteger();
        private final int maxIterations;

        BoundedContext(int maxIterations) {
            this.maxIterations = maxIterations;
        }

        @Override
        public boolean isRunning() {
            return iterations.getAndIncrement() < maxIterations;
        }

        @Override
        public boolean isPaused() {
            return false;
        }

        @Override
        public void streamingPaused() {
        }

        @Override
        public void waitSnapshotCompletion() {
        }

        @Override
        public void resumeStreaming() {
        }

        @Override
        public void waitStreamingPaused() {
        }
    }

    private As400StreamingChangeEventSource source() {
        when(config.getPollInterval()).thenReturn(POLL_INTERVAL);
        when(config.getMaxRetrievalTimeout()).thenReturn(60_000);
        when(config.getConnectionRetryTimeout()).thenReturn(As400ConnectorConfig.DEFAULT_CONNECTION_RETRY_TIMEOUT);
        when(config.getSnapshotMode()).thenReturn(As400ConnectorConfig.SnapshotMode.WHEN_NEEDED);
        when(jdbcConnection.getRealDatabaseName()).thenReturn("DB");
        when(offsetContext.getPosition()).thenReturn(new JournalProcessedPosition(
                BigInteger.valueOf(82), new JournalReceiver("RECV008", "RCV_LIB"), Instant.ofEpochSecond(123_456L), true));

        @SuppressWarnings("unchecked")
        final EventDispatcher<As400Partition, TableId> dispatcher = mock(EventDispatcher.class);
        // no service registered: the offset activity monitor lookup falls back to its no-op
        when(config.getServiceRegistry()).thenReturn(mock(ServiceRegistry.class));
        return new As400StreamingChangeEventSource(config, dataConnection, jdbcConnection, dispatcher,
                mock(ErrorHandler.class), Clock.SYSTEM, mock(As400DatabaseSchema.class), new SnapshotActivity());
    }

    private Duration run(int polls) throws InterruptedException {
        final long startedAt = System.nanoTime();
        source().execute(new BoundedContext(polls), new As400Partition("server"), offsetContext);
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }

    /** The case that spun: the head moved since the last read, but nothing after it was ours. */
    @Test
    void aReadThatReachedTheHeadWaitsThePollInterval() throws Exception {
        when(dataConnection.getJournalEntries(any(), any(), any(), any())).thenReturn(RetrievalState.Success);
        when(dataConnection.reachedJournalHead()).thenReturn(true);

        assertThat(run(POLLS)).isGreaterThan(POLL_INTERVAL.multipliedBy(POLLS - 1));
    }

    @Test
    void aHeadThatDidNotMoveWaitsThePollInterval() throws Exception {
        when(dataConnection.getJournalEntries(any(), any(), any(), any())).thenReturn(RetrievalState.NotCalled);

        assertThat(run(POLLS)).isGreaterThan(POLL_INTERVAL.multipliedBy(POLLS - 1));
    }

    /** A range cut at {@code max.entries} or at the end of a receiver: waiting there would slow a catch-up. */
    @Test
    void aRangeThatEndedShortOfTheHeadIsFollowedAtOnce() throws Exception {
        when(dataConnection.getJournalEntries(any(), any(), any(), any())).thenReturn(RetrievalState.Success);
        when(dataConnection.reachedJournalHead()).thenReturn(false);

        assertThat(run(POLLS)).isLessThan(POLL_INTERVAL.multipliedBy(POLLS / 2));
    }

    @Test
    void aFullBufferIsFollowedAtOnce() throws Exception {
        when(dataConnection.getJournalEntries(any(), any(), any(), any())).thenReturn(RetrievalState.MoreDataAvailable);
        // never consulted for a full buffer; set to make sure it would not cause a wait
        when(dataConnection.reachedJournalHead()).thenReturn(true);

        assertThat(run(POLLS)).isLessThan(POLL_INTERVAL.multipliedBy(POLLS / 2));
    }

    /**
     * A {@link io.debezium.util.Metronome} kept across polls schedules each pause one interval after the
     * previous one, not after now: after a catch-up that never paused, its pauses at the head would all return
     * at once until it caught up with the wall clock, and the loop would spin exactly where it should wait.
     */
    @Test
    void theHeadIsStillWaitedForAfterALongCatchUp() throws Exception {
        final int catchUpReads = 6;
        final AtomicLong atHeadSince = new AtomicLong();
        final AtomicInteger reads = new AtomicInteger();
        when(dataConnection.getJournalEntries(any(), any(), any(), any())).thenAnswer(invocation -> {
            if (reads.incrementAndGet() <= catchUpReads) {
                // reads that take real time, several poll intervals' worth in all
                Thread.sleep(POLL_INTERVAL.multipliedBy(3).toMillis());
                return RetrievalState.MoreDataAvailable;
            }
            atHeadSince.compareAndSet(0, System.nanoTime());
            return RetrievalState.Success;
        });
        when(dataConnection.reachedJournalHead()).thenReturn(true);

        run(catchUpReads + POLLS);

        assertThat(Duration.ofNanos(System.nanoTime() - atHeadSince.get()))
                .isGreaterThan(POLL_INTERVAL.multipliedBy(POLLS - 1));
    }
}
