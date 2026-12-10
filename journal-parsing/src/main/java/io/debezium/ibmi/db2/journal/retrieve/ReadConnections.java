/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import java.io.IOException;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400;

/**
 * The connections the background journal calls of {@link RetrieveJournal} run on (Popsink/data-plane#6878).
 *
 * <p>Two calls on one {@code AS400} object land in the same {@code QZRCSRVS} host job and run one after the other, and
 * one connection reads no faster than its TCP stream carries: about 3 MB/s at a 130 ms round trip. Each lane is a
 * connection of its own, so a catch-up that keeps a call in flight on each reads over as many host jobs at once.</p>
 *
 * <ul>
 * <li>Lane 0 is the main connection, the one every other call of the source uses, and the only one the pool never
 * closes. It is resolved on the reading thread, as its holder is not thread safe.</li>
 * <li>The other lanes are opened when a call needs them, on the call's own thread, and closed once unused for
 * {@link #IDLE_CLOSE_MS}: a source at the journal head never needs more than one call at a time. A few may be opened
 * ahead, at start, by {@link #warmUp}: a backlog often follows a restart, and a sign-on costs about a second.</li>
 * <li>A lane whose connection failed, to open or during a call, rests for {@link #IDLE_CLOSE_MS} before it is tried
 * again, so a host refusing more sessions costs one failure, not one a poll.</li>
 * <li>Each lane counts its own job's pointer handles. A lane other than the main one is replaced before a call once
 * its budget is spent, or once a call on it failed; the main connection stays its owner's to replace.</li>
 * </ul>
 *
 * <p>A lane is held by one background call from the moment it is handed out until its block is taken or thrown away,
 * so two background calls never share a connection. The reading thread's own calls go to the main connection whatever
 * runs on lane 0, and run after it in the same host job.</p>
 */
final class ReadConnections {
    private static final Logger log = LoggerFactory.getLogger(ReadConnections.class);

    /** How long a connection other than the main one stays open unused, and a failed one rests. */
    static final long IDLE_CLOSE_MS = 120_000;
    /** A connection unused this long is pinged before a call, as the main one is: NAT or a tunnel may have dropped it. */
    static final long PING_AFTER_IDLE_MS = 60_000;

    /** One connection and the state of the job behind it. */
    static final class Lane {
        private final int index;
        private final PointerHandles handles;
        /** null for the main lane, and for another lane until it is opened or after it is closed */
        private AS400 as400;
        private boolean busy;
        /** the last call on it failed: replaced before the next one */
        private boolean broken;
        private long lastUsedNanos;
        /** {@link System#nanoTime()} before which it is not handed out, after a connection failure */
        private long restingUntilNanos;
        private boolean resting;

        private Lane(int index, PointerHandles handles) {
            this.index = index;
            this.handles = handles;
        }

        boolean isMain() {
            return index == 0;
        }

        /** the pointer handles of the job behind this lane, see {@link PointerHandles} */
        PointerHandles handles() {
            return handles;
        }

        @Override
        public String toString() {
            return "lane " + index;
        }
    }

    /** The connections were closed while one was being opened: it is not kept, and the lane is not to blame. */
    static final class ClosedWhileOpening extends IOException {
        private static final long serialVersionUID = 1L;

        ClosedWhileOpening(Lane lane) {
            super("the journal read connections were closed while " + lane + " was being opened");
        }
    }

    private final Connect<AS400, IOException> opener;
    private final Lane[] lanes;
    private final LongSupplier nanoClock;
    /** moved on by {@link #invalidate()}: a connection opened for an earlier generation is not kept */
    private long generation;
    /** how often the thread {@link #warmUp} starts closes idle connections, until none is open; for tests */
    long idleCheckMs = IDLE_CLOSE_MS / 4;

    /**
     * @param size     the most connections, the main one included
     * @param opener   opens a new connection each time it is asked; only used when {@code size} is more than one
     * @param handles  the main connection's pointer handles
     */
    ReadConnections(int size, Connect<AS400, IOException> opener, PointerHandles handles, long pointerHandleThreshold,
                    LongSupplier nanoClock) {
        final int lanesWanted = opener == null ? 1 : Math.max(1, size);
        this.opener = opener;
        this.nanoClock = nanoClock;
        this.lanes = new Lane[lanesWanted];
        lanes[0] = new Lane(0, handles);
        for (int i = 1; i < lanesWanted; i++) {
            lanes[i] = new Lane(i, new PointerHandles(pointerHandleThreshold));
        }
    }

    /** The most connections the calls may run on at once. */
    int size() {
        return lanes.length;
    }

    /** The main connection's lane, for the calls made on the reading thread. */
    Lane main() {
        return lanes[0];
    }

    /** The current generation, to be handed to {@link #open} by a call queued now. */
    synchronized long generation() {
        return generation;
    }

    /** Connections opened from now on for calls queued before are not kept, see {@link #open}. */
    synchronized void invalidate() {
        generation++;
    }

    /** The first free lane, the main one first, or null when every lane carries a call or rests. */
    synchronized Lane acquire() {
        final long now = nanoClock.getAsLong();
        for (final Lane lane : lanes) {
            if (lane.resting && now - lane.restingUntilNanos >= 0) {
                lane.resting = false;
            }
            if (!lane.busy && !lane.resting) {
                lane.busy = true;
                return lane;
            }
        }
        return null;
    }

    /**
     * Opens, in the background, the connections past the main one up to {@code initial} in all, so that a backlog
     * found at start is read over them without waiting for a sign-on. They close like any other once unused.
     */
    void warmUp(int initial) {
        final int count = Math.min(initial, lanes.length);
        if (count < 2) {
            return;
        }
        final Thread thread = new Thread(() -> {
            for (int i = 1; i < count; i++) {
                final Lane lane = lanes[i];
                final long openedFor;
                synchronized (this) {
                    if (lane.busy || lane.as400 != null) {
                        continue;
                    }
                    lane.busy = true;
                    openedFor = generation;
                }
                boolean failed = false;
                try {
                    open(lane, openedFor);
                }
                catch (final IOException e) {
                    failed = !(e instanceof ClosedWhileOpening);
                    log.warn("could not open journal read connection {} ahead of a catch-up, it is opened when a catch-up needs it", lane, e);
                }
                release(lane, false);
                if (failed) {
                    rest(lane);
                }
            }
            log.info("{} journal read connections open ahead of a catch-up", 1 + openExtras());
            // closed once unused even if no poll comes, as during a snapshot; stops once none is open
            try {
                while (openExtras() > 0) {
                    Thread.sleep(idleCheckMs);
                    closeIdle();
                }
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "journal-read-connections");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * The connection of a lane other than the main one, opened or replaced if need be. Called on the call's own
     * thread, so the sign-on does not hold up the blocks already fetched.
     *
     * @param openedFor the generation when the call was queued: a connection opened past {@link #invalidate()} is
     *                  closed again and the call fails with {@link ClosedWhileOpening}
     */
    AS400 open(Lane lane, long openedFor) throws IOException {
        final AS400 toPing;
        synchronized (this) {
            if (openedFor != generation) {
                throw new ClosedWhileOpening(lane);
            }
            final AS400 current = lane.as400;
            final boolean reusable = current != null && !lane.broken && !lane.handles.shouldCycle() && current.isConnected(AS400.COMMAND);
            if (reusable && (nanoClock.getAsLong() - lane.lastUsedNanos) / 1_000_000 < PING_AFTER_IDLE_MS) {
                return current;
            }
            toPing = reusable ? current : null;
        }
        // a round trip: outside the lock, which the reading thread takes to hand out and give back lanes
        if (toPing != null && isAlive(toPing)) {
            synchronized (this) {
                if (openedFor == generation && lane.as400 == toPing) {
                    return toPing;
                }
            }
        }
        final AS400 stale;
        synchronized (this) {
            if (openedFor != generation) {
                throw new ClosedWhileOpening(lane);
            }
            final AS400 current = lane.as400;
            if (current != null && lane.handles.shouldCycle()) {
                log.info("freeing {} outstanding journal pointer handles on {} by replacing its connection", lane.handles.outstanding(), lane);
            }
            stale = current;
            lane.as400 = null;
            lane.broken = false;
        }
        disconnect(stale);
        log.debug("opening a journal read connection for {}", lane);
        final AS400 opened;
        try {
            opened = opener.connection();
        }
        catch (IOException | RuntimeException e) {
            // e.g. the host refuses more sessions: whether the reader reaches this call or throws it away
            rest(lane);
            throw e;
        }
        synchronized (this) {
            if (openedFor == generation) {
                lane.as400 = opened;
                return opened;
            }
        }
        disconnect(opened);
        throw new ClosedWhileOpening(lane);
    }

    /**
     * Ends the job of a connection a call ran on, on the call's thread, once the call is over, if the connection was
     * closed or replaced meanwhile: jt400 signs a closed connection on again when it is used, on a job nothing else
     * knows of.
     */
    void afterCall(Lane lane, AS400 as400, long openedFor) {
        synchronized (this) {
            if (openedFor == generation && lane.as400 == as400) {
                return;
            }
        }
        disconnect(as400);
    }

    /** Gives a lane back once its block is taken or thrown away. */
    synchronized void release(Lane lane, boolean failed) {
        lane.busy = false;
        lane.lastUsedNanos = nanoClock.getAsLong();
        if (failed && !lane.isMain()) {
            lane.broken = true;
        }
    }

    /** Keeps a lane other than the main one out of use for {@link #IDLE_CLOSE_MS}, its connection closed. */
    void rest(Lane lane) {
        if (lane.isMain()) {
            return;
        }
        final AS400 closed;
        synchronized (this) {
            lane.resting = true;
            lane.restingUntilNanos = nanoClock.getAsLong() + IDLE_CLOSE_MS * 1_000_000;
            closed = lane.busy ? null : lane.as400;
            if (closed != null) {
                lane.as400 = null;
            }
        }
        disconnect(closed);
    }

    /** Closes the connections other than the main one that no call has used for {@link #IDLE_CLOSE_MS}. */
    void closeIdle() {
        final long now = nanoClock.getAsLong();
        for (final Lane lane : lanes) {
            final AS400 idle;
            synchronized (this) {
                if (lane.isMain() || lane.busy || lane.as400 == null || (now - lane.lastUsedNanos) / 1_000_000 < IDLE_CLOSE_MS) {
                    continue;
                }
                idle = lane.as400;
                lane.as400 = null;
            }
            log.info("closing the journal read connection of {}, unused for {}ms", lane, IDLE_CLOSE_MS);
            disconnect(idle);
        }
    }

    /**
     * Closes every connection other than the main one, including those a call is running on, which then fails. Safe
     * from any thread.
     */
    void closeExtras() {
        for (final Lane lane : lanes) {
            final AS400 open;
            synchronized (this) {
                if (lane.isMain()) {
                    continue;
                }
                open = lane.as400;
                lane.as400 = null;
            }
            disconnect(open);
        }
    }

    /** How many connections other than the main one are open, for diagnostics. */
    synchronized int openExtras() {
        int open = 0;
        for (final Lane lane : lanes) {
            if (!lane.isMain() && lane.as400 != null) {
                open++;
            }
        }
        return open;
    }

    /** a round trip, on the call's own thread */
    private static boolean isAlive(AS400 as400) {
        final boolean alive = as400.isConnectionAlive(AS400.COMMAND);
        if (!alive) {
            log.info("a journal read connection unused for over {}ms no longer answers, replacing it", PING_AFTER_IDLE_MS);
        }
        return alive;
    }

    private static void disconnect(AS400 as400) {
        if (as400 == null) {
            return;
        }
        try {
            as400.disconnectAllServices();
        }
        catch (final Exception e) {
            log.debug("problem closing a journal read connection", e);
        }
    }
}
