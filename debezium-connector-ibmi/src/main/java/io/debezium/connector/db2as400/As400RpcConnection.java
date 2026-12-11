/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.sql.SQLNonTransientConnectionException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400;
import com.ibm.as400.access.ConnectionDroppedException;
import com.ibm.as400.access.SecureAS400;
import com.ibm.as400.access.SocketProperties;

import io.debezium.DebeziumException;
import io.debezium.config.CommonConnectorConfig;
import io.debezium.connector.db2as400.metrics.As400StreamingChangeEventSourceMetrics;
import io.debezium.ibmi.db2.journal.data.types.As400TextFactory;
import io.debezium.ibmi.db2.journal.retrieve.Connect;
import io.debezium.ibmi.db2.journal.retrieve.FileFilter;
import io.debezium.ibmi.db2.journal.retrieve.JournalInfo;
import io.debezium.ibmi.db2.journal.retrieve.JournalInfoRetrieval;
import io.debezium.ibmi.db2.journal.retrieve.JournalInfoRetrieval.ResolvedJournal;
import io.debezium.ibmi.db2.journal.retrieve.JournalPosition;
import io.debezium.ibmi.db2.journal.retrieve.JournalProcessedPosition;
import io.debezium.ibmi.db2.journal.retrieve.PointerHandles;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalState;
import io.debezium.ibmi.db2.journal.retrieve.RetrieveConfig;
import io.debezium.ibmi.db2.journal.retrieve.RetrieveConfigBuilder;
import io.debezium.ibmi.db2.journal.retrieve.RetrieveJournal;
import io.debezium.ibmi.db2.journal.retrieve.exception.InvalidJournalRangeException;
import io.debezium.ibmi.db2.journal.retrieve.exception.JournalReceiverNotFoundException;
import io.debezium.ibmi.db2.journal.retrieve.exception.LostJournalException;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.EntryHeader;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeader;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.DetailedJournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalReceiverInfo;
import io.debezium.pipeline.source.spi.ChangeEventSource.ChangeEventSourceContext;
import io.debezium.pipeline.spi.OffsetContext;
import io.debezium.pipeline.spi.Partition;

public class As400RpcConnection implements AutoCloseable, Connect<AS400, IOException> {
    private static Logger log = LoggerFactory.getLogger(As400RpcConnection.class);
    private final As400StreamingChangeEventSourceMetrics streamingMetrics;

    private final As400ConnectorConfig config;
    private JournalInfo journalInfo;
    private RetrieveJournal retrieveJournal;
    private AS400 as400;
    private final LogLimmiting periodic = new LogLimmiting(5 * 60 * 1000l);
    private final CatchUpTrend catchUpTrend = new CatchUpTrend();
    private final JournalRates journalRates = new JournalRates();
    /** walking and dispatching the previous block, the part a prefetch hides */
    private long lastConsumedMs;
    private final JournalInfoRetrieval journalInfoRetrieval;
    private final As400TextFactory textFactory;

    private final boolean isSecure;

    public As400RpcConnection(As400ConnectorConfig config, As400StreamingChangeEventSourceMetrics streamingMetrics, List<FileFilter> includes, long cacheWait) {
        super();
        this.config = config;
        this.isSecure = config.getJdbcConfig().getBoolean("secure", config.isSecure());
        this.streamingMetrics = streamingMetrics;
        System.setProperty("com.ibm.as400.access.AS400.guiAvailable", "False");
        // every AS400Text used to encode API parameters and decode journal data is built against
        // this, so the CCSID follows the remote system instead of the connector's own locale
        this.textFactory = createTextFactory();
        this.journalInfoRetrieval = new JournalInfoRetrieval(textFactory, cacheWait, config.cacheAdditionalDelay(), config.getPollInterval().toMillis());
        try {
            final ResolvedJournal resolved = journalInfoRetrieval.resolveJournal(connection(), config.getSchema(),
                    includes, config.skipUncapturableTables());
            journalInfo = resolved.journalInfo();

            if (journalInfo.isCaching()) {
                log.info("journal {} caches: reading up to the live head and moving only as far as the server returns (the "
                        + "{}ms cache wait and {}ms {} are not applied), poll interval {}ms",
                        journalInfo, cacheWait, config.cacheAdditionalDelay(),
                        As400ConnectorConfig.JOURNAL_CACHE_ADDITIONAL_DELAY.name(), config.getPollInterval().toMillis());
            }
            else {
                log.info("journal {}, reading its head {}ms {} behind live, poll interval {}ms", journalInfo,
                        config.cacheAdditionalDelay(), As400ConnectorConfig.JOURNAL_CACHE_ADDITIONAL_DELAY.name(),
                        config.getPollInterval().toMillis());
            }
            log.info("{}", describeRegime(journalInfo, cacheWait, config.cacheAdditionalDelay(),
                    journalInfoRetrieval.headDelayMs(journalInfo), readReceiverChain()));

            boolean transactionMgt = config.isTransactionMgmtEnabled();

            final RetrieveConfig rconfig = new RetrieveConfigBuilder().withAs400(this)
                    .withTextFactory(textFactory)
                    .withJournalBufferSize(config.getJournalBufferSize())
                    .withJournalInfo(journalInfo)
                    .withMaxServerSideEntries(config.getMaxServerSideEntries())
                    .withServerFiltering(true)
                    .withTransactions(transactionMgt)
                    .withIncludeFiles(resolved.includes()).withDumpFolder(config.diagnosticsFolder())
                    .withPointerHandleThreshold(config.getPointerHandleThreshold())
                    .withPrefetch(config.isJournalPrefetchEnabled())
                    .withReadConnections(config.getJournalReadConnectionsMax(), this::openConnection)
                    .withInitialReadConnections(config.getJournalReadConnectionsInitial())
                    .withCatchUpBacklogBuffers(config.getJournalReadConnectionsBacklogBuffers())
                    .build();
            if (config.getJournalReadConnectionsMax() > 1) {
                log.info("a catch-up reads the journal on up to {} connections, one more per {} buffers left, {} opened at start{}",
                        config.getJournalReadConnectionsMax(), config.getJournalReadConnectionsBacklogBuffers(),
                        Math.min(config.getJournalReadConnectionsInitial(), config.getJournalReadConnectionsMax()),
                        config.isJournalPrefetchEnabled() ? "" : ", but journal.prefetch is off: every read stays on the main one");
            }
            retrieveJournal = new RetrieveJournal(rconfig, journalInfoRetrieval);
        }
        catch (final IOException e) {
            log.error("Failed to fetch library", e);
        }
    }

    /**
     * The journal regime line (issue #87): whether this deployment reads at the live head or behind it, and what
     * the retained chain holds - the inputs to "is it exposed to #79" and "what would a recovery cost", which
     * used to be readable only from the receiver list dumped by a failure.
     *
     * <p>A caching journal is read up to the live head, and the position moves only as far as the server returns,
     * which lags live by up to the cache wait. A journal that does not cache is read on the timer,
     * {@code journal.additional.delay} behind live.</p>
     */
    static String describeRegime(JournalInfo journal, long cacheWaitMs, long additionalDelayMs, long effectiveHeadDelayMs,
                                 String chain) {
        return String.format("Journal %s/%s: caching=%s, head=%s, cacheWait=%dms, additionalDelay=%dms, effectiveHeadDelay=%dms, %s",
                journal.journalLibrary(), journal.journalName(), journal.isCaching(),
                journal.isCaching() ? "proven by the read" : "timer", cacheWaitMs, additionalDelayMs,
                effectiveHeadDelayMs, chain);
    }

    /** The chain for the regime line, or why it could not be read: it only feeds a log line and must not fail startup. */
    private String readReceiverChain() {
        try {
            return ReceiverChain.of(journalInfoRetrieval.getReceivers(connection(), journalInfo), Instant.now()).describe();
        }
        catch (final Exception e) {
            log.debug("could not read the receiver chain for the journal regime line", e);
            return "receivers=unavailable (" + e + ")";
        }
    }

    /**
     * What recovering from {@code lost} costs against the receiver chain as it is now, with the rates the
     * periodic diagnostics last measured (issue #87). Empty when the chain cannot be read: it only informs the
     * recovery warning and must never stand in the way of the recovery itself.
     */
    public Optional<RecoveryCost> recoveryCost(JournalProcessedPosition lost) {
        if (journalInfo == null || lost == null) {
            return Optional.empty();
        }
        try {
            final ReceiverChain chain = ReceiverChain.of(journalInfoRetrieval.getReceivers(connection(), journalInfo), Instant.now());
            return Optional.of(new RecoveryCost(lost, chain, journalRates.lastRates()));
        }
        catch (final Exception e) {
            log.warn("could not read the receiver chain to measure the cost of recovering position {}", lost, e);
            return Optional.empty();
        }
    }

    private As400TextFactory createTextFactory() {
        try {
            return As400TextFactory.forSystem(connection());
        }
        catch (final IOException e) {
            log.error("unable to reach the system to read its ccsid, character conversion will fall back "
                    + "to guessing one from the local locale", e);
            return As400TextFactory.localeDefault();
        }
    }

    @Override
    public void close() {
        disconnect(true);
    }

    /**
     * @param stopping the task is stopping: the journal read connections past the main one are closed even when the
     *                 main one was already given up, as after {@link #freePointerHandlesIfDue()}; otherwise nothing
     *                 would close them
     */
    private void disconnect(boolean stopping) {
        closeRequested = true;
        if (as400 != null) {
            log.info("Disconnecting");
        }
        if (retrieveJournal != null && cancelsOnDisconnect(as400 != null, stopping)) {
            // cancels the retrieves in flight, if any, and closes the other read connections
            retrieveJournal.cancelJob();
        }
        dropConnection();
    }

    /**
     * Whether giving up the main connection cancels the journal retrieves and closes the other read connections: when
     * the task stops, always; on a reconnect, only when there was a connection, as after
     * {@link #freePointerHandlesIfDue()} nothing runs and the other connections are still of use.
     */
    static boolean cancelsOnDisconnect(boolean connected, boolean stopping) {
        return connected || stopping;
    }

    /**
     * Gives up the connection object. {@link #connection()} builds a fresh one the next time it is
     * asked, which is what lands us on a different host server job - see
     * {@link #freePointerHandlesIfDue()}.
     */
    private void dropConnection() {
        try {
            if (as400 != null) {
                this.as400.disconnectAllServices();
            }
        }
        catch (final Exception e) {
            log.debug("Problem closing connection", e);
        }
        this.as400 = null;
    }

    public boolean isValid() {
        return (as400 != null && as400.isConnectionAlive(AS400.COMMAND));

    }

    /**
     * Availability of a stored journal position on the server.
     */
    public enum PositionAvailability {
        /** The receiver referenced by the stored position still exists. */
        AVAILABLE,
        /** No position is stored yet (fresh start / blank offset); streaming begins at the earliest receiver. */
        NOT_SET,
        /** The receiver has been pruned/rotated off the server; the position can never be resolved again. */
        PRUNED
    }

    /**
     * Classify a stored offset without collapsing every failure mode into a single boolean.
     * A pruned receiver ({@link PositionAvailability#PRUNED}) is a permanent condition, whereas a
     * transient RPC/connection failure is rethrown so the caller retries instead of wrongly treating
     * the position as lost.
     *
     * @throws DebeziumException if the position could not be validated for a transient reason
     */
    public PositionAvailability checkLogPosition(OffsetContext offsetContext) {
        return checkLogPosition(journalInfoRetrieval, as400, offsetContext);
    }

    static PositionAvailability checkLogPosition(JournalInfoRetrieval journalInfoRetrieval, AS400 as400, OffsetContext offsetContext) {
        if (!(offsetContext instanceof As400OffsetContext offset) || !offset.isPositionSet()) {
            return PositionAvailability.NOT_SET;
        }
        try {
            JournalReceiverInfo receiver = new JournalReceiverInfo(offset.getPosition().getReceiver(), null, null, Optional.empty());
            DetailedJournalReceiver dr = journalInfoRetrieval.getReceiverDetails(as400, receiver);
            return dr != null ? PositionAvailability.AVAILABLE : PositionAvailability.PRUNED;
        }
        catch (JournalReceiverNotFoundException e) {
            // Non-transient: the receiver has been pruned on the source and will never come back.
            log.warn("stored journal position {} points at a receiver that no longer exists on the server ({})", offsetContext, e.getMessageId());
            return PositionAvailability.PRUNED;
        }
        catch (Exception e) {
            // Transient (connection/RPC): do not misreport as lost, let the caller retry.
            throw new DebeziumException("transient failure while validating stored journal position " + offsetContext, e);
        }
    }

    /**
     * Whether the position streaming holds can still be read: its receiver is in the journal's live receiver
     * list and its offset falls inside that receiver's range.
     *
     * <p>This is the check that has to pass before a failed call is allowed to reset the offset. CPF7053,
     * CPF9801 and CPF7054 all report as a position the server would not read, but only one of them means the
     * receiver is gone; the others are a range we resolved badly or a stale one, and resetting for those
     * re-reads the whole retained journal to recover nothing (issue #79).</p>
     *
     * <p>A failure to read the list is not an answer, and the destructive reading is the one that resets, so
     * it reports the position as still available: the caller then retries, which is what a transient RPC
     * failure needs anyway, and the retry limit still bounds it.</p>
     *
     * <p>An object-not-found <em>is</em> an answer: it is the journal itself that has gone (DLTJRN, which ends
     * journaling on every captured file first, so no later change can ever be journaled). No retry can undo
     * that, and treating it as "could not look" is what left a deleted journal to exhaust the retry budget and
     * fail with an unclassified message instead of the OffsetNoLongerAvailableException an orchestrator routes
     * on.</p>
     */
    public boolean isPositionStillAvailable(JournalProcessedPosition position) {
        try {
            return isPositionStillAvailable(journalInfoRetrieval, connection(), journalInfo, position);
        }
        catch (final IOException e) {
            log.warn("no connection to check whether position {} is still available, assuming it is rather than "
                    + "resetting the offset on a failure to look", position, e);
            return true;
        }
    }

    static boolean isPositionStillAvailable(JournalInfoRetrieval journalInfoRetrieval, AS400 as400, JournalInfo journalInfo,
                                            JournalProcessedPosition position) {
        if (position == null || !position.isOffsetSet() || position.getReceiver() == null) {
            return false;
        }
        try {
            final List<DetailedJournalReceiver> receivers = journalInfoRetrieval.getReceivers(as400, journalInfo);
            for (final DetailedJournalReceiver receiver : receivers) {
                if (receiver.isSameReceiver(position)) {
                    final boolean withinRange = position.getOffset().compareTo(receiver.start()) >= 0
                            && position.getOffset().compareTo(receiver.end()) <= 0;
                    if (!withinRange) {
                        log.warn("position {} names a receiver that is still on the server but its offset is outside "
                                + "the receiver's range {}-{}", position, receiver.start(), receiver.end());
                    }
                    return withinRange;
                }
            }
            log.warn("position {} names a receiver that is no longer in the journal's receiver chain {}", position, receivers);
            return false;
        }
        catch (final JournalReceiverNotFoundException e) {
            // The journal object the chain would be read from does not exist, so there is no chain to be in:
            // a definitive negative, not a failure to look.
            log.warn("position {} cannot be in the journal's receiver chain: the journal itself is gone ({})",
                    position, e.getMessageId(), e);
            return false;
        }
        catch (final Exception e) {
            log.warn("could not read the receiver list to check whether position {} is still available, assuming it is "
                    + "rather than resetting the offset on a failure to look", position, e);
            return true;
        }
    }

    public boolean validateLogPosition(Partition partition, OffsetContext offsetContext, CommonConnectorConfig config) {
        // AVAILABLE and NOT_SET are both valid starting points; only a pruned receiver is unavailable.
        return checkLogPosition(offsetContext) != PositionAvailability.PRUNED;
    }

    /**
     * Whether the connection has to be replaced before it is handed out. The check is local: jt400 marks the
     * service disconnected as soon as its socket closes, a host server job ended for instance, or a call on it
     * fails. Only a connection left unused for {@link #IDLE_BEFORE_PING_MS} is pinged, a full round trip, since
     * a link idle that long may have been cut without the socket noticing. Pinging before every call doubled the
     * round trips of a poll (Popsink/data-plane#6875).
     */
    static boolean needsNewConnection(AS400 as400, long idleMs) {
        return as400 == null || !as400.isConnected(AS400.COMMAND)
                || (idleMs >= IDLE_BEFORE_PING_MS && !as400.isConnectionAlive(AS400.COMMAND));
    }

    /** Idle time after which {@link #connection()} pings the connection before handing it out. */
    static final long IDLE_BEFORE_PING_MS = 60_000;
    /**
     * {@link System#nanoTime()} when the connection was last handed out or a journal read on it finished: a
     * monotonic clock, so that a wall clock stepped back cannot hold the ping off
     */
    private volatile long lastUsedNanos = System.nanoTime();
    /** set by {@link #close()}, cleared when {@link #connection()} builds a new connection: a drop it caused is not retried */
    private volatile boolean closeRequested;

    @Override
    public AS400 connection() throws IOException {
        final long now = System.nanoTime();
        final long idleMs = (now - lastUsedNanos) / 1_000_000;
        lastUsedNanos = now;
        if (needsNewConnection(as400, idleMs)) {
            log.info("create new as400 connection");
            // need to both create a new object and connect
            disconnect(false);
            this.as400 = openConnection();
            closeRequested = false;
        }
        return as400;
    }

    /**
     * A new connection, signed on to the command server: a new object, so a host server job of its own. Also opens
     * the connections past the main one that a catch-up reads the journal on, see
     * {@link As400ConnectorConfig#JOURNAL_READ_CONNECTIONS_MAX}; safe from any thread.
     */
    AS400 openConnection() throws IOException {
        try {
            final AS400 opened;
            if (isSecure) {
                final SecureAS400 secureAs400 = new SecureAS400(config.getHostname(), config.getUser(), config.getPassword().toCharArray());
                configureTrustStore(secureAs400, config);
                opened = secureAs400;
            }
            else {
                opened = new AS400(config.getHostname(), config.getUser(), config.getPassword().toCharArray());
            }
            final SocketProperties properties = new SocketProperties();
            properties.setSoTimeout(config.getSocketTimeout());
            opened.setSocketProperties(properties);
            opened.connectService(AS400.COMMAND);
            return opened;
        }
        catch (final Exception e) {
            // thrown to the caller, which reports it: logging every attempt here drowned the reports
            log.debug("Failed to reconnect", e);
            throw new IOException("Failed to reconnect", e);
        }
    }

    /** Whether the last {@link #getJournalEntries} read up to the journal head, see {@link RetrieveJournal#reachedHead()}. */
    public boolean reachedJournalHead() {
        return retrieveJournal != null && retrieveJournal.reachedHead();
    }

    /** Empty when the journal could not be resolved at startup. */
    public Optional<JournalInfo> getJournalInfo() {
        return Optional.ofNullable(journalInfo);
    }

    static void configureTrustStore(SecureAS400 as400, As400ConnectorConfig config) throws IOException, GeneralSecurityException {
        String path = config.getJournalTruststore();
        String password = config.getJournalTruststorePassword();
        if (path == null && password == null) {
            return;
        }
        if (path == null || path.isBlank() || password == null) {
            throw new IllegalArgumentException("Both journal.ssl.truststore.location and journal.ssl.truststore.password must be configured");
        }

        char[] passwordChars = password.toCharArray();
        try {
            KeyStore trustStore = KeyStore.getInstance(new File(path), passwordChars);
            TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(trustStore);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trustManagers.getTrustManagers(), null);
            as400.setSSLSocketFactory(context.getSocketFactory());
        }
        finally {
            Arrays.fill(passwordChars, '\0');
        }
    }

    public JournalPosition getCurrentPosition() throws RpcException {
        try {
            final JournalPosition position = journalInfoRetrieval.getCurrentPosition(connection(), journalInfo);

            return new JournalPosition(position);
        }
        catch (final Exception e) {
            throw new RpcException("Failed to find offset", e);
        }
    }

    public RetrievalState getJournalEntries(ChangeEventSourceContext context, As400OffsetContext offsetCtx, BlockingReceiverConsumer consumer, WatchDog watchDog)
            throws Exception {
        final JournalProcessedPosition position = offsetCtx.getPosition();
        try {

            RetrievalState state = retrieveWithOneRetry(context, position, watchDog);

            logOffsets(position, state);

            watchDog.alive();

            if (state.hasData()) {
                final long started = System.nanoTime();
                // Also break out when an ad-hoc blocking snapshot has been requested (context.isPaused()).
                // Over a large shared journal a single block can hold a huge run of entries that are mostly
                // filtered out; draining it fully keeps refreshing the watchdog (alive() below) yet never
                // returns to the caller's pause handshake, wedging the connector while it still looks live
                // (issue #27). Leaving the loop early lets the caller acknowledge the pause after one entry;
                // the position persisted below makes the next retrieval resume from here.
                while (context.isRunning() && !context.isPaused() && retrieveJournal.nextEntry()) {
                    watchDog.alive();
                    final EntryHeader eheader = retrieveJournal.getEntryHeader();
                    final BigInteger processingOffset = eheader.getSequenceNumber();

                    consumer.accept(processingOffset, retrieveJournal, eheader);
                    // while processing journal entries getPosistion is the current position
                    position.setPosition(retrieveJournal.getPosition());
                }

                // note that getPosition returns the current position or the next continuation offset after the current block
                offsetCtx.setPosition(retrieveJournal.getPosition());
                lastConsumedMs = (System.nanoTime() - started) / 1_000_000;
            }
            // between polls, with the batch dispatched and the position committed: the only safe moment
            // to swap the connection, which a retrieve in flight would be using
            freePointerHandlesIfDue();
            return state;
        }
        catch (LostJournalException e) {
            // this is bad, we've probably lost data; the caller applies the configured recovery strategy
            logLostJournal(position);
            throw e;
        }
        catch (InvalidJournalRangeException e) {
            // not data loss: the server refused the range we asked for. The chain is what the range was
            // resolved against, so it is the first thing needed to work out why (issue #79)
            log.warn("the server refused the journal range for position {}, receivers {}", position, receiversForLogging());
            throw e;
        }
    }

    /**
     * A socket that dies after {@link #connection()} handed it out fails the call that uses it, where the ping
     * before every call used to replace it first (Popsink/data-plane#6875). Nothing has been read from the
     * position yet, so it is read again once on a new connection; a second failure goes to the streaming
     * loop, which retries with a backoff.
     *
     * <p>Not when the drop is the task stopping: {@link #close()} ends the host job of the read in flight, and
     * reading again would fight the cancellation and open a connection nobody closes.</p>
     */
    private RetrievalState retrieveWithOneRetry(ChangeEventSourceContext context, JournalProcessedPosition position,
                                                WatchDog watchDog)
            throws Exception {
        try {
            return retryOnceIfDropped(() -> retrieveJournal.retrieveJournal(position),
                    () -> context.isRunning() && !closeRequested,
                    () -> {
                        dropConnection();
                        // the read starts over, so does its time budget
                        watchDog.alive();
                    }, position);
        }
        finally {
            // a long read is use, not idleness: the next connection() need not ping for it
            lastUsedNanos = System.nanoTime();
        }
    }

    static RetrievalState retryOnceIfDropped(Callable<RetrievalState> retrieve, BooleanSupplier mayRetry, Runnable reconnect,
                                             Object position)
            throws Exception {
        try {
            return retrieve.call();
        }
        catch (ConnectionDroppedException | SocketException e) {
            if (!mayRetry.getAsBoolean()) {
                throw e;
            }
            log.info("the connection to the IBM i dropped ({}), reconnecting and reading position {} again", e.toString(), position);
            reconnect.run();
            try {
                return retrieve.call();
            }
            catch (Exception second) {
                // the drop that started it is the root cause the streaming loop should report
                second.addSuppressed(e);
                throw second;
            }
        }
    }

    /**
     * Frees the pointer handles the retrieves have accumulated, by replacing the connection so that the
     * next retrieve runs in a different host server job.
     *
     * <p>
     * Entries of a table with a LOB column each come back owning an allocation that is only released
     * when the handle is deleted or the job ends. Deleting them individually costs a round trip an
     * entry - 31 ms measured over a wide area link, so 31 seconds for a thousand entry buffer, paid
     * even when the LOB data is never read. Landing on a new job frees all of them at once, for about
     * 1.1 seconds including authentication - 0.02 ms an entry at the default threshold.
     * </p>
     *
     * <p>
     * {@link #connection()} re-establishes everything transparently; only the journal retrieve API's
     * own job-scoped state is affected, and it keeps none across calls.
     * </p>
     */
    private void freePointerHandlesIfDue() {
        final PointerHandles handles = retrieveJournal.pointerHandles();
        if (!handles.shouldCycle()) {
            return;
        }
        if (retrieveJournal.prefetchInFlight()) {
            // no new prefetch starts while the budget is spent, so the next poll can replace it
            log.debug("deferring the replacement of the connection, a journal retrieve is in flight");
            return;
        }
        try {
            log.info("freeing {} outstanding journal pointer handles by replacing the connection",
                    handles.outstanding());
            // dropping the AS400 object, not just disconnecting its service. QZRCSRVS are prestart
            // jobs: disconnecting returns one to a pool and the same object reconnects straight back
            // into it, handles intact, where a new object lands on a different job with a fresh handle
            // space. connection() builds one the next time it is asked.
            dropConnection();
            // the budget clears itself once a retrieve reports a different job, so a recycle that did
            // not take effect shows up as handles that keep accumulating rather than a count silently
            // zeroed on an assumption
        }
        catch (final Exception e) {
            // not fatal: the handles stay outstanding and the next poll tries again. It only becomes a
            // problem if it keeps failing all the way to the API's own maximum.
            log.warn("could not replace the connection to free {} pointer handles", handles.outstanding(), e);
        }
    }

    private void logLostJournal(JournalProcessedPosition position) {
        try {
            final List<DetailedJournalReceiver> receivers = journalInfoRetrieval.getReceivers(connection(), journalInfo);
            log.error("Failed to fetch journal entries '{}'", Map.of("position", position, "receivers", receivers));
        }
        catch (final Exception e) {
            log.error("Failed to fetch journal entries for position {}, receiver list unavailable", position, e);
        }
    }

    /** The receiver chain, or why it could not be read; only for log messages. */
    private Object receiversForLogging() {
        try {
            return journalInfoRetrieval.getReceivers(connection(), journalInfo);
        }
        catch (final Exception e) {
            return "unavailable: " + e;
        }
    }

    private void logOffsets(JournalProcessedPosition position, RetrievalState state) throws IOException, Exception {
        if (periodic.shouldLogRateLimted("offsets")) {
            // moves almost no data: the cost of a round trip
            final long smallCallStarted = System.nanoTime();
            final JournalPosition currentReceiver = getCurrentPosition();
            final long smallCallMs = (System.nanoTime() - smallCallStarted) / 1_000_000;
            // on a caching journal a read that reached the head read all that is readable: what lies between the
            // position and live is still in the journal cache or belongs to no captured file (Popsink/data-plane#6400,
            // #6877), and the lag to live is not a backlog
            final boolean atReadableHead = journalInfoRetrieval.isCaching(journalInfo) && retrieveJournal.reachedHead();
            final BigInteger behind = atReadableHead ? BigInteger.ZERO
                    : behind(position, currentReceiver, () -> journalInfoRetrieval.getReceivers(connection(), journalInfo));
            streamingMetrics.setJournalOffset(currentReceiver.getOffset());
            streamingMetrics.setJournalBehind(behind);
            streamingMetrics.setLastProcessedMs(position.getTimeOfLastProcessed().toEpochMilli());
            final boolean bufferFull = state == RetrievalState.MoreDataAvailable;
            final int growthSamples = catchUpTrend.record(behind, bufferFull);
            streamingMetrics.setJournalBehindGrowthSamples(growthSamples);
            final String rates = recordRates(journalRates, streamingMetrics, System.currentTimeMillis(), currentReceiver.getOffset(),
                    position.isOffsetSet() ? position.getOffset() : null, behind, bufferFull);
            final FirstHeader header = retrieveJournal.getFirstHeader();
            log.info("Current position diagnostics last call {}, header {}, behind {}, parked on receiver {} at offset {}, "
                    + "current receiver {}, at readable head {}, next buffer {} bytes, last block rpc {}ms waited {}ms consumed {}ms, "
                    + "extra read connections {}, small call {}ms, {}, lag growth samples {}, {}", state, header, behind, position.getReceiver(),
                    position.getOffset(), currentReceiver, atReadableHead, retrieveJournal.bufferSize(), retrieveJournal.lastRpcMs(),
                    retrieveJournal.lastWaitMs(), lastConsumedMs, retrieveJournal.extraConnectionsOpen(),
                    smallCallMs, describeLink(header == null ? 0 : header.totalBytes(), retrieveJournal.lastRpcMs(), smallCallMs),
                    growthSamples, rates);
            if (growthSamples >= CatchUpTrend.WARN_AFTER) {
                log.warn("CANNOT CATCH UP: lag grew for {} consecutive samples (now {} behind) with a full {} byte buffer "
                        + "every call; the journal grows faster than this connection reads it and the position will fall out "
                        + "of the retained receivers (issue #30). Check the link rate above, raise buffer.size with "
                        + "max.journal.timeout, or retain receivers for longer.", growthSamples, behind, config.getJournalBufferSize());
            }
        }
    }

    /**
     * Entries between the position and the live head. Across receivers they are counted along the chain, read
     * only then, as sequence numbers do not compare from one receiver to the next; zero when that cannot be told
     * (Popsink/data-plane#6400).
     */
    static BigInteger behind(JournalProcessedPosition position, JournalPosition head,
                             Callable<List<DetailedJournalReceiver>> chain) {
        if (!position.isOffsetSet() || head.receiver().equals(position.getReceiver())) {
            return head.getOffset().subtract(position.getOffset()).max(BigInteger.ZERO);
        }
        try {
            return ReceiverChain.entriesBetween(chain.call(), position.asJournalPosition(), head).orElse(BigInteger.ZERO);
        }
        catch (final Exception e) {
            log.debug("could not read the receiver chain to count the entries behind", e);
            return BigInteger.ZERO;
        }
    }

    /**
     * Feeds one diagnostics sample to {@code rates}, publishes what it measured as gauges, and describes it for
     * the diagnostics line (issue #87). The gauges keep their last measured values through a sample that
     * measures nothing (the first one, one across an offset reset, or one taken with no position yet).
     *
     * @param position the connector's position, null while it has none (a blank {@code earliest} reset)
     */
    static String recordRates(JournalRates rates, As400StreamingChangeEventSourceMetrics metrics, long nowMs, BigInteger head,
                              BigInteger position, BigInteger behind, boolean bufferFull) {
        final Optional<JournalRates.Rates> measured = rates.record(nowMs, head, position, bufferFull);
        measured.ifPresent(r -> {
            metrics.setJournalProductionRate(Math.round(r.production()));
            metrics.setJournalReadRate(Math.round(r.read()));
            metrics.setJournalClosingRate(Math.round(r.closing()));
        });
        return measured.map(r -> r.describe(behind)).orElse("rates n/a until the next sample");
    }

    /**
     * Rate the transfer sustained, net of one round trip, and the bytes that fit in a round trip at that
     * rate. A low rate with tens of KB in flight over a long round trip is a TCP window (an IBM i ships
     * with 64 KiB, {@code CHGTCPA TCPSNDBUF}), which no buffer size or prefetch gets past.
     */
    static String describeLink(long blockBytes, long blockMs, long roundTripMs) {
        final long transferMs = blockMs - roundTripMs;
        if (blockBytes <= 0 || transferMs <= 0) {
            return "link rate n/a";
        }
        final long bytesPerSecond = blockBytes * 1000 / transferMs;
        final long inFlight = bytesPerSecond * roundTripMs / 1000;
        return String.format("link rate %d KB/s, %d KB in flight per round trip", bytesPerSecond / 1024, inFlight / 1024);
    }

    public interface BlockingReceiverConsumer {
        void accept(BigInteger offset, RetrieveJournal r, EntryHeader eheader) throws RpcException, InterruptedException, IOException, SQLNonTransientConnectionException;
    }

    public interface BlockingNoDataConsumer {
        void accept() throws InterruptedException;
    }

    public static class RpcException extends Exception {
        public RpcException(String message, Throwable cause) {
            super(message, cause);
        }

        public RpcException(String message) {
            super(message);
        }
    }

    private static class LogLimmiting {
        private final Map<String, Long> lastLogged = new HashMap<>();
        private final long rate;

        LogLimmiting(long rate) {
            this.rate = rate;
        }

        public boolean shouldLogRateLimted(String type) {
            if (lastLogged.containsKey(type)) {
                if (System.currentTimeMillis() > rate + lastLogged.get(type)) {
                    lastLogged.put(type, System.currentTimeMillis());
                    return true;
                }
            }
            else {
                lastLogged.put(type, System.currentTimeMillis());
                return true;
            }
            return false;
        }
    }
}
