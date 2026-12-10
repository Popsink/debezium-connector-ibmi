/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeader;

/**
 * How large a receiver variable the next {@code QjoRetrieveJournalEntries} call asks for. The host spends CPU
 * in proportion to the size asked for, not to what comes back (~0.55 ms per MiB per call on PUB400), and the
 * worker allocates all of it, so a source that only finds a few entries per poll should not pay for
 * {@code buffer.size} every time (Popsink/data-plane#6819).
 *
 * <ul>
 * <li>A call that came back full says nothing about how much is waiting: the next one asks for
 * {@code buffer.size}, so a burst is read at full size from its second call.</li>
 * <li>A call that did not fill its buffer read its range to the end, so what it returned is how much the journal
 * grew between two polls: the next one asks for {@value #HEADROOM} times that, so a busier poll still fits in one
 * call, between {@link #FLOOR} and {@code buffer.size}. A burst is over after one call and a trickle is back at the
 * floor on the next; a steady source asks for the same size every time.</li>
 * </ul>
 *
 * <p>Only touched on the thread that reads the blocks, including for the size of a prefetch, which is decided
 * before the prefetch is started.</p>
 */
final class ReceiveBufferSize {
    static final int FLOOR = ParameterListBuilder.DEFAULT_JOURNAL_BUFFER_SIZE;
    static final int HEADROOM = 2;

    private final int floor;
    private final int ceiling;
    private int current;

    /** @param ceiling {@code buffer.size}; a ceiling under {@link #FLOOR} is used as is */
    ReceiveBufferSize(int ceiling) {
        this.ceiling = ceiling;
        this.floor = Math.min(FLOOR, ceiling);
        this.current = floor;
    }

    int current() {
        return current;
    }

    /** {@code buffer.size}: what a call for a sub-range of a catch-up asks for, see {@link RetrieveJournal} */
    int ceiling() {
        return ceiling;
    }

    /** Sizes the next call from what the last one brought back. */
    void after(FirstHeader header) {
        if (header.hasFutureDataAvailable()) {
            current = ceiling;
        }
        else {
            current = (int) Math.max(floor, Math.min(ceiling, (long) HEADROOM * header.totalBytes()));
        }
    }
}
