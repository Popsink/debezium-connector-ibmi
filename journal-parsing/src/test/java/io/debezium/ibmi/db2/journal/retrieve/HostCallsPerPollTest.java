/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;

import java.math.BigInteger;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.data.types.As400TextFactory;
import io.debezium.ibmi.db2.journal.retrieve.RetrieveJournalPrefetchTest.FakeFetcher;
import io.debezium.ibmi.db2.journal.retrieve.exception.JournalReceiverNotFoundException;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.FirstHeader;
import io.debezium.ibmi.db2.journal.retrieve.rjne0200.OffsetStatus;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.DetailedJournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalReceiverInfo;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalStatus;

/**
 * The host calls one poll makes on a journal that does not cache, read with no delay as data-plane does:
 * {@code RRCV0100} alone while the journal is quiet, {@code RJRN0200} on top once the head moved, then the
 * read ({@code RJNE0200}). It used to be {@code RJRN0200} and {@code RRCV0100} every poll, each call preceded
 * by a ping (Popsink/data-plane#6875).
 */
@Timeout(10)
class HostCallsPerPollTest {
    private static final JournalInfo JOURNAL = new JournalInfo("JRN", "LIB", false);
    private static final JournalReceiver RCV1 = new JournalReceiver("RCV1", "LIB");
    private static final JournalReceiver RCV2 = new JournalReceiver("RCV2", "LIB");
    private static final JournalReceiver BLANK = new JournalReceiver("", "");

    private final FakeFetcher fetcher = new FakeFetcher();
    /** what RRCV0100 answers for each receiver, as the server has it now */
    private final Map<JournalReceiver, DetailedJournalReceiver> server = new HashMap<>();
    private JournalReceiver attached = RCV1;
    private JournalInfoRetrieval retrieval;
    private RetrieveJournal retrieveJournal;

    @BeforeEach
    void setup() throws Exception {
        retrieval = spy(new JournalInfoRetrieval(As400TextFactory.forCcsid(37), 30_000L, 0L, 2_000L));
        // RJRN0200, the attached receiver (and the caching flag)
        doAnswer(i -> attached).when(retrieval).getReceiver(any(), any());
        // RRCV0100, one receiver
        doAnswer(i -> rrcv(i.<JournalReceiverInfo> getArgument(1).receiver())).when(retrieval).getReceiverDetails(any(), any());
        // RJRN0200 with the receiver directory, then RRCV0100 for each receiver it lists
        doAnswer(i -> server.values().stream().sorted((a, b) -> a.info().attachTime().compareTo(b.info().attachTime())).toList())
                .when(retrieval).getReceivers(any(), any());
        final RetrieveConfig config = new RetrieveConfigBuilder().withAs400(() -> mock(AS400.class)).withJournalInfo(JOURNAL)
                .withMaxServerSideEntries(1000).build();
        retrieveJournal = new RetrieveJournal(config, retrieval, fetcher);

        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 100, BLANK));
        fetcher.answer(nothing());
        retrieveJournal.retrieveJournal(position(RCV1, 1, false));
        clearInvocations(retrieval);
        fetcher.ranges.clear();
    }

    private DetailedJournalReceiver rrcv(JournalReceiver receiver) throws Exception {
        final DetailedJournalReceiver r = server.get(receiver);
        if (r == null) {
            throw new JournalReceiverNotFoundException("CPF9801 receiver " + receiver + " not found", "CPF9801");
        }
        return r;
    }

    private static DetailedJournalReceiver receiver(JournalReceiver rcv, long attachedAt, JournalStatus status, long end,
                                                    JournalReceiver next) {
        return new DetailedJournalReceiver(new JournalReceiverInfo(rcv, new Date(attachedAt), status, Optional.empty()),
                BigInteger.ONE, BigInteger.valueOf(end), Optional.of(next), 1000, end);
    }

    private static JournalProcessedPosition position(JournalReceiver rcv, long offset, boolean processed) {
        return new JournalProcessedPosition(BigInteger.valueOf(offset), rcv, Instant.EPOCH, processed);
    }

    private static FirstHeader nothing() {
        return new FirstHeader(0, 0, 0, OffsetStatus.NO_DATA, position(RCV1, 0, true));
    }

    /** the host calls of the poll just made, by API */
    private Map<String, Long> calls() {
        final Map<String, Long> calls = new HashMap<>();
        mockingDetails(retrieval).getInvocations().forEach(i -> {
            switch (i.getMethod().getName()) {
                case "getReceiver" -> calls.merge("RJRN0200", 1L, Long::sum);
                case "getReceiverDetails" -> calls.merge("RRCV0100", 1L, Long::sum);
                case "getReceivers" -> calls.merge("RJRN0200 directory", 1L, Long::sum);
                default -> {
                }
            }
        });
        if (!fetcher.ranges.isEmpty()) {
            calls.put("RJNE0200", (long) fetcher.ranges.size());
        }
        clearInvocations(retrieval);
        fetcher.ranges.clear();
        return calls;
    }

    @Test
    void aQuietJournalCostsOneCall() throws Exception {
        assertEquals(RetrievalState.NotCalled, retrieveJournal.retrieveJournal(position(RCV1, 100, true)));
        assertEquals(Map.of("RRCV0100", 1L), calls());

        retrieveJournal.retrieveJournal(position(RCV1, 100, true));
        assertEquals(Map.of("RRCV0100", 1L), calls(), "and so does every quiet poll after it");
    }

    @Test
    void aHeadThatMovedCostsThreeCalls() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 110, BLANK));
        fetcher.answer(nothing());

        retrieveJournal.retrieveJournal(position(RCV1, 100, true));

        // RJRN0200 again so that a CHGJRN JRNCACHE, which writes an entry, is followed (issue #103)
        assertEquals(Map.of("RRCV0100", 1L, "RJRN0200", 1L, "RJNE0200", 1L), calls());
    }

    @Test
    void theRangeEndsAtTheHeadJustRead() throws Exception {
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.Attached, 110, BLANK));
        fetcher.answer(nothing());

        retrieveJournal.retrieveJournal(position(RCV1, 100, true));

        assertEquals(new JournalPosition(BigInteger.valueOf(110), RCV1), fetcher.ranges.get(0).end());
    }

    @Test
    void aReceiverRollIsPickedUpByThePollThatFollowsIt() throws Exception {
        // CHGJRN JRNRCV(*GEN) after five more entries on RCV1
        server.put(RCV1, receiver(RCV1, 1, JournalStatus.OnlineSavedDetached, 105, RCV2));
        server.put(RCV2, receiver(RCV2, 2, JournalStatus.Attached, 3, BLANK));
        attached = RCV2;
        fetcher.answer(nothing());

        retrieveJournal.retrieveJournal(position(RCV1, 100, true));

        assertEquals(new JournalPosition(BigInteger.valueOf(105), RCV1), fetcher.ranges.get(0).end(),
                "the tail of the detached receiver is read first, so no entry is lost");
        assertEquals(Map.of("RRCV0100", 2L, "RJRN0200", 1L, "RJRN0200 directory", 1L, "RJNE0200", 1L), calls());

        // the new receiver is the one remembered
        retrieveJournal.retrieveJournal(position(RCV2, 3, true));
        assertEquals(Map.of("RRCV0100", 1L), calls());
    }

    @Test
    void aRememberedReceiverThatIsGoneIsLookedUpAgain() throws Exception {
        server.remove(RCV1);
        server.put(RCV2, receiver(RCV2, 2, JournalStatus.Attached, 3, BLANK));
        attached = RCV2;

        final DetailedJournalReceiver head = retrieval.getCurrentDetailedJournalReceiver(mock(AS400.class), JOURNAL);

        assertTrue(head.isSameReceiver(server.get(RCV2)));
        assertEquals(Map.of("RRCV0100", 2L, "RJRN0200", 1L), calls());
    }

    @Test
    void aFailureToReadTheRememberedReceiverIsNotTakenForARoll() throws Exception {
        doThrow(new Exception("CPF3CF1")).when(retrieval).getReceiverDetails(any(), any());

        final Exception e = assertThrows(Exception.class, () -> retrieval.getCurrentDetailedJournalReceiver(mock(AS400.class), JOURNAL));
        assertEquals("CPF3CF1", e.getMessage(), "a transient failure surfaces, it is not answered by looking the receiver up again");
    }
}
