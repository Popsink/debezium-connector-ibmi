/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.debezium.config.CommonConnectorConfig;
import io.debezium.config.Configuration;
import io.debezium.connector.db2as400.As400RpcConnection.BlockingReceiverConsumer;
import io.debezium.ibmi.db2.journal.retrieve.JdbcFileDecoder;
import io.debezium.ibmi.db2.journal.retrieve.JournalEntryType;
import io.debezium.ibmi.db2.journal.retrieve.JournalProcessedPosition;
import io.debezium.ibmi.db2.journal.retrieve.JournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalState;
import io.debezium.ibmi.db2.journal.retrieve.RetrieveJournal;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.EntryHeader;
import io.debezium.pipeline.ErrorHandler;
import io.debezium.pipeline.EventDispatcher;
import io.debezium.pipeline.source.spi.ChangeEventSource.ChangeEventSourceContext;
import io.debezium.relational.TableId;
import io.debezium.util.Clock;

/**
 * The journal names a file by its system name: under {@code system} naming an entry is emitted under it as is,
 * under {@code long} under the long name it resolves to (Popsink/data-plane#4600).
 */
class As400StreamingTableNamingTest {

    private static final String DATABASE = "DTEST";
    private static final String LIBRARY = "LIB";
    private static final String SYSTEM_NAME = "CUSTMST";
    private static final String LONG_NAME = "CustomerMaster";
    private static final BigInteger SEQUENCE = BigInteger.valueOf(12345);

    private static final class SingleIterationContext implements ChangeEventSourceContext {
        private final AtomicInteger runningChecks = new AtomicInteger();

        @Override
        public boolean isRunning() {
            return runningChecks.getAndIncrement() == 0;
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

    private static As400ConnectorConfig config(String capturedName) {
        return new As400ConnectorConfig(Configuration.create()
                .with(CommonConnectorConfig.TOPIC_PREFIX, "server1")
                .with(As400ConnectorConfig.DATABASE_NAME, DATABASE)
                .with(As400ConnectorConfig.SCHEMA, LIBRARY)
                .with(As400ConnectorConfig.TABLE_INCLUDE_LIST, LIBRARY + "." + capturedName)
                .with(CommonConnectorConfig.POLL_INTERVAL_MS, 1)
                .build());
    }

    private static JournalProcessedPosition positionAt(BigInteger offset) {
        return new JournalProcessedPosition(offset, new JournalReceiver("RCV0001", "RCVLIB"), Instant.EPOCH, true);
    }

    /** One insert journaled against the file's system name, the only name a journal entry carries. */
    private static As400RpcConnection oneInsert() throws Exception {
        final EntryHeader eheader = mock(EntryHeader.class);
        when(eheader.getJournalEntryType()).thenReturn(JournalEntryType.ADD_ROW1);
        when(eheader.getJournalCode()).thenReturn('R');
        when(eheader.getLibrary()).thenReturn(LIBRARY);
        when(eheader.getFile()).thenReturn(SYSTEM_NAME);
        when(eheader.getSequenceNumber()).thenReturn(SEQUENCE);
        when(eheader.getRelativeRecordNumber()).thenReturn(BigInteger.ONE);
        when(eheader.getCommitCycle()).thenReturn(BigInteger.ZERO);
        final RetrieveJournal retrieveJournal = mock(RetrieveJournal.class);
        when(retrieveJournal.decode(any())).thenReturn(new Object[]{ "x" });

        final As400RpcConnection dataConnection = mock(As400RpcConnection.class);
        when(dataConnection.getJournalEntries(any(), any(), any(), any())).thenAnswer(invocation -> {
            final As400OffsetContext offsetContext = invocation.getArgument(1);
            invocation.getArgument(2, BlockingReceiverConsumer.class).accept(SEQUENCE, retrieveJournal, eheader);
            offsetContext.getPosition().setPosition(positionAt(SEQUENCE));
            return RetrievalState.Success;
        });
        return dataConnection;
    }

    @SuppressWarnings("unchecked")
    private static EventDispatcher<As400Partition, TableId> stream(As400ConnectorConfig config, As400JdbcConnection jdbcConnection)
            throws Exception {
        final EventDispatcher<As400Partition, TableId> dispatcher = mock(EventDispatcher.class);
        final As400DatabaseSchema schema = mock(As400DatabaseSchema.class);
        when(schema.getFileDecoder()).thenReturn(mock(JdbcFileDecoder.class));
        final As400StreamingChangeEventSource source = new As400StreamingChangeEventSource(config, oneInsert(), jdbcConnection,
                dispatcher, mock(ErrorHandler.class), Clock.SYSTEM, schema, new SnapshotActivity());
        source.execute(new SingleIterationContext(), new As400Partition(config.getLogicalName()),
                new As400OffsetContext(config, positionAt(SEQUENCE.subtract(BigInteger.ONE))));
        return dispatcher;
    }

    private static As400JdbcConnection jdbcConnection(boolean systemNaming) {
        final As400JdbcConnection jdbcConnection = mock(As400JdbcConnection.class);
        when(jdbcConnection.getRealDatabaseName()).thenReturn(DATABASE);
        when(jdbcConnection.isSystemNaming()).thenReturn(systemNaming);
        when(jdbcConnection.getLongName(LIBRARY, SYSTEM_NAME)).thenReturn(LONG_NAME);
        return jdbcConnection;
    }

    @Test
    void systemNamingEmitsAnEntryUnderTheSystemNameTheJournalGives() throws Exception {
        final As400JdbcConnection jdbcConnection = jdbcConnection(true);

        final EventDispatcher<As400Partition, TableId> dispatcher = stream(config(SYSTEM_NAME), jdbcConnection);

        verify(dispatcher).dispatchDataChangeEvent(any(), eq(new TableId(DATABASE, LIBRARY, SYSTEM_NAME)), any());
        verify(jdbcConnection, never()).getLongName(anyString(), anyString());
    }

    @Test
    void longNamingEmitsAnEntryUnderTheLongNameItResolvesTo() throws Exception {
        final EventDispatcher<As400Partition, TableId> dispatcher = stream(config(LONG_NAME), jdbcConnection(false));

        verify(dispatcher).dispatchDataChangeEvent(any(), eq(new TableId(DATABASE, LIBRARY, LONG_NAME)), any());
    }
}
