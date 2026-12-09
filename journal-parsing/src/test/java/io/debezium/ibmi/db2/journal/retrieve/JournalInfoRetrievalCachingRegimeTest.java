/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import java.math.BigInteger;
import java.util.Date;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.data.types.As400TextFactory;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.DetailedJournalReceiver;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalReceiverInfo;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.JournalStatus;

/**
 * A caching journal is read up to its live head, with neither the cache wait nor the additional delay: the read
 * proves how far it is readable (Popsink/data-plane#6877). A journal that does not cache is read on the timer. The
 * regime follows the caching flag read while running, from the next range resolved on (issue #103).
 */
@ExtendWith(MockitoExtension.class)
class JournalInfoRetrievalCachingRegimeTest {
    @Mock
    AS400 as400;
    private final JournalInfo caching = new JournalInfo("JRN", "LIB", true);
    private final JournalInfo startedPlain = new JournalInfo("JRN", "LIB", false);
    private final JournalReceiver receiver = new JournalReceiver("RCV1", "LIB");
    private JournalInfoRetrieval retrieval;

    @BeforeEach
    void setup() {
        // a cache wait and an additional delay that would hold the head back a long way if they were applied
        retrieval = spy(new JournalInfoRetrieval(As400TextFactory.forCcsid(37), 30_000L, 5_000L, 250L));
    }

    private DetailedJournalReceiver head(long end) {
        return new DetailedJournalReceiver(new JournalReceiverInfo(receiver, new Date(), JournalStatus.Attached, Optional.of(1)),
                BigInteger.ONE, BigInteger.valueOf(end), Optional.empty(), 1000, end);
    }

    private void live(JournalInfo journal, DetailedJournalReceiver head) throws Exception {
        doReturn(head).when(retrieval).getCurrentDetailedJournalReceiver(as400, journal);
    }

    @Test
    void aCachingJournalIsReadUpToItsLiveHeadWithNoDelay() throws Exception {
        final DetailedJournalReceiver live = head(100);
        live(caching, live);

        assertEquals(Optional.of(live), retrieval.getDelayedDetailedJournalReceiver(as400, caching));
        assertTrue(retrieval.isCaching(caching));
    }

    @Test
    void aJournalThatDoesNotCacheIsReadOnTheTimer() throws Exception {
        live(startedPlain, head(100));

        assertTrue(retrieval.getDelayedDetailedJournalReceiver(as400, startedPlain).isEmpty(), "nothing old enough yet");
        assertFalse(retrieval.isCaching(startedPlain));
        assertEquals(5_000L, retrieval.headDelayMs(startedPlain));
    }

    @Test
    void aJournalSwitchedToCachingWhileRunningIsReadUpToItsLiveHead() throws Exception {
        live(startedPlain, head(100));
        retrieval.getDelayedDetailedJournalReceiver(as400, startedPlain);

        // CHGJRN JRNCACHE(*YES) while running: the flag read with the next poll's receiver switches the regime
        retrieval.observeCaching(startedPlain, true);
        final DetailedJournalReceiver live = head(120);
        live(startedPlain, live);

        assertEquals(Optional.of(live), retrieval.getDelayedDetailedJournalReceiver(as400, startedPlain));
        assertTrue(retrieval.isCaching(startedPlain));
        assertEquals(35_000L, retrieval.headDelayMs(startedPlain));
    }

    @Test
    void aFlagReadBetweenTwoRangesOnlyTakesEffectWithTheNextRange() throws Exception {
        live(startedPlain, head(100));
        retrieval.getDelayedDetailedJournalReceiver(as400, startedPlain);

        // e.g. read by getCurrentPosition for the diagnostics while the range resolved on the timer is read
        retrieval.observeCaching(startedPlain, true);
        assertFalse(retrieval.isCaching(startedPlain), "the range in progress keeps the regime it was resolved with");
        assertEquals(5_000L, retrieval.headDelayMs(startedPlain));
    }

    @Test
    void aJournalThatStopsCachingWhileRunningGoesBackToTheTimer() throws Exception {
        live(caching, head(100));
        retrieval.getDelayedDetailedJournalReceiver(as400, caching);

        retrieval.observeCaching(caching, false);
        live(caching, head(120));
        // the timer starts again from now, so nothing is old enough yet
        assertTrue(retrieval.getDelayedDetailedJournalReceiver(as400, caching).isEmpty());
        assertFalse(retrieval.isCaching(caching));
        assertEquals(5_000L, retrieval.headDelayMs(caching));
    }
}
