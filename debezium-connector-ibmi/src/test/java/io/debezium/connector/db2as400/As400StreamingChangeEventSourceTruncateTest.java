/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigInteger;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import io.debezium.config.CommonConnectorConfig;
import io.debezium.config.Configuration;
import io.debezium.connector.db2as400.As400RpcConnection.BlockingReceiverConsumer;
import io.debezium.data.Envelope;
import io.debezium.data.Envelope.Operation;
import io.debezium.ibmi.db2.journal.retrieve.JdbcFileDecoder;
import io.debezium.ibmi.db2.journal.retrieve.JournalEntryType;
import io.debezium.ibmi.db2.journal.retrieve.JournalProcessedPosition;
import io.debezium.ibmi.db2.journal.retrieve.JournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalState;
import io.debezium.ibmi.db2.journal.retrieve.RetrieveJournal;
import io.debezium.ibmi.db2.journal.retrieve.SchemaCacheIF.TableInfo;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.EntryHeader;
import io.debezium.pipeline.ErrorHandler;
import io.debezium.pipeline.EventDispatcher;
import io.debezium.pipeline.source.spi.ChangeEventSource.ChangeEventSourceContext;
import io.debezium.pipeline.spi.OffsetContext;
import io.debezium.relational.TableId;
import io.debezium.relational.TableSchema;
import io.debezium.util.Clock;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * A file emptied in one operation journals no row delete, only one file-level entry (Popsink/data-plane#7024):
 * an {@code F.CR} outside commitment control, a {@code D.CG} of change type 3 (fast {@code DELETE}) or 8
 * ({@code TRUNCATE}) inside it, as {@code RetrieveJournalClearIT} measures. Each becomes a truncate, kept until
 * its commit like a row change; one that cannot stand for the whole table is not sent.
 */
public class As400StreamingChangeEventSourceTruncateTest {

    private static final String DATABASE = "DTEST";
    private static final String LIBRARY = "LIB1";
    private static final String TABLE = "T1";
    private static final String MEMBER = "T1";
    private static final Instant ENTRY_TIME = Instant.ofEpochSecond(1_700_000_000L);
    private static final BigInteger CYCLE = BigInteger.valueOf(84321);

    /** Runs the streaming loop for exactly one iteration. */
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

    /** @param decoded what the entry decodes to: a row image, or the change type of a {@code D.CG} */
    private record Entry(JournalEntryType type, char code, BigInteger cycle, Object decoded) {
    }

    private static Entry memberCleared() {
        return new Entry(JournalEntryType.MEMBER_CLEARED, 'F', BigInteger.ZERO, null);
    }

    private static Entry fileChange(char changeType, BigInteger cycle) {
        return new Entry(JournalEntryType.FILE_CHANGE, 'D', cycle, changeType);
    }

    private static Entry insert(BigInteger cycle) {
        return new Entry(JournalEntryType.ADD_ROW2, 'R', cycle, new Object[]{ "x" });
    }

    private static Entry commitEntry(JournalEntryType type) {
        return new Entry(type, 'C', CYCLE, null);
    }

    /** what reached the dispatcher, and what the journal consumer threw */
    private record Streamed(List<Operation> dispatched, List<Exception> failures) {
    }

    /** @param skippedOperations Debezium's {@code skipped.operations}: {@code "t"} is its default */
    private static As400ConnectorConfig config(boolean transactionManagement, String skippedOperations) {
        return new As400ConnectorConfig(Configuration.create()
                .with(CommonConnectorConfig.TOPIC_PREFIX, "server1")
                .with(As400ConnectorConfig.DATABASE_NAME, DATABASE)
                .with(As400ConnectorConfig.SCHEMA, LIBRARY)
                .with(As400ConnectorConfig.TABLE_INCLUDE_LIST, LIBRARY + "." + TABLE)
                .with(As400ConnectorConfig.TRANSACTION_MGMT_ENABLED, transactionManagement)
                .with(CommonConnectorConfig.POLL_INTERVAL_MS, 1)
                .with(CommonConnectorConfig.SKIPPED_OPERATIONS, skippedOperations)
                .build());
    }

    private static EntryHeader header(Entry entry) {
        final EntryHeader eheader = mock(EntryHeader.class);
        when(eheader.getJournalEntryType()).thenReturn(entry.type());
        when(eheader.getJournalCode()).thenReturn(entry.code());
        when(eheader.getEntryType()).thenReturn(entry.type().code.substring(2));
        when(eheader.getLibrary()).thenReturn(LIBRARY);
        when(eheader.getFile()).thenReturn(TABLE);
        when(eheader.getMember()).thenReturn(entry.type() == JournalEntryType.FILE_CHANGE ? "" : MEMBER);
        when(eheader.getRelativeRecordNumber()).thenReturn(BigInteger.ZERO);
        when(eheader.getTime()).thenReturn(ENTRY_TIME);
        when(eheader.getCommitCycle()).thenReturn(entry.cycle());
        when(eheader.getSequenceNumber()).thenReturn(BigInteger.TEN);
        return eheader;
    }

    private static As400JdbcConnection jdbcWithMembers(int members) throws SQLException {
        final As400JdbcConnection jdbcConnection = mock(As400JdbcConnection.class);
        when(jdbcConnection.memberCount(LIBRARY, TABLE)).thenReturn(members);
        return jdbcConnection;
    }

    @SuppressWarnings("unchecked")
    private static Streamed stream(boolean transactionManagement, As400JdbcConnection jdbcConnection, Entry... entries) throws Exception {
        return stream(config(transactionManagement, "none"), jdbcConnection, entries);
    }

    @SuppressWarnings("unchecked")
    private static Streamed stream(As400ConnectorConfig config, As400JdbcConnection jdbcConnection, Entry... entries) throws Exception {
        final As400OffsetContext offsetContext = new As400OffsetContext(config,
                new JournalProcessedPosition(BigInteger.ZERO, new JournalReceiver("RECV001", "RCVLIB"), ENTRY_TIME, true));
        final List<Exception> failures = new ArrayList<>();

        final As400RpcConnection dataConnection = mock(As400RpcConnection.class);
        when(dataConnection.getJournalEntries(any(), any(), any(), any())).thenAnswer(invocation -> {
            final BlockingReceiverConsumer consumer = invocation.getArgument(2);
            for (int i = 0; i < entries.length; i++) {
                final RetrieveJournal retrieveJournal = mock(RetrieveJournal.class);
                when(retrieveJournal.decode(any())).thenReturn(entries[i].decoded());
                try {
                    consumer.accept(BigInteger.valueOf(i + 1), retrieveJournal, header(entries[i]));
                }
                catch (final IOException e) {
                    failures.add(e);
                }
            }
            return RetrievalState.Success;
        });

        when(jdbcConnection.getRealDatabaseName()).thenReturn(DATABASE);
        when(jdbcConnection.getLongName(LIBRARY, TABLE)).thenReturn(TABLE);

        final As400DatabaseSchema schema = mock(As400DatabaseSchema.class);
        final JdbcFileDecoder fileDecoder = mock(JdbcFileDecoder.class);
        when(fileDecoder.getRecordFormat(TABLE, LIBRARY)).thenReturn(Optional.of(mock(TableInfo.class)));
        when(schema.getFileDecoder()).thenReturn(fileDecoder);

        final List<Operation> dispatched = new ArrayList<>();
        final EventDispatcher<As400Partition, TableId> dispatcher = mock(EventDispatcher.class);
        doAnswer(invocation -> {
            dispatched.add(((As400ChangeRecordEmitter) invocation.getArgument(2)).getOperation());
            return true;
        }).when(dispatcher).dispatchDataChangeEvent(any(), any(), any());

        final As400StreamingChangeEventSource source = new As400StreamingChangeEventSource(config,
                dataConnection, jdbcConnection, dispatcher, mock(ErrorHandler.class), Clock.SYSTEM, schema, new SnapshotActivity());
        source.execute(new SingleIterationContext(), new As400Partition(config.getLogicalName()), offsetContext);
        return new Streamed(dispatched, failures);
    }

    @Test
    void aClearedMemberIsSentAsATruncateBeforeTheReload() throws Exception {
        final Streamed streamed = stream(false, jdbcWithMembers(1), memberCleared(), insert(BigInteger.ZERO));

        assertThat(streamed.dispatched()).containsExactly(Operation.TRUNCATE, Operation.CREATE);
    }

    @Test
    void aFastDeleteOrATruncateInATransactionIsSentAtItsCommit() throws Exception {
        for (final char changeType : new char[]{ '3', '8' }) {
            final Streamed streamed = stream(true, jdbcWithMembers(1), commitEntry(JournalEntryType.START_COMMIT), fileChange(changeType, CYCLE),
                    insert(CYCLE), commitEntry(JournalEntryType.END_COMMIT));

            assertThat(streamed.dispatched()).as("change type %s", changeType).containsExactly(Operation.TRUNCATE, Operation.CREATE);
        }
    }

    @Test
    void aRolledBackFastDeleteIsNeverSent() throws Exception {
        final Streamed streamed = stream(true, jdbcWithMembers(1), commitEntry(JournalEntryType.START_COMMIT), fileChange('3', CYCLE),
                commitEntry(JournalEntryType.ROLLBACK));

        assertThat(streamed.dispatched()).isEmpty();
    }

    @Test
    void aClearWhoseTransactionBeganBeforeThePositionIsDroppedWithAWarning() throws Exception {
        final Logger logger = (Logger) LoggerFactory.getLogger(As400StreamingChangeEventSource.class);
        final ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            // no START_COMMIT: the task started inside the transaction
            final Streamed streamed = stream(true, jdbcWithMembers(1), fileChange('8', CYCLE), commitEntry(JournalEntryType.END_COMMIT));

            assertThat(streamed.dispatched()).isEmpty();
            assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement()
                    .satisfies(e -> assertThat(e.getFormattedMessage()).contains("TRUNCATE", LIBRARY + "." + TABLE, CYCLE.toString()));
        }
        finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    void withoutTransactionManagementAFileEmptiedInATransactionIsSentInJournalOrder() throws Exception {
        final Streamed streamed = stream(false, jdbcWithMembers(1), fileChange('8', CYCLE), insert(CYCLE));

        assertThat(streamed.dispatched()).containsExactly(Operation.TRUNCATE, Operation.CREATE);
    }

    @Test
    void anyOtherFileChangeIsNoTruncate() throws Exception {
        final Streamed streamed = stream(false, jdbcWithMembers(1), fileChange('1', BigInteger.ZERO), fileChange('9', BigInteger.ZERO));

        assertThat(streamed.dispatched()).isEmpty();
    }

    @Test
    void theClearOfOneMemberAmongSeveralIsNotSent() throws Exception {
        final Streamed streamed = stream(false, jdbcWithMembers(2), memberCleared(), insert(BigInteger.ZERO));

        assertThat(streamed.dispatched()).containsExactly(Operation.CREATE);
        assertThat(streamed.failures()).isEmpty();
    }

    @Test
    void aMemberCountThatFailsIsRetriedNotSkipped() throws Exception {
        final As400JdbcConnection jdbcConnection = mock(As400JdbcConnection.class);
        when(jdbcConnection.memberCount(LIBRARY, TABLE)).thenThrow(new SQLException("SQL0901"));

        final Streamed streamed = stream(false, jdbcConnection, memberCleared());

        assertThat(streamed.dispatched()).isEmpty();
        assertThat(streamed.failures()).singleElement().isInstanceOf(IOException.class)
                .satisfies(e -> assertThat(e.getCause()).hasMessage("SQL0901"));
    }

    @Test
    void aSkippedTruncateIsDroppedWithAWarningBeforeAnyMemberCount() throws Exception {
        final Logger logger = (Logger) LoggerFactory.getLogger(As400StreamingChangeEventSource.class);
        final ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            // a count that fails is retried as a lost connection: a deployment that drops the truncate must never ask for it
            final As400JdbcConnection jdbcConnection = mock(As400JdbcConnection.class);
            when(jdbcConnection.memberCount(LIBRARY, TABLE)).thenThrow(new SQLException("SQL0551"));

            final Streamed streamed = stream(config(false, "t"), jdbcConnection, memberCleared(), insert(BigInteger.ZERO));

            assertThat(streamed.dispatched()).containsExactly(Operation.CREATE);
            assertThat(streamed.failures()).isEmpty();
            verify(jdbcConnection, never()).memberCount(any(), any());
            assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement()
                    .satisfies(e -> assertThat(e.getFormattedMessage()).contains(LIBRARY + "." + TABLE, "skipped.operations", "stay at the destination"));
        }
        finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    void theTruncateIsKeylessAndCarriesNoRow() throws InterruptedException {
        final Schema optional = SchemaBuilder.struct().optional().build();
        final TableSchema tableSchema = mock(TableSchema.class);
        when(tableSchema.id()).thenReturn(new TableId(DATABASE, LIBRARY, TABLE));
        when(tableSchema.getEnvelopeSchema()).thenReturn(Envelope.defineSchema().withName("e").withRecord(optional).withSource(optional).build());
        final List<Object[]> records = new ArrayList<>();

        new As400ChangeRecordEmitter(new As400Partition("server1"), mock(OffsetContext.class), Operation.TRUNCATE, null, null, Clock.SYSTEM,
                config(false, "none")).emitChangeRecords(tableSchema,
                        (partition, schema, operation, key, value, offset, headers) -> records.add(
                                new Object[]{ operation, key, value }));

        assertThat(records).singleElement().satisfies(r -> {
            assertThat(r[0]).isEqualTo(Operation.TRUNCATE);
            assertThat(r[1]).isNull();
            final Struct value = (Struct) r[2];
            assertThat(value.getString(Envelope.FieldName.OPERATION)).isEqualTo("t");
            assertThat(value.get(Envelope.FieldName.BEFORE)).isNull();
            assertThat(value.get(Envelope.FieldName.AFTER)).isNull();
        });
    }
}
