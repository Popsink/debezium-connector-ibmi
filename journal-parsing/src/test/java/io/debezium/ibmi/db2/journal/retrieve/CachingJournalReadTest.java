/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.data.types.As400TextFactory;
import io.debezium.ibmi.db2.journal.retrieve.RetrieveJournal.Block;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeader;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.OffsetStatus;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.DetailedJournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalReceiverInfo;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalStatus;

/**
 * On a caching journal the read proves its own head (Popsink/data-plane#6877): it asks for the range up to the live
 * head, and on the attached receiver the position moves only as far as the server returned, since the server stops
 * where the journal cache still holds entries back and says nothing more (issue #103). A receiver change writes the
 * cache out, so a range on a detached receiver is still read to its end (Popsink/data-plane#6400). No other
 * journal-entry call is made.
 */
@Timeout(10)
class CachingJournalReadTest {
    private static final JournalInfo JOURNAL = new JournalInfo("JRN", "LIB", true);
    private static final JournalReceiver RCV1 = new JournalReceiver("RCV1", "LIB");
    private static final JournalReceiver RCV2 = new JournalReceiver("RCV2", "LIB");
    private static final JournalReceiver BLANK = new JournalReceiver("", "");
    /** the RJNE0200 entry header up to and including its bit flags */
    private static final int ENTRY_LENGTH = 219;
    private static final int FIRST_ENTRY = 64;
    private static final int MAX_ENTRIES = 1000;

    /** what RRCV0100 answers for each receiver, as the server has it now */
    private final Map<JournalReceiver, DetailedJournalReceiver> server = new HashMap<>();
    private final List<PositionRange> ranges = new ArrayList<>();
    private final Deque<Answer> answers = new ArrayDeque<>();
    private JournalReceiver attached = RCV1;
    private JournalInfoRetrieval retrieval;
    private RetrieveJournal retrieveJournal;

    /** what the server returns for the next call: the sequence numbers of the entries, and where to continue if the buffer filled */
    private record Answer(long[] sequences, Long continuation) {
    }

    @BeforeEach
    void setup() throws Exception {
        // a cache wait that would hold the head back a long way if it were applied
        retrieval = spy(new JournalInfoRetrieval(As400TextFactory.forCcsid(37), 30_000L, 0L, 2_000L));
        doAnswer(i -> attached).when(retrieval).getReceiver(any(), any());
        doAnswer(i -> server.get(i.<JournalReceiverInfo> getArgument(1).receiver())).when(retrieval).getReceiverDetails(any(), any());
        doAnswer(i -> server.values().stream().sorted((a, b) -> a.info().attachTime().compareTo(b.info().attachTime())).toList())
                .when(retrieval).getReceivers(any(), any());
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(() -> mock(AS400.class))
                .withTextFactory(As400TextFactory.forCcsid(37)).withJournalInfo(JOURNAL)
                .withMaxServerSideEntries(MAX_ENTRIES).withPrefetch(false).build();
        retrieveJournal = new RetrieveJournal(config, retrieval, (as400, from, range, bufferLength) -> block(range));
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 100, BLANK));
    }

    private static DetailedJournalReceiver receiver(JournalReceiver rcv, long attachedAt, JournalStatus status, long end,
                                                    JournalReceiver next) {
        return new DetailedJournalReceiver(new JournalReceiverInfo(rcv, new Date(attachedAt), status, Optional.empty()),
                BigInteger.ONE, BigInteger.valueOf(end), Optional.of(next), 1000, end);
    }

    private static JournalProcessedPosition position(JournalReceiver rcv, long offset, boolean processed) {
        return new JournalProcessedPosition(BigInteger.valueOf(offset), rcv, Instant.EPOCH, processed);
    }

    private void returns(long... sequences) {
        answers.add(new Answer(sequences, null));
    }

    private void fillsTheBuffer(long continuation, long... sequences) {
        answers.add(new Answer(sequences, continuation));
    }

    /** entries chained as the server lays them out, no receiver named in them; CPF7062 when there are none */
    private Block block(PositionRange range) {
        ranges.add(range);
        final Answer answer = answers.remove();
        final JournalProcessedPosition end = new JournalProcessedPosition(range.end(), Instant.EPOCH, true);
        final int count = answer.sequences().length;
        if (count == 0) {
            return new Block(new byte[0], new FirstHeader(0, 0, 0, OffsetStatus.NO_DATA, end), end, range, "job");
        }
        final byte[] data = new byte[FIRST_ENTRY + count * ENTRY_LENGTH];
        for (int i = 0; i < count; i++) {
            final int at = FIRST_ENTRY + i * ENTRY_LENGTH;
            final ByteBuffer entry = ByteBuffer.wrap(data, at, ENTRY_LENGTH).slice();
            entry.putInt(0, i + 1 < count ? ENTRY_LENGTH : 0);
            entry.putLong(24, answer.sequences()[i]);
            // journal code, entry type, names: EBCDIC 'A'
            Arrays.fill(data, at + 82, at + 218, (byte) 0xC1);
        }
        final FirstHeader header = answer.continuation() == null
                ? new FirstHeader(data.length, FIRST_ENTRY, count, OffsetStatus.DATA, end)
                : new FirstHeader(data.length, FIRST_ENTRY, count, OffsetStatus.MORE_DATA_NEW_OFFSET,
                        position(RCV1, answer.continuation(), false));
        return new Block(data, header, end, range, "job");
    }

    /** reads the block through, as the streaming loop does, and returns where it leaves the position */
    private JournalProcessedPosition poll(JournalProcessedPosition from) throws Exception {
        final RetrievalState state = retrieveJournal.retrieveJournal(from);
        if (state.hasData()) {
            while (retrieveJournal.nextEntry()) {
                // dispatched
            }
        }
        return retrieveJournal.getPosition();
    }

    @Test
    void aPollWhereTheHeadMovedMakesOneJournalEntryCallUpToTheLiveHead() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 500, BLANK));
        returns(150, 210);

        poll(position(RCV1, 100, true));

        assertEquals(new JournalPosition(BigInteger.valueOf(500), RCV1), ranges.get(0).end(), "not held back by the cache wait");
        assertEquals(1, ranges.size());
    }

    @Test
    void aShortBlockMovesThePositionToTheLastEntryReturnedNotToTheRangeEnd() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 500, BLANK));
        returns(150, 210);

        final JournalProcessedPosition after = poll(position(RCV1, 100, true));

        // 211..500 may still be in the journal cache: committing 500 is the loss of issue #103
        assertEquals(position(RCV1, 210, true), after);
        assertTrue(retrieveJournal.reachedHead(), "a block that ends short of the buffer reached the readable head");
    }

    @Test
    void theNextReadStartsAtTheLastEntryReturnedAndGetsTheRestOnceWrittenOut() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 500, BLANK));
        returns(150, 210);
        final JournalProcessedPosition after = poll(position(RCV1, 100, true));
        ranges.clear();

        // the cache writes out 211..500 before the next poll; the live head has not moved
        returns(210, 300, 500);
        final JournalProcessedPosition next = poll(after);

        assertEquals(position(RCV1, 210, true), ranges.get(0).start(), "from the last entry returned");
        assertEquals(position(RCV1, 500, true), next, "the entry read already is skipped, the rest is read");
    }

    @Test
    void nothingReturnedOnTheAttachedReceiverLeavesThePositionWhereItWas() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 500, BLANK));
        returns();

        assertEquals(position(RCV1, 100, true), poll(position(RCV1, 100, true)));
        assertTrue(retrieveJournal.reachedHead());
    }

    /**
     * A blank position ({@code journal.unavailable.position.recovery=earliest}) on a journal whose only receiver is the
     * attached one: anchored at its first entry, or every poll would read the whole receiver again from the beginning.
     */
    @Test
    void aBlankPositionIsAnchoredAtTheFirstEntryWhenNothingIsReturned() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 500, BLANK));
        returns();

        final JournalProcessedPosition anchored = poll(new JournalProcessedPosition());
        assertEquals(position(RCV1, 1, false), anchored);

        returns();
        assertEquals(position(RCV1, 1, false), poll(anchored));
        assertFalse(ranges.get(1).fromBeginning());
    }

    @Test
    void aFullBufferMovesThePositionToTheContinuation() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 500, BLANK));
        fillsTheBuffer(300, 150, 210);

        assertEquals(position(RCV1, 300, false), poll(position(RCV1, 100, true)));
        assertFalse(retrieveJournal.reachedHead());
    }

    /**
     * A range cut at {@code max.entries} on the attached receiver could only move as far as the captured files'
     * last entry in it: with none, it would stay there while their next entries, written out past the cut, wait.
     */
    @Test
    void aRangeOnTheAttachedReceiverIsNotCutAtMaxEntries() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 100 + 5 * MAX_ENTRIES, BLANK));
        returns(4_000);

        assertEquals(position(RCV1, 4_000, true), poll(position(RCV1, 100, true)));
        assertEquals(new JournalPosition(BigInteger.valueOf(100 + 5 * MAX_ENTRIES), RCV1), ranges.get(0).end());
    }

    /**
     * The captured files are quiet while other files write and the receiver changes. The change writes the cache
     * out, so the detached receiver is read to its end and the position follows the head onto the attached one,
     * instead of staying pinned on the detached one (Popsink/data-plane#6400).
     */
    @Test
    void aReceiverChangeMovesThePositionOnWhileTheCapturedFilesAreQuiet() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 500, BLANK));
        returns();
        assertEquals(position(RCV1, 100, true), poll(position(RCV1, 100, true)));

        // CHGJRN JRNRCV(*GEN) after more entries of other files
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.OnlineSavedDetached, 900, RCV2));
        server.put(RCV2, receiver(RCV2, 2, JournalStatus.Attached, 40, BLANK));
        attached = RCV2;
        ranges.clear();
        returns();
        final JournalProcessedPosition endOfDetached = poll(position(RCV1, 100, true));
        assertEquals(new JournalPosition(BigInteger.valueOf(900), RCV1), ranges.get(0).end());
        assertEquals(position(RCV1, 900, true), endOfDetached, "a detached receiver is readable to its end");
        assertFalse(retrieveJournal.reachedHead(), "the attached receiver is read next, without waiting");

        returns();
        final JournalProcessedPosition onAttached = poll(endOfDetached);
        assertEquals(RCV2, onAttached.getReceiver(), "the position follows the head onto the attached receiver");
        assertEquals(new JournalPosition(BigInteger.valueOf(40), RCV2), ranges.get(1).end());
    }

    @Test
    void aShortBlockOnADetachedReceiverMovesToItsEnd() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.OnlineSavedDetached, 900, RCV2));
        server.put(RCV2, receiver(RCV2, 2, JournalStatus.Attached, 40, BLANK));
        attached = RCV2;
        returns(150);

        assertEquals(position(RCV1, 900, true), poll(position(RCV1, 100, true)));
    }
}
