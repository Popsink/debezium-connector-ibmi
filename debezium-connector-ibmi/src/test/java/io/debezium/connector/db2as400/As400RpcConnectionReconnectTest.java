/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.SocketException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.ibm.as400.access.AS400;
import com.ibm.as400.access.ConnectionDroppedException;

import io.debezium.ibmi.db2.journal.retrieve.RetrievalState;

/**
 * The connection is checked locally before each call and pinged only after a long idle; a call it fails
 * because the socket died in between is read again once on a new connection (Popsink/data-plane#6875).
 */
class As400RpcConnectionReconnectTest {
    private final AS400 as400 = mock(AS400.class);

    @Test
    void aConnectionInUseIsHandedOutWithoutAPing() {
        when(as400.isConnected(AS400.COMMAND)).thenReturn(true);

        assertThat(As400RpcConnection.needsNewConnection(as400, 2_000)).isFalse();
        verify(as400, never()).isConnectionAlive(anyInt());
    }

    @Test
    void aConnectionWhoseSocketClosedIsReplacedWithoutAPing() {
        // jt400 marks the service disconnected once its socket reads end of stream, e.g. the QZRCSRVS job ended
        when(as400.isConnected(AS400.COMMAND)).thenReturn(false);

        assertThat(As400RpcConnection.needsNewConnection(as400, 2_000)).isTrue();
        verify(as400, never()).isConnectionAlive(anyInt());
    }

    @Test
    void aConnectionIdleForLongIsPinged() {
        when(as400.isConnected(AS400.COMMAND)).thenReturn(true);
        when(as400.isConnectionAlive(AS400.COMMAND)).thenReturn(false);

        assertThat(As400RpcConnection.needsNewConnection(as400, As400RpcConnection.IDLE_BEFORE_PING_MS)).isTrue();
        verify(as400).isConnectionAlive(AS400.COMMAND);
    }

    @Test
    void noConnectionYetIsCreated() {
        assertThat(As400RpcConnection.needsNewConnection(null, 0)).isTrue();
    }

    @Test
    void aCallOnADroppedConnectionIsReadAgainOnANewOne() throws Exception {
        final AtomicInteger dropped = new AtomicInteger();
        final Callable<RetrievalState> retrieve = answers(dropped(),
                RetrievalState.Success);

        assertThat(As400RpcConnection.retryOnceIfDropped(retrieve, () -> true, dropped::incrementAndGet, "position")).isEqualTo(RetrievalState.Success);
        assertThat(dropped).hasValue(1);
    }

    @Test
    void aResetSocketIsReadAgainToo() throws Exception {
        final AtomicInteger dropped = new AtomicInteger();
        final Callable<RetrievalState> retrieve = answers(new SocketException("Connection reset"), RetrievalState.NotCalled);

        assertThat(As400RpcConnection.retryOnceIfDropped(retrieve, () -> true, dropped::incrementAndGet, "position")).isEqualTo(RetrievalState.NotCalled);
        assertThat(dropped).hasValue(1);
    }

    @Test
    void aSecondFailureGoesToTheStreamingLoop() {
        final AtomicInteger dropped = new AtomicInteger();
        final Callable<RetrievalState> retrieve = answers(new SocketException("Connection reset"),
                dropped());

        assertThatThrownBy(() -> As400RpcConnection.retryOnceIfDropped(retrieve, () -> true, dropped::incrementAndGet, "position"))
                .isInstanceOf(ConnectionDroppedException.class);
        assertThat(dropped).hasValue(1);
    }

    @Test
    void anyOtherFailureIsNotRetriedHere() {
        final AtomicInteger dropped = new AtomicInteger();
        final Callable<RetrievalState> retrieve = answers(new IOException("Failed to reconnect"), RetrievalState.Success);

        assertThatThrownBy(() -> As400RpcConnection.retryOnceIfDropped(retrieve, () -> true, dropped::incrementAndGet, "position"))
                .hasMessage("Failed to reconnect");
        assertThat(dropped).hasValue(0);
    }

    @Test
    void theRetryKeepsTheDropThatStartedIt() {
        final SocketException reset = new SocketException("Connection reset");
        final Callable<RetrievalState> retrieve = answers(reset, new IOException("Failed to reconnect"));

        assertThatThrownBy(() -> As400RpcConnection.retryOnceIfDropped(retrieve, () -> true, () -> {
        }, "position"))
                .hasMessage("Failed to reconnect")
                .satisfies(e -> assertThat(e.getSuppressed()).containsExactly(reset));
    }

    @Test
    void stoppingClosesTheOtherReadConnectionsEvenWithoutAMainOne() {
        assertThat(As400RpcConnection.cancelsOnDisconnect(false, true))
                .as("after the main connection was given up to free pointer handles, nothing else would close them").isTrue();
        assertThat(As400RpcConnection.cancelsOnDisconnect(true, true)).isTrue();
    }

    @Test
    void aReconnectCancelsOnlyWhenThereWasAConnection() {
        assertThat(As400RpcConnection.cancelsOnDisconnect(true, false)).isTrue();
        assertThat(As400RpcConnection.cancelsOnDisconnect(false, false))
                .as("rebuilding the main connection given up between polls: the other connections are still of use").isFalse();
    }

    /** close() ends the host job of the read in flight when the task stops: reading again would fight it */
    @Test
    void aDropWhileStoppingIsNotRetried() {
        final AtomicInteger dropped = new AtomicInteger();
        final Callable<RetrievalState> retrieve = answers(new SocketException("Connection reset"), RetrievalState.Success);

        assertThatThrownBy(() -> As400RpcConnection.retryOnceIfDropped(retrieve, () -> false, dropped::incrementAndGet, "position"))
                .hasMessage("Connection reset");
        assertThat(dropped).hasValue(0);
    }

    /** jt400 builds it itself when the socket reads end of stream */
    private static ConnectionDroppedException dropped() {
        return mock(ConnectionDroppedException.class);
    }

    /** a retrieve that answers each call with the next of {@code outcomes}: a state, or an exception thrown */
    private static Callable<RetrievalState> answers(Object... outcomes) {
        final Deque<Object> left = new ArrayDeque<>(List.of(outcomes));
        return () -> {
            final Object next = left.removeFirst();
            if (next instanceof Exception e) {
                throw e;
            }
            return (RetrievalState) next;
        };
    }
}
