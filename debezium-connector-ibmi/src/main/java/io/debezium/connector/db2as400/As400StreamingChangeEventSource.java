/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import java.io.IOException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400SecurityException;

import io.debezium.DebeziumException;
import io.debezium.connector.db2as400.As400ConnectorConfig.UnavailablePositionRecovery;
import io.debezium.connector.db2as400.As400RpcConnection.BlockingReceiverConsumer;
import io.debezium.data.Envelope.Operation;
import io.debezium.ibmi.db2.journal.data.types.Diagnostics;
import io.debezium.ibmi.db2.journal.retrieve.FileChangeDecoder;
import io.debezium.ibmi.db2.journal.retrieve.JournalEntryType;
import io.debezium.ibmi.db2.journal.retrieve.JournalProcessedPosition;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalState;
import io.debezium.ibmi.db2.journal.retrieve.exception.FatalException;
import io.debezium.ibmi.db2.journal.retrieve.exception.InvalidJournalRangeException;
import io.debezium.ibmi.db2.journal.retrieve.exception.LostJournalException;
import io.debezium.ibmi.db2.journal.retrieve.exception.ObjectLockedException;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.EntryHeader;
import io.debezium.pipeline.ErrorHandler;
import io.debezium.pipeline.EventDispatcher;
import io.debezium.pipeline.monitor.OffsetActivityMonitor;
import io.debezium.pipeline.monitor.OffsetActivityMonitorService;
import io.debezium.pipeline.source.spi.StreamingChangeEventSource;
import io.debezium.pipeline.txmetadata.TransactionContext;
import io.debezium.relational.TableId;
import io.debezium.util.Clock;
import io.debezium.util.Metronome;

/**
 * <p>
 * A {@link StreamingChangeEventSource} A main loop polls using a RPC call for
 * new journal entries and turns them into change events.
 * </p>
 */
public class As400StreamingChangeEventSource implements StreamingChangeEventSource<As400Partition, As400OffsetContext> {

    private static final int TRANSACTION_MAP_WARN_SIZE = 50_000;
    /** How often the paused streaming thread re-checks and re-acknowledges the blocking-snapshot pause. */
    private static final long PAUSE_POLL_INTERVAL_MS = 250;
    /** How often a still-paused streaming thread reports that it is waiting, so a pause is never silent. */
    private static final long PAUSE_REPORT_INTERVAL_MS = 60_000;

    private static final Logger log = LoggerFactory.getLogger(As400StreamingChangeEventSource.class);

    private final HashMap<String, Object[]> beforeMap = new HashMap<>();
    private final FileChangeDecoder fileChanges = new FileChangeDecoder();
    private static Set<Character> alwaysProcess = Stream.of('J', 'C').collect(Collectors.toCollection(HashSet::new));

    /**
     * Connection used for reading CDC tables.
     */
    private final As400RpcConnection dataConnection;
    private final As400JdbcConnection jdbcConnection;

    /**
     * A separate connection for retrieving timestamps; without it, adaptive
     * buffering will not work.
     */
    private final EventDispatcher<As400Partition, TableId> dispatcher;
    private final ErrorHandler errorHandler;
    private final Clock clock;
    private final As400DatabaseSchema schema;
    private final Duration pollInterval;
    private final As400ConnectorConfig connectorConfig;
    private final Map<String, TransactionContext> txMap = new HashMap<>();
    private final Map<String, List<As400ChangeRecord>> bufferRecordMap = new HashMap<>();
    private final String database;
    private final SnapshotActivity snapshotActivity;
    private As400OffsetContext offsetContext;
    private final OffsetActivityMonitorService offsetActivityMonitorService;
    private OffsetActivityMonitor<As400Partition, As400OffsetContext> offsetActivityMonitor;

    public As400StreamingChangeEventSource(As400ConnectorConfig connectorConfig, As400RpcConnection dataConnection,
                                           As400JdbcConnection jdbcConnection, EventDispatcher<As400Partition, TableId> dispatcher,
                                           ErrorHandler errorHandler, Clock clock, As400DatabaseSchema schema,
                                           SnapshotActivity snapshotActivity) {
        this.snapshotActivity = snapshotActivity;
        this.connectorConfig = connectorConfig;
        this.dataConnection = dataConnection;
        this.jdbcConnection = jdbcConnection;
        this.dispatcher = dispatcher;
        this.errorHandler = errorHandler;
        this.clock = clock;
        this.schema = schema;
        this.pollInterval = connectorConfig.getPollInterval();
        this.database = jdbcConnection.getRealDatabaseName();
        this.offsetActivityMonitorService = OffsetActivityMonitorService.lookup(connectorConfig.getServiceRegistry());
    }

    @Override
    public void init(As400OffsetContext offsetContext) {
        if (offsetContext == null) {
            this.offsetContext = new As400OffsetContext(connectorConfig);
        }
        else {
            this.offsetContext = offsetContext;
        }
    }

    // keyed per member: members of one file interleave in the journal, and a before-image must only pair
    // with the after-image of the same member
    private void cacheBefore(TableId tableId, String member, Object[] dataBefore) {
        final String key = String.format("%s-%s-%s", tableId.schema(), tableId.table(), member);
        beforeMap.put(key, dataBefore);
    }

    private Object[] getBefore(TableId tableId, String member) {
        final String key = String.format("%s-%s-%s", tableId.schema(), tableId.table(), member);
        final Object[] dataBefore = beforeMap.remove(key);
        if (dataBefore == null) {
            log.debug("before image not found for {}", key);
        }
        else {
            log.debug("found before image for {}", key);
        }
        return dataBefore;
    }

    @Override
    public void execute(ChangeEventSourceContext context, As400Partition partition, As400OffsetContext offsetContext)
            throws InterruptedException {
        final RetryWindow retryWindow = new RetryWindow(connectorConfig, clock);
        final WatchDog watchDog = new WatchDog(Thread.currentThread(), connectorConfig.getMaxRetrievalTimeout(),
                connectorConfig.getBlockingSnapshotPauseTimeout(), context::isPaused,
                snapshotActivity::isSnapshotRunning, errorHandler::setProducerThrowable);
        watchDog.start();
        try {
            while (context.isRunning()) {
                // Cooperate with the coordinator when an ad-hoc blocking snapshot is requested:
                // acknowledge the pause so the blocking snapshot can start, then wait for it to complete
                // before resuming journal streaming. Without this the coordinator's blocking-snapshot
                // thread waits forever on waitStreamingPaused() and the snapshot never runs.
                // getJournalEntries() also checks isPaused() and returns promptly once a pause is
                // requested (issue #27), so this handshake is reached within one journal entry rather
                // than after a whole shared-journal block; if it is not reached at all the WatchDog fails
                // the task with a retriable error so it restarts.
                if (context.isPaused()) {
                    awaitBlockingSnapshots(context, watchDog);
                }
                offsetActivityMonitorService.pulse(partition, offsetContext);

                try {
                    try {
                        final RetrievalState state = dataConnection.getJournalEntries(context, offsetContext,
                                processJournalEntries(partition, offsetContext), watchDog);
                        // not when a blocking snapshot is waiting for its handshake, which the next pass makes
                        if (!context.isPaused() && shouldPauseAfter(state)) {
                            pauseBetweenPolls();
                        }
                        // The read position advances for every entry retrieved from the journal.
                        // Debezium throttles this to heartbeat.interval.ms internally and
                        // no-ops when heartbeats are disabled, so the per-iteration call is cheap.
                        dispatcher.dispatchHeartbeatEventAlsoToIncrementalSnapshot(partition, offsetContext);
                        retryWindow.succeeded(offsetContext.getPosition());
                    }
                    catch (final LostJournalException | InvalidJournalRangeException e) {
                        // the journal or the receivers we were reading may be gone, e.g. deleted while we were
                        // streaming: data is already lost, so apply the configured recovery strategy rather
                        // than silently skipping on - but only once the receiver list says the position really
                        // has gone, since the same failures are also how a badly resolved range reports
                        // itself, and recovering from one of those costs the whole retained journal (issue #79)
                        recoverIfThePositionIsReallyGone(offsetContext, e);
                        retryAfter(retryWindow, watchDog, RetryWindow.Kind.POSITION_UNREADABLE, offsetContext, e);
                    }
                    catch (final ObjectLockedException e) {
                        // nightly batch jobs hold such locks for hours, and they clear on their own (issue #107)
                        retryAfter(retryWindow, watchDog, RetryWindow.Kind.MEMBER_LOCKED, offsetContext, e);
                    }
                    catch (final FatalException e) {
                        throw new DebeziumException("Unable to process offset " + offsetContext.getPosition(), e);
                    }
                    catch (final InterruptedException e) {
                        // the WatchDog interrupts a call that has gone without progress for too long
                        if (context.isRunning()) {
                            closeAndReconnect();
                            retryAfter(retryWindow, watchDog, RetryWindow.Kind.CONNECTION_LOST, offsetContext, e);
                        }
                    }
                    catch (IOException | SQLNonTransientConnectionException e) { // SQLNonTransientConnectionException
                        // thrown by jt400 jdbc driver when
                        // connection errors
                        failIfSignOnRejected(offsetContext, e);
                        closeAndReconnect();
                        retryAfter(retryWindow, watchDog, RetryWindow.Kind.CONNECTION_LOST, offsetContext, e);
                    }
                    catch (final Exception e) {
                        failIfSignOnRejected(offsetContext, e);
                        retryAfter(retryWindow, watchDog, RetryWindow.Kind.UNKNOWN, offsetContext, e);
                    }
                }
                catch (final InterruptedException e) { // handle InterruptedException during the exception handling
                    if (context.isRunning()) {
                        log.debug("Interrupted", e);
                    }
                }
            }
        }
        finally {
            watchDog.stop();
        }
    }

    /**
     * Wait before the next poll once the read has caught up with the journal head, or found nothing to read.
     * Only a read that stopped short of the head - a full buffer, or a range cut at {@code max.entries} or at
     * the end of a receiver - carries on at once, so catching up is not slowed.
     * <p>
     * Pausing on {@code NotCalled} alone (the head has not moved) is not enough with a live head
     * ({@code journal.additional.delay=0}): on a journal shared with busy tables the head has always moved
     * by the time a read ends, so a source whose own tables are quiet called the IBM i back to back at
     * round-trip speed, ~20 calls a second, for the entries a poll every {@code poll.interval.ms} delivers
     * (Popsink/data-plane#6818).
     */
    private boolean shouldPauseAfter(RetrievalState state) {
        return switch (state) {
            case NotCalled -> true;
            case Success -> dataConnection.reachedJournalHead();
            case MoreDataAvailable -> false;
        };
    }

    /**
     * A whole {@code poll.interval.ms} from now, on a {@link Metronome} of its own like {@link #retryAfter}: a
     * shared one keeps its schedule from the previous pause, so after a stretch of reads without one (a
     * catch-up) its pauses return at once until it has caught up with the wall clock, and the loop spins.
     */
    private void pauseBetweenPolls() throws InterruptedException {
        Metronome.sleeper(pollInterval, clock).pause();
    }

    /**
     * Parks journal streaming for as long as the coordinator keeps {@code context.isPaused()} set, i.e.
     * for the whole run of ad-hoc blocking snapshots it dispatches back to back, re-acknowledging the
     * pause on every tick.
     * <p>
     * The obvious implementation - acknowledge once with {@code streamingPaused()} and then park in
     * {@code context.waitSnapshotCompletion()} - deadlocks with the coordinator (issue #74), and did so
     * twice in one hour in production. {@code waitSnapshotCompletion()} loops on the coordinator's
     * {@code paused} flag and only re-reads it after re-acquiring the coordinator's lock, which the
     * resuming thread holds until it has signalled. The blocking-snapshot executor is single-threaded,
     * so it goes straight from resuming one snapshot to starting the next queued one, and that next task
     * sets {@code paused = true} (and {@code streaming = true}) again before the woken streaming thread
     * gets the lock back. The streaming thread then sees "paused" once more and parks again - this time
     * for good, because the acknowledgement it already sent was consumed by the previous snapshot and the
     * new task is itself parked in {@code waitStreamingPaused()} waiting for an acknowledgement that can
     * no longer come. Both sides read "paused" forever, no snapshot runs, streaming never resumes, and
     * nothing fails: the connector freezes while every health probe stays green.
     * <p>
     * Polling the flag instead of parking on the condition breaks that: the pause is acknowledged again
     * on every tick, so a snapshot task that started while we were already paused gets its handshake and
     * runs, and the acknowledgement can no longer be lost to a race. The cost is one lock acquisition and
     * a {@code signalAll()} with no waiters every {@value #PAUSE_POLL_INTERVAL_MS} ms while paused, and up
     * to that much added latency before streaming resumes - negligible next to a snapshot.
     * <p>
     * The pause is not bounded here: a legitimate blocking snapshot can run for hours, so a timeout on
     * this loop would abort real work. The {@link WatchDog} bounds it instead, using "a snapshot is
     * running" to tell a healthy pause from a wedged one.
     */
    private void awaitBlockingSnapshots(ChangeEventSourceContext context, WatchDog watchDog) throws InterruptedException {
        log.info("Streaming will now pause for an ad-hoc blocking snapshot");
        // The streaming thread stops calling watchDog.alive() while parked here; suspend the activity
        // invariant so it does not interrupt us mid-snapshot. The handshake invariant keeps running.
        watchDog.pause();
        final long pausedAt = System.currentTimeMillis();
        long nextReport = pausedAt + PAUSE_REPORT_INTERVAL_MS;
        try {
            while (context.isRunning() && context.isPaused()) {
                // (re-)acknowledge the pause: this is what a coordinator task parked in
                // waitStreamingPaused() is waiting for, whether it asked before or after we paused
                context.streamingPaused();
                final long now = System.currentTimeMillis();
                if (now >= nextReport) {
                    // a multi-hour pause would otherwise be indistinguishable from a freeze in the logs
                    log.info("Still paused for an ad-hoc blocking snapshot after {}s (snapshot running: {})",
                            (now - pausedAt) / 1000, snapshotActivity.isSnapshotRunning());
                    nextReport = now + PAUSE_REPORT_INTERVAL_MS;
                }
                Thread.sleep(PAUSE_POLL_INTERVAL_MS);
            }
        }
        finally {
            watchDog.resume();
        }
        log.info("Streaming resumed after blocking snapshot, paused for {}ms", System.currentTimeMillis() - pausedAt);
    }

    /**
     * Applies the recovery strategy only to a position the server can no longer resolve, and retries
     * everything else.
     *
     * <p>CPF7053, CPF9801 and CPF7054 all arrive here, and only the first two mean the receiver has been
     * pruned. CPF7054 is a range the server would not take - most often one resolved while the live receiver
     * list and the deliberately delayed journal head disagreed, moments after a receiver roll. Reading that
     * as a lost journal is what reset production connectors to the earliest retained receiver, 70-90 million
     * entries back, every time they caught up with the head (issue #79). A stale range self-heals within the
     * delay window, so the right answer for it is to wait a poll and resolve the range again.</p>
     *
     * <p>The check is on the position, not on the message id: an offset that really does not belong to the
     * journal any more - deleted and recreated under us - also reports CPF7054, and is a genuine loss. The
     * receiver list is what tells the two apart.</p>
     */
    private void recoverIfThePositionIsReallyGone(As400OffsetContext offsetContext, Exception cause) {
        if (dataConnection.isPositionStillAvailable(offsetContext.getPosition())) {
            log.warn("the journal call failed for position {}, but that position is still in the journal's receiver "
                    + "chain: retrying rather than resetting the offset", offsetContext.getPosition(), cause);
            return;
        }
        applyUnavailablePositionRecovery(offsetContext, cause);
    }

    /**
     * Streaming counterpart of {@code As400ConnectorTask.applyUnavailablePositionRecovery}: the journal and its
     * receivers can go away while the connector is running, not only between restarts, so the configured
     * {@link UnavailablePositionRecovery} strategy has to be honoured here too.
     * <p>
     * {@code SNAPSHOT} cannot re-run the initial snapshot from the streaming thread, so it fails the task
     * with the same machine-readable marker used at startup; the offset reset and the fresh snapshot are then
     * done by the startup recovery when the task restarts. Set {@code errors.max.retries} together with a
     * {@code custom.retriable.exception} matching {@link OffsetNoLongerAvailableException#ERROR_CODE} to have
     * the engine restart itself rather than waiting for the orchestrator.
     */
    private void applyUnavailablePositionRecovery(As400OffsetContext offsetContext, Exception cause) {
        final String lost = "journal position " + offsetContext.getPosition() + " is no longer available on the server while streaming";
        // measured before any strategy is applied: whether this is a hole or only duplicates is arithmetic over
        // the chain, and getting it wrong by hand is what the operator escalates (issue #87)
        final Optional<RecoveryCost> cost = dataConnection.recoveryCost(offsetContext.getPosition());
        log.warn("{}; recovering with '{}': {}", lost, connectorConfig.getUnavailablePositionRecovery().getValue(),
                RecoveryCost.describe(cost));
        switch (connectorConfig.getUnavailablePositionRecovery()) {
            case FAIL:
                throw new OffsetNoLongerAvailableException(lost + ". Reset the offset and trigger a snapshot, or set '"
                        + As400ConnectorConfig.UNAVAILABLE_POSITION_RECOVERY.name() + "' to 'snapshot' or 'earliest' to auto-recover.", cause);
            case SNAPSHOT:
                throw new OffsetNoLongerAvailableException(lost + "; failing the task so snapshot.mode '"
                        + connectorConfig.getSnapshotMode().getValue() + "' can take a fresh snapshot to fill the gap when it restarts.", cause);
            case EARLIEST:
                log.warn("DATA GAP: {}; resetting streaming to the earliest available journal receiver: {}.", lost,
                        RecoveryCost.gapStatement(cost), cause);
                offsetContext.setPosition(new JournalProcessedPosition());
                // discard ongoing transactions
                beforeMap.clear();
                txMap.clear();
                bufferRecordMap.clear();
                offsetContext.endTransaction();
        }
    }

    /**
     * Waits out the backoff {@link RetryWindow} sets for this failure, or stops the task with a
     * {@link NotRetriableException} once the failure has outlived its budget. A call that came back failed
     * is not a stalled stream, so the watchdog is told the thread is alive and does not cut the backoff short.
     * <p>
     * The wait is deliberately not taken from a long-lived {@link Metronome}. One advances its tick by exactly
     * one period per {@code pause()} call rather than by the wall clock, and reads that stop short of the
     * journal head never call it, so by the time a failure burst starts its tick is behind by roughly the
     * whole time spent streaming and every {@code pause()} returns immediately. Sharing one with the streaming
     * loop inverted the intent: the busier the connector, the less backoff it got.
     */
    private void retryAfter(RetryWindow retryWindow, WatchDog watchDog, RetryWindow.Kind kind, As400OffsetContext offsetContext,
                            Exception e)
            throws InterruptedException {
        watchDog.alive();
        final Duration backoff = retryWindow.failed(kind, offsetContext.getPosition(), e);
        // a Metronome of its own, created here, so this first and only pause() really waits the whole backoff
        Metronome.sleeper(backoff, clock).pause();
    }

    /**
     * Fails at once on a rejected sign-on, before reconnecting would attempt one more: see
     * {@link As400ErrorHandler#isRetriable}.
     */
    private static void failIfSignOnRejected(As400OffsetContext offsetContext, Exception e) {
        final Throwable rejected = As400ErrorHandler.causedBy(e, AS400SecurityException.class);
        if (rejected != null) {
            throw new NotRetriableException(String.format("The IBM i rejected the connector at offset %s, retrying cannot fix it: %s",
                    offsetContext.getPosition(), rejected.getMessage()), e);
        }
    }

    public void closeAndReconnect() {
        try {
            dataConnection.close();
            dataConnection.connection();
        }
        catch (final Exception e) {
            // the next poll fails the same way, and the retry window reports it
            log.debug("Failure reconnecting command", e);
        }
        try {
            jdbcConnection.close();
            jdbcConnection.connect();
        }
        catch (final Exception e) {
            log.debug("Failure reconnecting sql", e);
        }
    }

    // TODO tidy up exception handling
    private BlockingReceiverConsumer processJournalEntries(As400Partition partition, As400OffsetContext offsetContext)
            throws IOException, SQLNonTransientConnectionException {
        return (nextOffset, r, eheader) -> {
            String longName = eheader.getFile();
            try {
                longName = jdbcConnection.getLongName(eheader.getLibrary(), eheader.getFile());
            }
            catch (final IllegalStateException e) {
                log.error("failed to look up long name", e);
            }
            try {
                final JournalEntryType journalEntryType = eheader.getJournalEntryType();

                if (journalEntryType == null || ignore(journalEntryType)) {
                    log.debug("excluding table {} entry type {}", eheader.getFile(), eheader.getEntryType());
                    return;
                }

                final TableId tableId = new TableId(database, eheader.getLibrary(), longName);
                // the converters may alter a value of this row long after this entry, once its commit arrives
                final RowAttribution row = RowAttribution.ofJournalEntry(tableId, eheader);

                final boolean includeTable = connectorConfig.getTableFilters().dataCollectionFilter()
                        .isIncluded(tableId);

                if (!alwaysProcess.contains(eheader.getJournalCode()) && !includeTable) { // always process journal J
                    // and transaction C
                    // messages
                    log.debug("excluding table {} journal code {}", tableId, eheader.getJournalCode());
                    return;
                }

                log.debug("next event: {} - {} type: {} table: {}", eheader.getTime(), eheader.getSequenceNumber(),
                        eheader.getEntryType(), tableId.table());
                log.debug("Sequence number: {}", eheader.getSystemSequenceNumber());
                switch (journalEntryType) {
                    case START_COMMIT: {
                        // start commit
                        final String txId = eheader.getCommitCycle().toString();
                        log.debug("begin transaction: {}", txId);
                        final TransactionContext txc = new TransactionContext();
                        txc.beginTransaction(txId);
                        offsetContext.setTransaction(txc);
                        txMap.put(txId, txc);
                        warnIfOversized();
                        log.debug("start transaction id {} tx {} table {}", nextOffset, txId, tableId);
                        if (connectorConfig.isTransactionMgmtEnabled()) {
                            startTransaction(txId);
                        }
                        dispatcher.dispatchTransactionStartedEvent(partition, txId, offsetContext,
                                eheader.getTime());
                    }
                        break;
                    case END_COMMIT: {
                        // end commit
                        // TOOD transaction must be provided by the OffsetContext
                        final String txId = eheader.getCommitCycle().toString();
                        final TransactionContext txc = txMap.remove(txId);
                        offsetContext.setTransaction(txc);
                        log.debug("commit transaction id {} tx {} table {}", nextOffset, txId, tableId);
                        if (txc != null) {
                            txc.endTransaction();
                            dispatcher.dispatchTransactionCommittedEvent(partition, offsetContext,
                                    eheader.getTime());
                        }
                        if (connectorConfig.isTransactionMgmtEnabled()) {
                            handleTransaction(txId);
                        }
                        offsetContext.endTransaction();
                    }
                        break;
                    case FILE_CHANGE, FILE_CREATED: {
                        // table has changed - reload schema
                        schema.clearCache(tableId.table(), tableId.schema());
                        schema.getRecordFormat(tableId.table(), tableId.schema());
                        if (journalEntryType == JournalEntryType.FILE_CHANGE && FileChangeDecoder.emptiesFile(r.decode(fileChanges))) {
                            truncate(partition, offsetContext, tableId, eheader, row);
                        }
                    }
                        break;
                    case MEMBER_CLEARED: {
                        truncate(partition, offsetContext, tableId, eheader, row);
                    }
                        break;
                    case BEFORE_IMAGE: {
                        // before image
                        final Object[] dataBefore = r.decode(schema.getFileDecoder());

                        cacheBefore(tableId, eheader.getMember(), dataBefore);
                    }
                        break;
                    case AFTER_IMAGE: {
                        // after image
                        // before image is meant to have been immediately before
                        final Object[] dataBefore = getBefore(tableId, eheader.getMember());
                        final Object[] dataNext = r.decode(schema.getFileDecoder());

                        offsetContext.updateSourceInfo(eheader);
                        dispatchOrBuffer(partition, offsetContext, tableId, eheader, Operation.UPDATE, dataBefore, dataNext, row);
                    }
                        break;
                    case ADD_ROW1, ADD_ROW2: {
                        // record added
                        final Object[] dataNext = r.decode(schema.getFileDecoder());
                        offsetContext.updateSourceInfo(eheader);
                        dispatchOrBuffer(partition, offsetContext, tableId, eheader, Operation.CREATE, null, dataNext, row);
                    }
                        break;
                    case DELETE_ROW: {
                        // record deleted
                        final Object[] dataBefore = r.decode(schema.getFileDecoder());

                        offsetContext.updateSourceInfo(eheader);
                        dispatchOrBuffer(partition, offsetContext, tableId, eheader, Operation.DELETE, dataBefore, null, row);
                    }
                        break;
                    case ROLLBACK_DELETE_ROW: {
                        // delete rollback
                        final String txId = eheader.getCommitCycle().toString();
                        log.debug("rollback delete event id {} tx {} table {}", offsetContext.getPosition(), txId,
                                tableId);
                    }
                        break;
                    case ROLLBACK_AFTER_IMAGE: {
                        // rollback after image
                        final String txId = eheader.getCommitCycle().toString();
                        log.debug("rollback after image event id {} tx {} table {}", offsetContext.getPosition(), txId,
                                tableId);
                    }
                        break;
                    case ROLLBACK_BEFORE_IMAGE: {
                        // rollback before image
                        final String txId = eheader.getCommitCycle().toString();
                        log.debug("rollback before image event id {} tx {} table {}", offsetContext.getPosition(), txId,
                                tableId);
                    }
                        break;
                    case ROLLBACK: {
                        // rollback
                        final String txId = eheader.getCommitCycle().toString();
                        log.debug("rollback event id {} tx {} table {}", offsetContext.getPosition(), txId,
                                tableId);
                        bufferRecordMap.remove(txId);
                        txMap.remove(txId);
                        log.debug("Removed transaction {}", txId);
                    }
                        break;
                    default:
                        break;
                }
            }
            catch (IOException | SQLNonTransientConnectionException e) {
                throw e;
            }
            catch (final Exception e) {
                // same line as the throwable, so the dead-letter record carries the row bytes
                log.error("Failed to process record at offset = " + eheader.getSequenceNumber() + "  in table = " + longName +
                        " at RRN = " + eheader.getRelativeRecordNumber() + " [journalCode = " + eheader.getJournalCode() + ", journalEntryType = "
                        + eheader.getJournalEntryType() + "], " +
                        "skipping and dumping diagnostics if enabled ... record image (hex) = "
                        + r.currentRecordImageHex(Diagnostics.MAX_LOGGED_RECORD_BYTES), e);
            }
        };
    }

    /** Sends the change now, or, under {@code transaction.management}, keeps it until its transaction commits. */
    private void dispatchOrBuffer(As400Partition partition, As400OffsetContext offsetContext, TableId tableId, EntryHeader eheader,
                                  Operation operation, Object[] before, Object[] after, RowAttribution row)
            throws InterruptedException {
        final String txId = eheader.getCommitCycle().toString();
        final TransactionContext txc = txMap.get(txId);
        offsetContext.setTransaction(txc);
        if (txc != null) {
            txc.event(tableId);
        }
        if ("0".equals(txId) || !connectorConfig.isTransactionMgmtEnabled()) {
            log.debug("{} event id {} tx {} table {} not in transaction, dispatching it", operation, offsetContext.getPosition(), txId, tableId);
            dispatcher.dispatchDataChangeEvent(partition, tableId, new As400ChangeRecordEmitter(partition,
                    offsetContext, operation, before, after, clock, connectorConfig, row));
            return;
        }
        log.debug("{} event id {} in transaction {} table {}, buffering it", operation, offsetContext.getPosition(), txId, tableId);
        final List<As400ChangeRecord> bufferList = bufferRecordMap.get(txId);
        if (bufferList == null) {
            // its start commit was never read: the transaction began before the position the connector started from
            log.warn("{} on {} at journal entry {} is dropped: its transaction {} began before the position this task started from, "
                    + "so it has no buffer to wait in for its commit", operation, tableId, eheader.getSequenceNumber(), txId);
            return;
        }
        bufferList.add(new As400ChangeRecord(partition, tableId, new As400ChangeRecordEmitter(partition,
                new As400OffsetContextSnapshot(offsetContext), operation, before, after, clock, connectorConfig, row)));
    }

    /**
     * A file emptied in one operation journals no row delete (Popsink/data-plane#7024): it becomes a truncate,
     * which Debezium's default {@code skipped.operations} drops. A truncate empties the whole table downstream,
     * so the clear of one member of a multi-member file is not sent. Skipped truncates return before the member
     * count: its query, retried as a lost connection, must not stall a deployment that drops the event anyway.
     */
    private void truncate(As400Partition partition, As400OffsetContext offsetContext, TableId tableId, EntryHeader eheader, RowAttribution row)
            throws IOException, InterruptedException {
        if (connectorConfig.getSkippedOperations().contains(Operation.TRUNCATE)) {
            log.warn("{} was emptied at journal entry {} ({}.{}), but skipped.operations drops truncates: none is sent and the rows "
                    + "this clear removed stay at the destination", tableId, eheader.getSequenceNumber(), eheader.getJournalCode(),
                    eheader.getEntryType());
            return;
        }
        final int members;
        try {
            members = jdbcConnection.memberCount(eheader.getLibrary(), eheader.getFile());
        }
        catch (final SQLException e) {
            // retried from this entry: skipped, the destination would keep every row the source emptied
            throw new IOException(String.format("could not count the members of %s, emptied at journal entry %s", tableId, eheader.getSequenceNumber()), e);
        }
        if (members != 1) {
            log.warn("{} was emptied at journal entry {} (member '{}'), but its file has {} members: a truncate would empty the whole table "
                    + "at the destination, so none is sent and the rows this clear removed stay there", tableId, eheader.getSequenceNumber(),
                    eheader.getMember(), members);
            return;
        }
        // no row image to decode, which is what registers the table's schema for a row
        if (schema.getFileDecoder().getRecordFormat(eheader.getFile(), eheader.getLibrary()).isEmpty()) {
            log.warn("{} was emptied at journal entry {}, but its structure can no longer be read: no truncate is sent", tableId,
                    eheader.getSequenceNumber());
            return;
        }
        log.info("{} emptied at journal entry {} ({}.{}): sent as a truncate", tableId, eheader.getSequenceNumber(), eheader.getJournalCode(),
                eheader.getEntryType());
        offsetContext.updateSourceInfo(eheader);
        dispatchOrBuffer(partition, offsetContext, tableId, eheader, Operation.TRUNCATE, null, null, row);
    }

    private void handleTransaction(String txId) throws InterruptedException {
        List<As400ChangeRecord> bufferList = bufferRecordMap.remove(txId);
        if (bufferList != null) {
            for (As400ChangeRecord record : bufferList) {
                As400ChangeRecordEmitter emitter = record.getEmitter();
                dispatcher.dispatchDataChangeEvent(record.getPartition(), record.getTableId(), emitter);
            }
        }
    }

    private void startTransaction(String txId) {
        List<As400ChangeRecord> bufferList = new ArrayList<>();
        bufferRecordMap.put(txId, bufferList);
    }

    private void warnIfOversized() {
        final int txMapSize = txMap.size();
        if (txMapSize >= TRANSACTION_MAP_WARN_SIZE && txMapSize % TRANSACTION_MAP_WARN_SIZE == 0) {
            log.warn("tracking {} in-flight transactions ({} of them buffering events) - commit cycles are being "
                    + "retained without a matching commit or rollback entry and will consume heap until the task restarts",
                    txMapSize, bufferRecordMap.size());
        }
    }

    private boolean ignore(JournalEntryType journalCode) {
        return journalCode == JournalEntryType.OPEN || journalCode == JournalEntryType.CLOSE;
    }

    @Override
    public As400OffsetContext getOffsetContext() {
        return offsetContext;
    }

    @Override
    public Optional<OffsetActivityMonitor<As400Partition, As400OffsetContext>> getOffsetActivityMonitor() {
        if (offsetActivityMonitor == null) {
            offsetActivityMonitor = new As400OffsetActivityMonitor(connectorConfig.getOffsetActivityMonitorInterval());
        }
        return Optional.of(offsetActivityMonitor);
    }
}
