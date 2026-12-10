/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400;
import com.ibm.as400.access.AS400Message;
import com.ibm.as400.access.BinaryConverter;
import com.ibm.as400.access.Job;
import com.ibm.as400.access.MessageFile;
import com.ibm.as400.access.ProgramParameter;
import com.ibm.as400.access.SecureAS400;
import com.ibm.as400.access.ServiceProgramCall;

import io.debezium.ibmi.db2.journal.data.types.Diagnostics;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalCriteria.JournalCode;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalCriteria.JournalEntryType;
import io.debezium.ibmi.db2.journal.retrieve.exception.FatalException;
import io.debezium.ibmi.db2.journal.retrieve.exception.InvalidJournalFilterException;
import io.debezium.ibmi.db2.journal.retrieve.exception.InvalidJournalRangeException;
import io.debezium.ibmi.db2.journal.retrieve.exception.LostJournalException;
import io.debezium.ibmi.db2.journal.retrieve.exception.ObjectLockedException;
import io.debezium.ibmi.db2.journal.retrieve.exception.RetrieveJournalException;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.EntryHeader;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.EntryHeaderDecoder;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeader;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeaderDecoder;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.OffsetStatus;

/**
 * based on the work of Stanley Vong see
 * https://www.ibm.com/docs/en/i/7.5?topic=ssw_ibm_i_75/apis/QJORJRNE.html
 *
 * <p>
 * When a call comes back with the buffer full the server has said where the rest starts, so the call
 * for the next block is issued on a background thread while the caller walks this one. A block is only
 * installed on the caller's thread, in sequence order.
 * </p>
 *
 * <p>
 * With more than one read connection (Popsink/data-plane#6878) the rest of a range that filled the buffer is cut
 * into consecutive sub-ranges by sequence number, and a call for each runs on a connection of its own, up to one per
 * connection, so that a catch-up reads over several host jobs at once. The blocks are still installed one after the
 * other, each starting where the one before it ended, so the position, and the offset committed from it, only ever
 * covers what has been read. A sub-range that fills the buffer has its rest read before the sub-ranges after it.
 * A range is only cut where its end is proven: on a caching journal not on the receiver the head was resolved on.
 * It is only cut while at least {@code journal.read.connections.backlog.buffers} buffers are left in it, and read
 * on one more connection for each further such stretch; below that, one call reads the rest, as with one connection.
 * A source at the journal head never fills the buffer and reads on one connection.
 * </p>
 */
public class RetrieveJournal {
    private static final Logger log = LoggerFactory.getLogger(RetrieveJournal.class);

    /** {@code F.CR}: a member emptied in one operation outside commitment control; inside it, see {@link FileChangeDecoder} */
    private static final JournalCode[] REQUIRED_JOURNAL_CODES = new JournalCode[]{ JournalCode.D, JournalCode.R,
            JournalCode.C, JournalCode.F };
    private static final JournalEntryType[] REQURED_ENTRY_TYPES = new JournalEntryType[]{ JournalEntryType.PT,
            JournalEntryType.PX, JournalEntryType.UP, JournalEntryType.UB, JournalEntryType.DL, JournalEntryType.DR,
            JournalEntryType.CT, JournalEntryType.CG, JournalEntryType.SC, JournalEntryType.CM, JournalEntryType.RB,
            JournalEntryType.CR };
    /** commit entries belong to no file: a file filter drops them all unless they ignore it */
    private static final Set<JournalCode> COMMIT_ENTRIES = Set.of(JournalCode.C);
    /** how many polls a refused range is recalculated for before the caller has to decide what it means */
    private static final int MAX_INVALID_RANGES = 5;
    private final FirstHeaderDecoder firstHeaderDecoder;
    private final EntryHeaderDecoder entryHeaderDecoder;
    private final SystemTimeZone systemTimeZone;
    private final SimpleDateFormat dateFormatter = new SimpleDateFormat("yyMMdd-hhmm");
    private final ReceiverPagination journalReceivers;
    /** the main connection's pointer handles */
    private final PointerHandles pointerHandles;

    RetrieveConfig config;
    private byte[] outputData = null;
    private FirstHeader header = null;
    private EntryHeader entryHeader = null;
    private int offset = -1;
    private JournalProcessedPosition position;
    private MoreData moreData = null;
    /** the last call read its range to the end and that range ended at the journal head */
    private boolean reachedHead;
    /**
     * whether the block being read may move the position to the end of its range once the server has nothing
     * more in it; otherwise the position stays on the last entry returned, see {@link ReceiverPagination#endProven}
     */
    private boolean endProven = true;
    private long totalTransferred = 0;
    /**
     * set by {@link #cancelJob()}, guarded by {@link #prefetches}: no call is handed out until the next poll, so none
     * opens a connection after the cancel that nothing would close
     */
    private boolean cancelled;
    /** the calls running, so that their host jobs can be cancelled asynchronously */
    private final Map<Object, RunningCall> runningJobs = new ConcurrentHashMap<>();
    private final BlockFetcher fetcher;
    /** the size of the next call's receiver variable, see {@link ReceiveBufferSize} */
    private final ReceiveBufferSize bufferSize;
    /** the connections the background calls run on */
    private final ReadConnections connections;
    /** how many background calls may be handed out at once: one per connection, none without prefetch */
    private final int window;
    /**
     * the background calls handed out, in the order their blocks are read: the first starts where the block being
     * read leaves the position, each of the others where the one before it ends. Guarded by itself, as
     * {@link #cancelJob()} may be called from another thread.
     */
    private final Deque<Prefetch> prefetches = new ArrayDeque<>();
    /** background calls whose blocks are no longer wanted but may still be running, and hold their connections */
    private final Queue<Prefetch> discarded = new ConcurrentLinkedQueue<>();
    /** the part of the range being read after the last call handed out, not handed to any call yet; null when none */
    private MoreData planned;
    /** how many sequence numbers a call for a part of {@link #planned} covers; null reads all of it in one call */
    private BigInteger subRangeSpan;
    private volatile long lastRpcMs;
    private long lastWaitMs;
    /** consecutive polls whose resolved range the server refused, see {@link #rangeRejected} */
    private int invalidRanges = 0;
    private final JournalInfoRetrieval journalInfoRetrieval;
    private final LongSupplier clockMs;
    /** when the current run of refusals began, meaningful only while {@link #invalidRanges} is not zero */
    private long firstInvalidRangeMs;

    public RetrieveJournal(RetrieveConfig config, JournalInfoRetrieval journalRetrieval) {
        this(config, journalRetrieval, null);
    }

    /** @param fetcher stands in for the real call in tests */
    RetrieveJournal(RetrieveConfig config, JournalInfoRetrieval journalRetrieval, BlockFetcher fetcher) {
        this(config, journalRetrieval, fetcher, System::currentTimeMillis);
    }

    /** @param clockMs stands in for the wall clock in tests */
    RetrieveJournal(RetrieveConfig config, JournalInfoRetrieval journalRetrieval, BlockFetcher fetcher, LongSupplier clockMs) {
        this(config, journalRetrieval, fetcher, clockMs, SystemTimeZone.QUTCOFFSET);
    }

    /** @param offsetReader stands in for the {@code QUTCOFFSET} read in tests */
    RetrieveJournal(RetrieveConfig config, JournalInfoRetrieval journalRetrieval, BlockFetcher fetcher, LongSupplier clockMs,
                    SystemTimeZone.OffsetReader offsetReader) {
        this(config, journalRetrieval, fetcher, clockMs, offsetReader, System::nanoTime);
    }

    /** @param nanoClock stands in for the monotonic clock that times idle read connections in tests */
    RetrieveJournal(RetrieveConfig config, JournalInfoRetrieval journalRetrieval, BlockFetcher fetcher, LongSupplier clockMs,
                    SystemTimeZone.OffsetReader offsetReader, LongSupplier nanoClock) {
        this.config = config;
        this.journalInfoRetrieval = journalRetrieval;
        this.clockMs = clockMs;
        this.fetcher = fetcher == null ? this::fetch : fetcher;
        firstHeaderDecoder = new FirstHeaderDecoder(config.textFactory());
        systemTimeZone = SystemTimeZone.resolve(config.as400(), clockMs, offsetReader);
        entryHeaderDecoder = new EntryHeaderDecoder(config.textFactory(), systemTimeZone);
        pointerHandles = new PointerHandles(config.pointerHandleThreshold());
        bufferSize = new ReceiveBufferSize(config.journalBufferSize());
        journalReceivers = new ReceiverPagination(journalRetrieval, config.maxServerSideEntries(), config.journalInfo());
        connections = new ReadConnections(config.readConnections(), config.connectionOpener(), pointerHandles,
                config.pointerHandleThreshold(), nanoClock);
        window = config.prefetch() ? connections.size() : 0;
        if (window > 1) {
            connections.warmUp(config.initialReadConnections());
        }
    }

    /** A call running: its host job, and the connection it runs on. */
    private record RunningCall(Job job, AS400 as400) {
    }

    /**
     * retrieves a block of journal data
     *
     * @param previousPosition
     * @return true if the journal was read successfully false if there was some
     *         problem reading the journal
     * @throws Exception
     *
     *                   CURAVLCHN - returns only available journals CURCHAIN will
     *                   work though journals that have happened but may no longer
     *                   be available if the journal is no longer available we need
     *                   to capture this and log an error as we may have missed data
     */
    public RetrievalState retrieveJournal(JournalProcessedPosition previousPosition) throws Exception {
        reachedHead = false;
        synchronized (prefetches) {
            cancelled = false;
        }
        connections.closeIdle();
        final Prefetch pending = nextPrefetch(previousPosition);
        if (pending != null) {
            final Block block = take(pending);
            if (block != null) {
                return install(block, previousPosition, pending.lane().handles(), pending.bufferLength());
            }
        }

        final Optional<PositionRange> continuationOpt = continuationRange(moreData, previousPosition);
        // one hop only: a range we declined, finished or failed on is never reused later
        moreData = null;
        if (continuationOpt.isPresent()) {
            final PositionRange continuation = continuationOpt.get();
            log.debug("continuing within the previous range {}", continuation);
            try {
                awaitMainLane();
                return retrieveJournal(previousPosition, continuation);
            }
            catch (LostJournalException | InvalidJournalRangeException e) {
                // a stale range resolves to CPF7053/CPF9801/CPF7054, none of which mean the data is gone and
                // all of which would cost a re-snapshot: recalculate instead, so a bad guess can never be
                // mistaken for data loss. Only the speculative refresh at the start of a block is skipped,
                // never the corrective re-read of the receiver list that findRange does before declaring a
                // position unresolvable (issue #30). Nothing else is caught: cancelled jobs and connection
                // failures also surface here and retrying them fights the cancellation, while the streaming
                // loop already recovers from them by pausing and refetching with a recalculated range
                log.warn("failed to continue within the previous range {}, recalculating the range", continuation, e);
            }
        }

        // a recalculated range starts afresh: nothing handed out for the previous one is of use
        discardPrefetches();
        final Optional<PositionRange> rangeOpt = journalReceivers.findRange(config.as400().connection(), previousPosition);
        if (rangeOpt.isPresent()) {
            try {
                // don't wrap in a RuntimeException, callers recover from the fatal journal exceptions
                final RetrievalState state = retrieveJournal(previousPosition, rangeOpt.get());
                invalidRanges = 0;
                return state;
            }
            catch (InvalidJournalRangeException e) {
                return rangeRejected(rangeOpt.get(), e);
            }
        }
        return RetrievalState.NotCalled;
    }

    /**
     * A range we resolved ourselves and the server refused (CPF7054). The position is left alone and no
     * state is committed from it: the next poll resolves the range again, by which time the delayed journal
     * head has moved on and the range that crossed a receiver roll is forward again (issue #79).
     *
     * <p>Swallowing it forever would freeze the connector silently on the other reading of CPF7054 - an
     * offset that genuinely does not belong to the journal - so it is handed to the caller, which can tell
     * the two apart by looking the position up in the receiver list, once it has survived
     * {@value #MAX_INVALID_RANGES} polls <em>and</em> outlasted twice the head delay. A count alone undercut
     * the window: at the default 5 s delay and 500 ms poll the inversion holds for ~10 polls, so every
     * receiver roll escalated to ERROR and a streaming retry.</p>
     */
    private RetrievalState rangeRejected(PositionRange range, InvalidJournalRangeException e)
            throws InvalidJournalRangeException {
        final long now = clockMs.getAsLong();
        if (invalidRanges == 0) {
            firstInvalidRangeMs = now;
        }
        invalidRanges++;
        final long refusedForMs = now - firstInvalidRangeMs;
        final long windowMs = 2 * journalInfoRetrieval.headDelayMs(config.journalInfo());
        if (invalidRanges >= MAX_INVALID_RANGES && refusedForMs >= windowMs) {
            log.error("the journal range {} has been refused by the server {} polls running over {}ms, longer than the "
                    + "transient disagreement between the receiver list and the delayed journal head ({}ms)",
                    range, invalidRanges, refusedForMs, windowMs);
            invalidRanges = 0;
            throw e;
        }
        if (invalidRanges == 1) {
            log.warn("the journal range {} was refused by the server, recalculating it on the next poll", range, e);
        }
        else {
            log.debug("the journal range {} was refused again ({} polls, {}ms), recalculating it on the next poll",
                    range, invalidRanges, refusedForMs);
        }
        return RetrievalState.NotCalled;
    }

    /**
     * The background call whose block comes next, taken off the queue, or null when the block has to be read here:
     * nothing was handed out, the rest of a sub-range that ran out of buffer comes first, or the position is not
     * where the calls handed out start, e.g. reset by recovery or left part way through a block for a blocking
     * snapshot, in which case they are all thrown away.
     */
    private Prefetch nextPrefetch(JournalProcessedPosition previousPosition) throws InterruptedException {
        final Prefetch head;
        synchronized (prefetches) {
            head = prefetches.peekFirst();
            if (head != null && startsAt(head, previousPosition)) {
                return prefetches.pollFirst();
            }
        }
        if (head == null) {
            // nothing handed out, so nothing planned after it either: see topUp
            planned = null;
            return null;
        }
        if (moreData != null && previousPosition.equals(moreData.continuation())) {
            log.debug("reading the rest of the sub-range from {} before the blocks fetched after it", previousPosition);
            return null;
        }
        log.debug("position {} is not the prefetched continuation {}, discarding the prefetched blocks", previousPosition, head.from());
        discardPrefetches();
        return null;
    }

    /**
     * Whether the block of a call is the one to read from {@code position}. The server reads a range from its first
     * entry whether or not it was read already: the position alone decides if that entry is skipped, see
     * {@link #alreadyProcessed}. So the sub-range after one whose buffer filled up just before its last entry still
     * serves the position the server left there, its last entry not read yet.
     */
    private static boolean startsAt(Prefetch prefetch, JournalProcessedPosition position) {
        return position.isOffsetSet() && prefetch.from().isOffsetSet()
                && position.asJournalPosition().equals(prefetch.from().asJournalPosition());
    }

    /** The block of a background call, or null when the call found its range stale and the range is to be recalculated. */
    private Block take(Prefetch pending) throws Exception {
        final long started = System.nanoTime();
        try {
            final Block block = pending.task().get();
            lastWaitMs = elapsedMs(started);
            connections.release(pending.lane(), false);
            log.debug("using the prefetched block {} from {} after waiting {}ms", pending.range(), pending.lane(), lastWaitMs);
            return block;
        }
        catch (InterruptedException e) {
            // still running: the next fetch must wait for it
            discarded.add(pending);
            throw e;
        }
        catch (ExecutionException e) {
            lastWaitMs = elapsedMs(started);
            final Throwable cause = e.getCause();
            // a stale range or a journal error says nothing about the connection
            connections.release(pending.lane(), cause instanceof IOException);
            if (isCancelled()) {
                // cancelJob ended the call or closed its connection: the cancellation reaches the caller, nothing is
                // read again, which would reconnect what the cancel just closed
                if (cause instanceof Exception ex) {
                    throw ex;
                }
                throw e;
            }
            if (cause instanceof LostJournalException || cause instanceof InvalidJournalRangeException) {
                // as for the synchronous continuation: a stale range is not data loss
                log.warn("prefetch of the range {} failed, recalculating the range", pending.range(), cause);
                return null;
            }
            if (!pending.lane().isMain() && cause instanceof IOException) {
                // the extra connection failed, to open or during the call, not the main one or the journal: the range
                // is read again from the position on the main connection, and this one rests for a while, so that a
                // host refusing more sessions does not fail every poll. Nothing reaches the streaming loop, whose
                // reconnect would replace the healthy main connection
                if (!(cause instanceof ReadConnections.ClosedWhileOpening)) {
                    log.warn("journal read connection {} failed reading {}, reading on the others for {}ms", pending.lane(), pending.range(),
                            ReadConnections.IDLE_CLOSE_MS, cause);
                    connections.rest(pending.lane());
                }
                return null;
            }
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    private boolean isCancelled() {
        synchronized (prefetches) {
            return cancelled;
        }
    }

    /** Throws away every call handed out and what was planned after them, once they have finished. */
    private void discardPrefetches() throws InterruptedException {
        planned = null;
        final List<Prefetch> abandoned;
        synchronized (prefetches) {
            abandoned = new ArrayList<>(prefetches);
            prefetches.clear();
        }
        discarded.addAll(abandoned);
        awaitDiscarded();
    }

    private int queued() {
        synchronized (prefetches) {
            return prefetches.size();
        }
    }

    /** where a call that ran out of buffer said to carry on from, and the end of the range it was given */
    record MoreData(JournalProcessedPosition continuation, JournalPosition end) {
    }

    /**
     * @return what to carry on from when the server left the range unfinished, otherwise null - the range was
     *         read to its end and where to go next has to be worked out from the journal again
     */
    static MoreData moreDataAfter(FirstHeader header, PositionRange range) {
        if (!header.hasFutureDataAvailable()) {
            return null;
        }
        // copy the continuation, the header is only kept until the next call replaces it
        return new MoreData(new JournalProcessedPosition(header.nextPosition()), range.end());
    }

    /**
     * When a call ends with MORE_DATA_NEW_OFFSET the server stopped filling the buffer before reaching the
     * end of the range we asked for, so we already know there is more data waiting and where it ends. Reusing
     * that range lets us carry on downloading without asking the server for the current journal head and the
     * receiver list again.
     *
     * <p>Only valid when we resume from exactly the continuation offset the server handed back, otherwise we
     * can't tell whether the position is still inside the range. {@code moreData} is cleared on every call and
     * only re-armed by a call that again ran out of buffer, so a range is reused at most once: anything
     * unexpected - a failure, or a position moved by recovery - recalculates it.</p>
     *
     * @return the remaining part of the previous range, or empty when the range has to be recalculated
     */
    static Optional<PositionRange> continuationRange(MoreData moreData, JournalProcessedPosition previousPosition) {
        if (moreData == null) {
            return Optional.empty();
        }
        if (!previousPosition.equals(moreData.continuation())) {
            log.debug("position {} is not the continuation offset {}, refreshing the range", previousPosition,
                    moreData.continuation());
            return Optional.empty();
        }
        final JournalPosition end = moreData.end();
        if (previousPosition.getReceiver().equals(end.receiver())
                && previousPosition.getOffset().compareTo(end.offset()) >= 0) {
            // nothing left in this range - offsets are only comparable within a receiver, when the continuation
            // is in an earlier receiver of the range there is by definition still data between it and the end
            return Optional.empty();
        }
        return Optional.of(new PositionRange(false, new JournalProcessedPosition(previousPosition), end));
    }

    /**
     * Ends the host jobs of the calls running and closes the connections other than the main one. The blocks handed
     * out are no longer wanted. Safe from any thread.
     */
    public void cancelJob() {
        final List<Prefetch> abandoned;
        synchronized (prefetches) {
            abandoned = new ArrayList<>(prefetches);
            prefetches.clear();
            // with the queue: a call queued before this point opens no connection after it, and none is queued
            // until the next poll
            connections.invalidate();
            cancelled = true;
        }
        discarded.addAll(abandoned);
        try {
            killRunningJobs();
        }
        finally {
            // after the kill, which reaches the jobs through the main connection: these go with the jobs they ran
            connections.closeExtras();
        }
    }

    private void killRunningJobs() {
        final List<RunningCall> calls = List.copyOf(runningJobs.values());
        if (calls.isEmpty()) {
            log.debug("No job to cancel");
            return;
        }
        final List<Job> jobs = calls.stream().map(RunningCall::job).toList();
        AS400 killerAs400 = null;
        try {
            // a copy of a connection a call runs on, not the main connection's holder: that would reconnect a dead main
            // connection, which closes it first, which cancels the calls again, and so on (the copy is not connected)
            final AS400 as400 = calls.get(0).as400();
            killerAs400 = (as400 instanceof SecureAS400) ? new SecureAS400(as400) : new AS400(as400);
            for (final Job job : jobs) {
                try {
                    final Job killer = new Job(killerAs400, job.getName(), job.getUser(), job.getNumber());
                    log.info("Killing job {}/{}/{}", job.getName(), job.getUser(), job.getNumber());
                    killer.end(0);
                }
                catch (Throwable e) {
                    log.error("Failed to cancel job name {} user {} number {}", job.getName(), job.getUser(), job.getNumber(), e);
                }
            }
        }
        catch (Throwable e) {
            log.error("Failed to cancel the jobs of {} running journal calls", jobs.size(), e);
        }
        finally {
            if (killerAs400 != null) {
                try {
                    killerAs400.disconnectAllServices();
                }
                catch (Exception e) {
                    log.warn("Failed to disconnect the job cancellation connection", e);
                }
            }
        }
    }

    public RetrievalState retrieveJournal(JournalProcessedPosition previousPosition, final PositionRange range)
            throws Exception {
        this.offset = -1;
        this.entryHeader = null;
        this.position = new JournalProcessedPosition(previousPosition);
        // only set again when this call comes back with more data left in the range, so anything going wrong
        // here means the next call recalculates the range
        this.moreData = null;
        this.reachedHead = false;
        this.endProven = true;

        // will return data for both first entry and last entry
        // but call fails if start == end
        if (range.startEqualsEnd()) {
            this.header = new FirstHeader(0, 0, 0, OffsetStatus.NOT_CALLED,
                    new JournalProcessedPosition(range.end(), Instant.EPOCH, true));

            log.debug("start equals end - range {}", range);
            return RetrievalState.NotCalled;
        }

        awaitDiscarded();
        final long started = System.nanoTime();
        final int bufferLength = bufferSize.current();
        final Block block = fetcher.fetch(config.as400().connection(), previousPosition, range, bufferLength);
        lastWaitMs = elapsedMs(started);
        return install(block, previousPosition, connections.main().handles(), bufferLength);
    }

    /** One {@code QjoRetrieveJournalEntries} call, replaceable in tests. */
    interface BlockFetcher {
        Block fetch(AS400 as400, JournalProcessedPosition from, PositionRange range, int bufferLength) throws Exception;
    }

    /** What one call brought back; {@code job} is the host server job that ran it. */
    record Block(byte[] outputData, FirstHeader header, JournalProcessedPosition end, PositionRange range, String job) {
    }

    /** The parameters of the call reading {@code range} into a receiver variable of {@code bufferLength} bytes. */
    ProgramParameter[] readParameters(PositionRange range, int bufferLength) {
        return parameters(range, bufferLength).build();
    }

    /** A builder of its own for each call: calls on other connections build theirs at the same time. */
    private ParameterListBuilder parameters(PositionRange range, int bufferLength) {
        final ParameterListBuilder builder = new ParameterListBuilder(config.textFactory());
        builder.withJournal(config.journalInfo().journalName(), config.journalInfo().journalLibrary());
        builder.init();
        builder.withBufferLenth(bufferLength);
        builder.filterJournalEntryType(REQURED_ENTRY_TYPES);
        final boolean fileFiltered = config.filtering() && !config.includeFiles().isEmpty();
        // a transaction-buffered source needs the boundaries of every transaction touching its files
        builder.filterJournalCodes(REQUIRED_JOURNAL_CODES, fileFiltered && config.transactions() ? COMMIT_ENTRIES : Set.of());
        if (fileFiltered) {
            builder.withFileFilters(config.includeFiles());
        }
        builder.withRange(range);
        return builder;
    }

    /**
     * Runs the call. Touches none of the block being read; {@code as400} is resolved by the caller. Runs on several
     * threads at once, one per read connection.
     */
    Block fetch(AS400 as400, JournalProcessedPosition from, PositionRange range, int bufferLength) throws Exception {
        // TODO end could be optional for filtering or use same mechanism as non
        // filtering?
        final JournalProcessedPosition end = new JournalProcessedPosition(range.end(), Instant.EPOCH, true);

        final ServiceProgramCall spc = new ServiceProgramCall(as400);
        spc.getServerJob().setLoggingLevel(0);
        final ParameterListBuilder builder = parameters(range, bufferLength);
        final ProgramParameter[] parameters = builder.build();

        spc.setProgram(JournalInfoRetrieval.JOURNAL_SERVICE_LIB, parameters);
        spc.setProcedureName("QjoRetrieveJournalEntries");
        spc.setAlignOn16Bytes(true);
        spc.setReturnValueFormat(ServiceProgramCall.RETURN_INTEGER);
        final Job serverJob = spc.getServerJob();
        final String job = serverJob == null ? null
                : serverJob.getName() + '/' + serverJob.getUser() + '/' + serverJob.getNumber();
        // capture so we can asynchronously cancel it; keyed by this call, not by the job's own equality
        final Object call = new Object();
        if (serverJob != null) {
            runningJobs.put(call, new RunningCall(serverJob, as400));
        }
        final long started = System.nanoTime();
        boolean success;
        try {
            success = spc.run();
        }
        finally {
            runningJobs.remove(call); // job finished
            lastRpcMs = elapsedMs(started);
        }
        if (success) {
            final byte[] data = parameters[0].getOutputData();
            final FirstHeader first;
            synchronized (firstHeaderDecoder) {
                first = firstHeaderDecoder.decode(data, end);
            }
            return new Block(data, first, end, range, job);
        }
        log.debug("retrieve from {} to {} status {}", range.start(), range.end(), success);
        return reThrowIfFatal(from, spc, end, range, job, builder);
    }

    /**
     * Makes the block the one being read and starts fetching the rest of its range, if any.
     *
     * @param handles   the pointer handles of the job that returned it
     * @param askedFor  the size of the receiver variable the call asked for
     */
    private RetrievalState install(Block block, JournalProcessedPosition previousPosition, PointerHandles handles, int askedFor)
            throws IOException {
        this.offset = -1;
        this.entryHeader = null;
        this.position = new JournalProcessedPosition(previousPosition);
        this.moreData = null;
        this.outputData = block.outputData();
        this.header = block.header();
        this.endProven = journalReceivers.endProven(block.range());
        // before the next prefetch is armed, so the read never shares the connection with our own call
        systemTimeZone.refreshIfDue(() -> {
            try {
                awaitMainLane();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted waiting for the call on the main connection");
            }
            return config.as400().connection();
        });
        // handles belong to this job; if it is not the one that allocated the outstanding ones they
        // died with their own job and the budget starts again
        handles.observeJob(block.job());
        // all of them, before topUp may hand the lane the block came on another call: the server allocated a handle
        // for each entry it returned, whether it is read or not, and a lane is replaced before a call once spent
        countPointerHandles(handles);
        totalTransferred += header.totalBytes();
        // before a prefetch is armed: it is sized by the block it continues
        bufferSize.after(header);
        log.debug("retrieve from {} to {} header {}, buffer {} bytes, next {} bytes", block.range().start(), block.range().end(),
                header, askedFor, bufferSize.current());
        if (header.status() == OffsetStatus.MORE_DATA_NEW_OFFSET && header.offset() == 0) {
            if (bufferSize.current() > askedFor) {
                // not even the first entry fitted: stay where we are and ask again with the larger buffer, the
                // next poll works the range out again from this position
                log.debug("the entry after {} does not fit in {} bytes, retrying with {}", previousPosition, askedFor,
                        bufferSize.current());
                return RetrievalState.MoreDataAvailable;
            }
            log.error("buffer too small need to skip this entry {}", previousPosition);
            this.position.setPosition(header.nextPosition());
        }
        if (!hasData()) {
            if (endProven) {
                this.position.setPosition(block.end());
            }
            else {
                // the rest of the range may still be in the journal cache: stay at its start, and ask again next poll.
                // The start, not the position: a blank position read from the first receiver is anchored there
                log.debug("nothing returned up to {} on the attached receiver of a caching journal, staying at {}",
                        block.range().end(), block.range().start());
                this.position.setPosition(block.range().start());
            }
        }
        final MoreData more = moreDataAfter(header, block.range());
        reachedHead = more == null && journalReceivers.endsAtHead(block.range());
        if (more != null) {
            if (queued() == 0 && planned == null) {
                // the rest of a range read from its start; with something still planned, the block is the last
                // sub-range handed out, the backlog having shrunk to one call at a time
                planned = more;
                subRangeSpan = subRangeSpan(block.range(), previousPosition, more, askedFor);
            }
            else {
                // a sub-range ran out of buffer: the rest of it comes before the sub-ranges already handed out
                if (subRangeSpan != null) {
                    subRangeSpan = Optional.ofNullable(measuredSpan(previousPosition, more.continuation(), askedFor, bufferSize.ceiling()))
                            .orElse(subRangeSpan);
                }
                final Optional<PositionRange> rest = continuationRange(more, more.continuation());
                if (!shouldPrefetch() || rest.isEmpty() || !arm(rest.get(), true)) {
                    moreData = more;
                }
            }
        }
        else if (subRangeSpan != null && header.totalBytes() < askedFor / 2) {
            // a sub-range read to its end in less than half a buffer: the entries thinned out, or none of the captured
            // files' are there, and the sub-ranges cut from now on can be longer
            subRangeSpan = subRangeSpan.shiftLeft(1);
        }
        topUp();
        return more == null ? RetrievalState.Success : RetrievalState.MoreDataAvailable;
    }

    /** Not while the pointer handle budget is spent: the connection is about to be replaced. */
    private boolean shouldPrefetch() {
        return window > 0 && !pointerHandles.shouldCycle();
    }

    /**
     * Hands what is planned to background calls, a sub-range each, while a connection is free. Whatever no call could
     * be handed, with none handed out before it, is read on this thread from where the block leaves the position.
     */
    private void topUp() throws IOException {
        if (shouldPrefetch()) {
            while (planned != null && queued() < lanesForBacklog()) {
                // on one connection, all of the rest in one call: the server fills the buffer and says where to go on
                final PositionRange next = nextSubRange(planned, lanesForBacklog() > 1 ? subRangeSpan : null);
                if (next == null) {
                    // nothing left of the range: the next poll works out where to go from the journal again
                    planned = null;
                }
                else if (arm(next, false)) {
                    planned = after(next, planned);
                }
                else {
                    break;
                }
            }
        }
        if (planned != null && queued() == 0 && moreData == null) {
            moreData = planned;
            planned = null;
        }
    }

    /**
     * How many calls the rest of the range is worth: one, then one more for each {@code catchUpBacklogBuffers} buffers
     * left in it, counting what is handed out, up to one per connection. A sub-range is three quarters of a buffer.
     * Drops back to one as the range drains, so the last of it is read in one call and the other connections fall idle.
     */
    private int lanesForBacklog() {
        if (window < 2 || subRangeSpan == null || planned == null) {
            return Math.min(window, 1);
        }
        final JournalProcessedPosition from = planned.continuation();
        final JournalPosition end = planned.end();
        if (!from.getReceiver().equals(end.receiver())) {
            return window;
        }
        return lanesFor(end.getOffset().subtract(from.getOffset()), subRangeSpan, queued(), window, config.catchUpBacklogBuffers());
    }

    /** see {@link #lanesForBacklog()}; in BigInteger, as a receiver's sequence numbers span up to 2^64 */
    static int lanesFor(BigInteger left, BigInteger span, int queued, int window, int backlogBuffers) {
        final BigInteger[] subRanges = left.max(BigInteger.ZERO).divideAndRemainder(span);
        final BigInteger buffers = subRanges[0].add(BigInteger.valueOf(queued + subRanges[1].signum())).multiply(BigInteger.valueOf(3))
                .divide(BigInteger.valueOf(4));
        final BigInteger lanes = BigInteger.ONE.add(buffers.divide(BigInteger.valueOf(backlogBuffers)));
        return lanes.min(BigInteger.valueOf(window)).intValue();
    }

    /**
     * How many sequence numbers each call for the rest of a range covers, see {@link #measuredSpan}. Null, all of the
     * rest in one call, with one connection, or when the range's end is not proven, see {@link ReceiverPagination#endProven}.
     *
     * @param filled the buffer the block that filled it asked for
     */
    private BigInteger subRangeSpan(PositionRange range, JournalProcessedPosition from, MoreData more, int filled) {
        if (window < 2 || range.fromBeginning() || !endProven) {
            return null;
        }
        return measuredSpan(from, more.continuation(), filled, bufferSize.ceiling());
    }

    /**
     * Three quarters of what a call for a sub-range covers at the density of a block that filled its buffer, so that a
     * sub-range of the same density fits in one call. The block that starts a catch-up is often read with a small
     * buffer, see {@link ReceiveBufferSize}, and the calls for the sub-ranges ask for {@code buffer.size}.
     *
     * @param filled   the size of the buffer the block filled
     * @param callSize the size of the buffer a call for a sub-range asks for
     */
    static BigInteger measuredSpan(JournalProcessedPosition from, JournalProcessedPosition continuation, int filled, int callSize) {
        if (!from.isOffsetSet() || !continuation.getReceiver().equals(from.getReceiver())) {
            return null;
        }
        final BigInteger covered = continuation.getOffset().subtract(from.getOffset());
        if (covered.signum() <= 0) {
            return null;
        }
        return covered.multiply(BigInteger.valueOf(3L * callSize)).divide(BigInteger.valueOf(4L * Math.max(1, filled))).max(BigInteger.ONE);
    }

    /**
     * The first sub-range of what is planned: {@code span} sequence numbers from its start, or all of it when it is
     * not longer than that or {@code span} is null. Never crosses a receiver, as no range does. Null when nothing is
     * left of it.
     */
    static PositionRange nextSubRange(MoreData planned, BigInteger span) {
        final Optional<PositionRange> rest = continuationRange(planned, planned.continuation());
        if (rest.isEmpty() || span == null) {
            return rest.orElse(null);
        }
        final JournalProcessedPosition from = planned.continuation();
        final JournalPosition end = planned.end();
        final BigInteger cut = from.getOffset().add(span);
        if (!from.getReceiver().equals(end.receiver()) || cut.compareTo(end.getOffset()) >= 0) {
            return rest.get();
        }
        return new PositionRange(false, new JournalProcessedPosition(from), new JournalPosition(cut, end.receiver()));
    }

    /**
     * What is left planned once {@code subRange} is handed out: from its end, already read by then, to the end of the
     * range. Null when it reaches the end.
     */
    static MoreData after(PositionRange subRange, MoreData planned) {
        if (subRange.end().equals(planned.end())) {
            return null;
        }
        return new MoreData(new JournalProcessedPosition(subRange.end(), Instant.EPOCH, true), planned.end());
    }

    /**
     * Starts the call for {@code range} on a free connection, to be read after the calls handed out, or before them.
     *
     * @return false when no connection is free
     */
    private boolean arm(PositionRange range, boolean first) throws IOException {
        synchronized (prefetches) {
            if (cancelled) {
                return false;
            }
        }
        final ReadConnections.Lane lane = connections.acquire();
        if (lane == null) {
            return false;
        }
        final AS400 main;
        try {
            // resolved on the caller's thread, the holder is not thread safe
            main = lane.isMain() ? config.as400().connection() : null;
        }
        catch (IOException | RuntimeException e) {
            connections.release(lane, false);
            throw e;
        }
        log.debug("prefetching {} on {}", range, lane);
        synchronized (prefetches) {
            if (cancelled) {
                connections.release(lane, false);
                return false;
            }
            // with the queue, see cancelJob
            final Prefetch started = Prefetch.start(fetcher, connections, lane, main, range, bufferSize.ceiling(), connections.generation());
            if (first) {
                prefetches.addFirst(started);
            }
            else {
                prefetches.addLast(started);
            }
        }
        return true;
    }

    /**
     * Waits for the background call on the main connection, if one is handed out, before a call on this thread uses
     * that connection: the two would otherwise run one after the other in its host job, see {@link ReadConnections}.
     * Its block stays queued, a failure is reported when it is taken.
     */
    private void awaitMainLane() throws InterruptedException {
        final Prefetch onMain;
        synchronized (prefetches) {
            onMain = prefetches.stream().filter(p -> p.lane().isMain()).findFirst().orElse(null);
        }
        if (onMain == null || onMain.task().isDone()) {
            return;
        }
        log.debug("waiting for the call for {} on the main connection before using it on this thread", onMain.range());
        try {
            onMain.task().get();
        }
        catch (ExecutionException e) {
            // reported when its block is taken
        }
    }

    /** A background call never overlaps with a foreground one, nor holds a connection it no longer needs. */
    private void awaitDiscarded() throws InterruptedException {
        Prefetch leftover;
        while ((leftover = discarded.peek()) != null) {
            leftover.discard(connections);
            discarded.remove(leftover);
        }
    }

    /** The connection must not be replaced while this is true. */
    public boolean prefetchInFlight() {
        synchronized (prefetches) {
            return prefetches.stream().anyMatch(p -> !p.task().isDone());
        }
    }

    /** How many connections other than the main one are open, see {@link ReadConnections}. */
    public int extraConnectionsOpen() {
        return connections.openExtras();
    }

    /**
     * Whether the last call caught up with the journal head: it returned {@link RetrievalState#Success} for a
     * range that ended at the head. A {@code Success} that is not at the head finished a range cut short at
     * {@code max.entries} or at the end of a receiver, and the next range follows straight on.
     */
    public boolean reachedHead() {
        return reachedHead;
    }

    /** How large a receiver variable the next call asks for. */
    public int bufferSize() {
        return bufferSize.current();
    }

    /** What the last call took on the wire. */
    public long lastRpcMs() {
        return lastRpcMs;
    }

    /** How long the caller stood still for the last block; the difference with {@link #lastRpcMs()} was hidden. */
    public long lastWaitMs() {
        return lastWaitMs;
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    /** The call for a block to come, on a thread of its own and a connection no other call of ours holds. */
    record Prefetch(JournalProcessedPosition from, PositionRange range, FutureTask<Block> task, ReadConnections.Lane lane,
            int bufferLength) {

        /**
         * @param main       the main connection when {@code lane} is its lane, otherwise null and the lane's own is opened by the call
         * @param generation the connections' generation when the call is queued, see {@link ReadConnections#open}
         */
        static Prefetch start(BlockFetcher fetcher, ReadConnections connections, ReadConnections.Lane lane, AS400 main,
                              PositionRange range, int bufferLength, long generation) {
            final JournalProcessedPosition from = range.start();
            final FutureTask<Block> task = new FutureTask<>(() -> {
                if (main != null) {
                    return fetcher.fetch(main, from, range, bufferLength);
                }
                final AS400 as400 = connections.open(lane, generation);
                try {
                    return fetcher.fetch(as400, from, range, bufferLength);
                }
                finally {
                    // closed meanwhile, the call may have signed on again by itself: that job is ended here
                    connections.afterCall(lane, as400, generation);
                }
            });
            // a thread per block: nothing to shut down on reconnect or restart
            final Thread thread = new Thread(task, "journal-prefetch");
            thread.setDaemon(true);
            thread.start();
            return new Prefetch(from, range, task, lane, bufferLength);
        }

        /**
         * Waits for the call, drops its block and gives its connection back; killing the job would take the shared
         * connection with it.
         */
        void discard(ReadConnections connections) throws InterruptedException {
            boolean failed = false;
            try {
                task.get();
            }
            catch (ExecutionException e) {
                failed = e.getCause() instanceof IOException;
                log.debug("discarded prefetch of {} had failed", range, e.getCause());
            }
            connections.release(lane, failed);
        }
    }

    // package-private for tests
    Block reThrowIfFatal(JournalProcessedPosition retrievePosition, final ServiceProgramCall spc,
                         JournalProcessedPosition latestJournalPosition, PositionRange range, String job, ParameterListBuilder builder)
            throws LostJournalException, InvalidJournalRangeException, FatalException, ObjectLockedException {
        for (final AS400Message id : spc.getMessageList()) {
            final String idt = id.getID();
            if (idt == null) {
                log.error("Call failed position {} parameters {} no Id, message: {}", retrievePosition, builder, id.getText());
                continue;
            }
            switch (idt) {
                case "CPF7053": { // sequence number does not exist or break in receivers
                    throw new LostJournalException(String.format("Call failed %s position %s parameters %s failed to find sequence or break in receivers: %s",
                            idt, retrievePosition, builder, getFullAS400MessageText(id)));
                }
                case "CPF9801": { // specify invalid receiver
                    throw new LostJournalException(String.format("Call failed %s position %s parameters %s failed to find sequence or break in receivers: %s",
                            idt, retrievePosition, builder, getFullAS400MessageText(id)));
                }
                case "CPF7054": { // e.g. last < first or using offset that doesn't belong to journal
                    // a range the server would not take, which is a bug in the range we resolved rather than a
                    // pruned receiver - most often an end behind the start, resolved while the receiver list and
                    // the deliberately delayed journal head disagree at a receiver roll. Reporting it as a lost
                    // journal is what reset the offset to the earliest retained receiver (issue #79); the caller
                    // recalculates the range instead, and checks the receiver list before believing the other
                    // reading of CPF7054, an offset that does not belong to this journal at all
                    throw new InvalidJournalRangeException(
                            String.format("Call failed position %s parameters %s failed to find offset or invalid offsets: %s",
                                    retrievePosition, builder, id.getText()));
                }
                case "CPF7060": { // object in filter doesn't exist, or was not journaled
                    throw new InvalidJournalFilterException(
                            String.format("Call failed position %s parameters %s object not found or not journaled: %s", retrievePosition, builder,
                                    getFullAS400MessageText(id)));
                }
                case "CPF7007": { // member allocated by another job, e.g. a nightly reorganise or save
                    // transient: the caller waits for the lock to clear, far longer than for an unknown failure (issue #107).
                    // The first-level text names the member; the help text would cost a round trip on every retry
                    throw new ObjectLockedException(
                            String.format("Call failed position %s parameters %s member locked by another job: %s", retrievePosition, builder,
                                    id.getText()));
                }
                case "CPF7062": {
                    log.debug("Normal when filtering, call failed position {} parameters {} no data received: {}", retrievePosition, builder,
                            id.getText());
                    // if we're filtering we get no continuation offset just an error
                    return new Block(new byte[0], new FirstHeader(0, 0, 0, OffsetStatus.NO_DATA, latestJournalPosition),
                            latestJournalPosition, range, job);
                }
                default:
                    log.error("Call failed position {} parameters {} with error code {} message {}", retrievePosition, builder,
                            idt, getFullAS400MessageText(id));
            }
        }
        throw new RetrieveJournalException(String.format("Call failed position %s", retrievePosition));
    }

    boolean shouldLimitRange() {
        return config.filtering();
    }

    private String getFullAS400MessageText(AS400Message message) {
        try {
            message.load(MessageFile.RETURN_FORMATTING_CHARACTERS);
            return String.format("%s %s", message.getText(), message.getHelp());
        }
        catch (final Exception e) {
            return message.getText();
        }
    }

    /**
     * @return the current position or the next offset for fetching data when the
     *         end of data is reached
     */
    public JournalProcessedPosition getPosition() {
        return position;
    }

    public void setOutputData(byte[] b, FirstHeader header, JournalProcessedPosition position) {
        outputData = b;
        this.header = header;
        this.position = position;
    }

    // test without moving on
    public boolean hasData() {
        if (header.status() == OffsetStatus.NO_DATA) {
            return false;
        }
        if (offset < 0 && header.size() > 0) {
            return true;
        }
        return (offset > 0 && entryHeader.getNextEntryOffset() > 0);
    }

    public boolean futureDataAvailable() {
        return (header.hasFutureDataAvailable());
    }

    public boolean nextEntry() {
        if (header == null) {
            return false;
        }
        if (offset < 0) {
            if (header.size() > 0) {
                offset = header.offset();
                entryHeader = decodeEntryHeader(offset);
                if (alreadyProcessed(position, entryHeader)) {
                    log.debug("skipping already seen entry {} {}", position, entryHeader);
                    return nextEntry();
                }
                updatePosition(position, entryHeader);
                return true;
            }
            else {
                return false;
            }
        }
        else {
            final long nextOffset = entryHeader.getNextEntryOffset();
            if (nextOffset > 0) {
                offset += (int) nextOffset;
                entryHeader = decodeEntryHeader(offset);
                updatePosition(position, entryHeader);
                return true;
            }

            if (header.hasFutureDataAvailable() || endProven) {
                updateOffsetFromContinuation();
            }
            // otherwise the position stays on the last entry returned: the server stopped where the journal cache
            // holds the rest back, if it does, and the next read starts there (issue #103, Popsink/data-plane#6877)
            return false;
        }
    }

    /**
     * Decodes an entry header and notes any pointer handle it came with. The entry's data is already
     * copied into our own buffer and the lob data behind the pointer is read back separately, so the
     * handle itself is of no further use - but the allocation behind it lives until the job ends, so
     * it is counted towards the budget that decides when to end it. See {@link PointerHandles}.
     */
    private EntryHeader decodeEntryHeader(int atOffset) {
        return entryHeaderDecoder.decode(outputData, atOffset);
    }

    /** where an RJNE0200 entry header holds the displacement to the next one */
    static final int NEXT_ENTRY_DISPLACEMENT = 0;
    /** where an RJNE0200 entry header holds its pointer handle: six displacements, six 8-byte fields */
    static final int POINTER_HANDLE = 6 * 4 + 6 * 8;

    /**
     * Notes the pointer handle of every entry of the block. The entry's data is already copied into our own buffer and
     * the LOB data behind the pointer is read back separately, so the handle itself is of no further use, but the
     * allocation behind it lives until the job ends, so it is counted towards the budget that decides when to end it.
     * See {@link PointerHandles}.
     */
    private void countPointerHandles(PointerHandles handles) {
        if (header.size() <= 0) {
            return;
        }
        int at = header.offset();
        for (int entry = 0; entry < header.size() && at >= 0 && at + POINTER_HANDLE + 4 <= outputData.length; entry++) {
            handles.record(BinaryConverter.byteArrayToUnsignedInt(outputData, at + POINTER_HANDLE));
            final long next = BinaryConverter.byteArrayToUnsignedInt(outputData, at + NEXT_ENTRY_DISPLACEMENT);
            if (next <= 0 || next > Integer.MAX_VALUE - at) {
                return;
            }
            at += (int) next;
        }
    }

    /** The pointer handle budget, which the caller drains between polls by replacing the connection. */
    public PointerHandles pointerHandles() {
        return pointerHandles;
    }

    private void updateOffsetFromContinuation() {
        // after we hit the end use the continuation header for the next offset
        final JournalProcessedPosition nextOffset = header.nextPosition();
        log.debug("Setting continuation offset {}", nextOffset);
        position.setPosition(nextOffset);
    }

    static boolean alreadyProcessed(JournalProcessedPosition position, EntryHeader entryHeader) {
        return position.processed() && position.getOffset().equals(entryHeader.getSequenceNumber()) && (!entryHeader.hasReceiver() ||
                (entryHeader.getReceiverLibrary().equals(position.getReceiver().library()) && entryHeader.getReceiver().equals(position.getReceiver().name())));

    }

    private static void updatePosition(JournalProcessedPosition p, EntryHeader entryHeader) {
        if (entryHeader.hasReceiver()) {
            log.debug("offset with receiver {}", entryHeader.getReceiver());
            p.setJournalReceiver(entryHeader.getSequenceNumber(), entryHeader.getReceiver(),
                    entryHeader.getReceiverLibrary(), entryHeader.getTime(), true);
        }
        else {
            // this happens a lot
            log.debug("offset no receiver {}", entryHeader);
            p.setOffset(entryHeader.getSequenceNumber(), entryHeader.getTime(), true);
        }
    }

    public EntryHeader getEntryHeader() {
        return entryHeader;
    }

    public void dumpEntry() {
        final int start = offset + entryHeader.getEntrySpecificDataOffset();
        final long end = entryHeader.getNextEntryOffset();
        log.debug("total offset {} entry specific offset {} next offset {}", start, entryHeader.getEntrySpecificDataOffset(), end);
    }

    public int getOffset() {
        return offset;
    }

    /** The current entry's record image as hex, capped at {@code maxBytes}; "" without a current entry. */
    public String currentRecordImageHex(int maxBytes) {
        if (entryHeader == null || outputData == null) {
            return "";
        }
        final int start = offset + entryHeader.getEntrySpecificDataOffset() + JournalEntryDeocder.ENTRY_SPECIFIC_DATA_OFFSET;
        return Diagnostics.hex(outputData, start, entryHeader.getLength() - JournalEntryDeocder.ENTRY_SPECIFIC_DATA_OFFSET, maxBytes);
    }

    public <T> T decode(JournalEntryDeocder<T> decoder) throws Exception {
        // Diagnostics.dump(outputData, start);
        try {
            final T t = decoder.decode(entryHeader, outputData, offset);
            return t;
        }
        catch (final Exception e) {
            dumpEntryToFile(config.dumpFolder());
            throw e;
        }
    }

    public void dumpEntryToFile(File path) {
        File dumpFile = null;
        if (path != null) {
            boolean created = false;
            for (int i = 0; !created && i < 100; i++) {

                final String formattedDate = dateFormatter.format(new Date());
                final File f = new File(path, String.format("%s-%s", formattedDate, Integer.toString(i)));
                try {
                    created = f.createNewFile();
                    if (created) {
                        dumpFile = f;
                    }
                }
                catch (final IOException e) {
                    log.error("unable to dump to file", e);
                }
            }
            if (dumpFile != null) {
                try {
                    final int start = offset;
                    final int end = outputData.length;

                    final byte[] bdata = Arrays.copyOfRange(outputData, start, end);
                    Files.write(dumpFile.toPath(), bdata);

                    final File entryInfo = new File(dumpFile.getPath() + ".txt");

                    try (FileWriter fw = new FileWriter(entryInfo, true);
                            BufferedWriter bw = new BufferedWriter(fw);
                            PrintWriter out = new PrintWriter(bw)) {
                        out.println(entryHeader.toString());
                        out.print("dumped: ");
                        out.println(end - start);
                        out.print("total length: ");
                        out.println(outputData.length);
                    }
                }
                catch (final IOException e) {
                    log.error("failed to dump problematic data", e);
                }
            }
            else {
                log.error("failed to create a dump file");
            }
        }
    }

    public FirstHeader getFirstHeader() {
        return header;
    }

    public long getTotalTransferred() {
        return totalTransferred;
    }
}
