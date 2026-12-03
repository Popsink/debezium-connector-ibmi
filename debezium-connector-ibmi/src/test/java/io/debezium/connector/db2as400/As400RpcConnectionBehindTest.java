/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.debezium.ibmi.db2.journal.retrieve.JournalPosition;
import io.debezium.ibmi.db2.journal.retrieve.JournalProcessedPosition;
import io.debezium.ibmi.db2.journal.retrieve.JournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.DetailedJournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalStatus;

/**
 * {@code behind} in the diagnostics line counts the entries between the position and the head it can read up
 * to, and never goes negative across receivers (Popsink/data-plane#6400).
 */
class As400RpcConnectionBehindTest {

    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");

    private static JournalProcessedPosition position(String receiver, long offset) {
        return new JournalProcessedPosition(BigInteger.valueOf(offset), new JournalReceiver(receiver, "RCVLIB"), NOW, true);
    }

    private static JournalPosition head(String receiver, long offset) {
        return new JournalPosition(BigInteger.valueOf(offset), new JournalReceiver(receiver, "RCVLIB"));
    }

    @Test
    void onTheSameReceiverItIsTheDifferenceAndTheChainIsNotRead() {
        final AtomicInteger reads = new AtomicInteger();
        assertThat(As400RpcConnection.behind(position("RCV001", 100), head("RCV001", 160), () -> {
            reads.incrementAndGet();
            return List.of();
        })).isEqualTo(BigInteger.valueOf(60));
        assertThat(reads).hasValue(0);
    }

    @Test
    void acrossReceiversItIsCountedAlongTheChain() {
        final List<DetailedJournalReceiver> chain = List.of(
                ReceiverChainTest.receiver("RCV001", NOW.minus(Duration.ofMinutes(60)), 1, 340_441_282,
                        JournalStatus.OnlineSavedDetached),
                ReceiverChainTest.receiver("RCV002", NOW.minus(Duration.ofMinutes(30)), 1, 43_227_205, JournalStatus.Attached));

        assertThat(As400RpcConnection.behind(position("RCV001", 340_441_282), head("RCV002", 36_191_404), () -> chain))
                .isEqualTo(BigInteger.valueOf(36_191_404));
    }

    @Test
    void anUnreadableChainNeverGivesANegativeCount() {
        assertThat(As400RpcConnection.behind(position("RCV001", 340_441_282), head("RCV002", 36_191_404), () -> {
            throw new Exception("connection reset");
        })).isEqualTo(BigInteger.ZERO);
    }
}
