/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeader;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.OffsetStatus;

/**
 * The receiver variable is sized to what the reads need, between 128 KiB and {@code buffer.size}
 * (Popsink/data-plane#6819).
 */
class ReceiveBufferSizeTest {
    private static final int KIB = 1024;
    private static final int MIB = 1024 * KIB;
    private static final JournalProcessedPosition NEXT = new JournalProcessedPosition(BigInteger.TEN,
            new JournalReceiver("receiver", "receiverLibrary"), Instant.EPOCH, false);

    private static final FirstHeader FULL = new FirstHeader(MIB, 64, 10, OffsetStatus.MORE_DATA_NEW_OFFSET, NEXT);
    private static final FirstHeader NOTHING = new FirstHeader(0, 0, 0, OffsetStatus.NO_DATA, NEXT);
    /** the buffer was too small for even one entry */
    private static final FirstHeader NOTHING_FITTED = new FirstHeader(100, 0, 0, OffsetStatus.MORE_DATA_NEW_OFFSET, NEXT);

    private static FirstHeader returned(int bytes) {
        return new FirstHeader(bytes, 64, 100, OffsetStatus.DATA, NEXT);
    }

    @Test
    void startsAtTheFloor() {
        assertEquals(128 * KIB, new ReceiveBufferSize(8 * MIB).current());
    }

    @Test
    void aFullBlockGoesStraightToTheCeiling() {
        final ReceiveBufferSize size = new ReceiveBufferSize(8 * MIB);
        size.after(FULL);
        assertEquals(8 * MIB, size.current(), "a burst is read at buffer.size from its second call");
        size.after(FULL);
        assertEquals(8 * MIB, size.current());
    }

    @Test
    void theCallThatEndsABurstSizesTheNextOneAndATrickleIsBackAtTheFloorAfterIt() {
        final ReceiveBufferSize size = new ReceiveBufferSize(8 * MIB);
        size.after(FULL);
        size.after(returned(300 * KIB));
        assertEquals(600 * KIB, size.current(), "twice what the tail of the burst brought back");
        size.after(returned(4 * KIB));
        assertEquals(128 * KIB, size.current(), "a trickle needs no gap to come back down");
    }

    @Test
    void aSteadySourceAsksForTheSameSizeEveryTime() {
        final ReceiveBufferSize size = new ReceiveBufferSize(8 * MIB);
        size.after(FULL);
        for (int i = 0; i < 5; i++) {
            size.after(returned(MIB));
            assertEquals(2 * MIB, size.current());
        }
    }

    @Test
    void neverAboveTheCeilingNorBelowTheFloor() {
        final ReceiveBufferSize size = new ReceiveBufferSize(4 * MIB);
        size.after(returned(3 * MIB));
        assertEquals(4 * MIB, size.current());
        size.after(NOTHING);
        assertEquals(128 * KIB, size.current());
    }

    @Test
    void anEntryThatDidNotFitIsRetriedAtTheCeiling() {
        final ReceiveBufferSize size = new ReceiveBufferSize(8 * MIB);
        size.after(NOTHING_FITTED);
        assertEquals(8 * MIB, size.current(), "a full block with no entry is still a full block");
    }

    @Test
    void aCeilingBelowTheFloorIsUsedAsIs() {
        final ReceiveBufferSize size = new ReceiveBufferSize(64 * KIB);
        assertEquals(64 * KIB, size.current());
        size.after(FULL);
        assertEquals(64 * KIB, size.current());
        size.after(NOTHING);
        assertEquals(64 * KIB, size.current());
    }
}
