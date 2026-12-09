/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.retrieve.exception.LostJournalException;
import io.debezium.ibmi.db2.journal.retrieve.rnrn0200.DetailedJournalReceiver;

public class ReceiverPagination {
    static final Logger log = LoggerFactory.getLogger(ReceiverPagination.class);

    private final JournalInfoRetrieval journalInfoRetrieval;
    private final JournalInfo journalInfo;
    private final BigInteger maxServerSideEntriesBI;
    private DetailedJournalReceiver cachedEndPosition;
    private List<DetailedJournalReceiver> cachedReceivers = null;
    /** the journal head the last range was resolved against; null before the first one */
    private JournalPosition head;

    ReceiverPagination(JournalInfoRetrieval journalInfoRetrieval, int maxServerSideEntries, JournalInfo journalInfo) {
        this.journalInfoRetrieval = journalInfoRetrieval;
        maxServerSideEntriesBI = BigInteger.valueOf(maxServerSideEntries);
        this.journalInfo = journalInfo;
    }

    Optional<PositionRange> findRange(AS400 as400, JournalProcessedPosition startPosition) throws Exception {
        final Optional<DetailedJournalReceiver> endPositionOpt = journalInfoRetrieval.getDelayedDetailedJournalReceiver(as400, journalInfo);
        if (endPositionOpt.isPresent()) {
            head = JournalPosition.endPosition(endPositionOpt.get());
            return Optional.ofNullable(_findRange(as400, startPosition, endPositionOpt.get()));
        }
        return Optional.empty();
    }

    /**
     * @return whether a range ends at the journal head it was resolved against, rather than short of it at
     *         {@code max.entries} or at the end of an earlier receiver. A continuation of a range keeps its end,
     *         so this holds for it too until the next range is resolved.
     */
    boolean endsAtHead(PositionRange range) {
        return head != null && head.equals(range.end());
    }

    /**
     * Whether everything in the range up to its end is known to be readable, so that a read the server ends
     * without a continuation has seen all of it. True unless the journal caches and the range ends on the
     * receiver the head was resolved on, still attached then: the server returns only the entries the journal
     * cache has written out and answers with a short block, or none, for the rest (issue #103). A range on a
     * receiver detached before the head's is read to its end, as a receiver change writes the cache out
     * (Popsink/data-plane#6400, #6877). Unknown before a first head has been resolved, so not proven then.
     */
    boolean endProven(PositionRange range) {
        if (!journalInfoRetrieval.isCaching(journalInfo)) {
            return true;
        }
        return head != null && !head.receiver().equals(range.end().receiver());
    }

    PositionRange _findRange(AS400 as400, JournalProcessedPosition startPosition, DetailedJournalReceiver endPosition) throws Exception {
        final BigInteger start = startPosition.getOffset();
        final boolean fromBeginning = !startPosition.isOffsetSet() || start.equals(BigInteger.ZERO);

        // read again when the head moves on to another receiver, and when starting over: the cached list would
        // otherwise resume from a receiver that has since been deleted and lose the journal again
        if (cachedReceivers == null || fromBeginning || !endPosition.isSameReceiver(cachedEndPosition)) {
            cachedReceivers = journalInfoRetrieval.getReceivers(as400, journalInfo);
        }
        cachedEndPosition = endPosition;

        if (fromBeginning) {
            DetailedJournalReceiver first = cachedReceivers.get(0);
            startPosition = new JournalProcessedPosition(first.start(), first.info().receiver(), Instant.EPOCH, false);
        }

        List<DetailedJournalReceiver> upToHead = upToHead(cachedReceivers, endPosition);
        if (!isListed(upToHead, startPosition) && !isListed(cachedReceivers, startPosition)) {
            // a position on a receiver the cached list never saw looks just like one no longer in the journal
            // (issue #30): read the list again before concluding
            log.warn("retrying to find end offset");
            cachedReceivers = journalInfoRetrieval.getReceivers(as400, journalInfo);
            upToHead = upToHead(cachedReceivers, endPosition);
            if (!isListed(upToHead, startPosition) && !isListed(cachedReceivers, startPosition)) {
                // our position isn't in the journal's receivers any more, e.g. the receivers were deleted
                throw new LostJournalException("unable to find receiver " + startPosition + " in " + cachedReceivers);
            }
        }
        if (!isListed(upToHead, startPosition)) {
            log.debug("position {} is past the head {}, nothing to read yet", startPosition, endPosition);
            return null;
        }
        log.debug("end {} journals {}", endPosition, upToHead);
        final PositionRange range = findPosition(startPosition, maxServerSideEntriesBI, upToHead).orElseThrow();
        if (journalInfoRetrieval.isCaching(journalInfo) && endPosition.info().receiver().equals(range.end().receiver())) {
            // not cut at max.entries: its end is not proven (endProven), so a read finding none of the captured
            // files' entries in a cut range could not move past it, while entries flushed beyond it wait
            return new PositionRange(range.fromBeginning(), range.start(), JournalPosition.endPosition(endPosition));
        }
        return range;
    }

    /**
     * The receivers a range may cover: those attached before the head's, then the head itself. The list gives the
     * end of the head's receiver, and of any after it, as it was when read: on a caching journal that is live,
     * past the proven head, and a range read there loses the entries still in the journal cache (issue #103,
     * Popsink/data-plane#6400). Ordered by attach time, as the list is, so that a head whose receiver has since
     * been deleted still stops the receivers attached after it.
     */
    static List<DetailedJournalReceiver> upToHead(List<DetailedJournalReceiver> receivers, DetailedJournalReceiver head) {
        final Date headAttached = head.info().attachTime();
        final List<DetailedJournalReceiver> upToHead = new ArrayList<>();
        for (final DetailedJournalReceiver r : receivers) {
            final Date attached = r.info().attachTime();
            if (r.isSameReceiver(head) || (attached != null && headAttached != null && attached.after(headAttached))) {
                break;
            }
            upToHead.add(r);
        }
        upToHead.add(head);
        return upToHead;
    }

    private static boolean isListed(List<DetailedJournalReceiver> receivers, JournalProcessedPosition position) {
        return DetailedJournalReceiver.indexOf(receivers, position.getReceiver()) >= 0;
    }

    /**
     * only valid when startPosition and endJournalPosition are the same receiver and library
     * @param startPosition
     * @param receiver
     * @param maxServerSideEntriesBI
     * @return
     * @throws Exception
     */
    PositionRange paginateInSameReceiver(JournalProcessedPosition startPosition, DetailedJournalReceiver receiver, BigInteger maxServerSideEntriesBI)
            throws Exception {
        if (!startPosition.isSameReceiver(receiver)) {
            throw new Exception(String.format("Error this method is only valid for same receiver start %s, end %s", startPosition, receiver));
        }
        final BigInteger diff = receiver.end().subtract(startPosition.getOffset());
        if (diff.compareTo(maxServerSideEntriesBI) > 0) { // check
            final BigInteger restricted = startPosition.getOffset().add(maxServerSideEntriesBI);
            return new PositionRange(false, startPosition,
                    new JournalPosition(restricted, startPosition.getReceiver()));
        }
        return new PositionRange(false, startPosition,
                new JournalPosition(receiver.end(), startPosition.getReceiver()));
    }

    /**
     * should handle reset offset numbers between subsequent entries in the list
     * @param startPosition
     * @param maxEntries
     * @param receivers
     * @return try and find end position at most offsetFromStart from start using the receiver list
     */
    Optional<PositionRange> findPosition(JournalProcessedPosition startPosition, BigInteger maxEntries,
                                         List<DetailedJournalReceiver> receivers)
            throws Exception {

        for (Iterator<DetailedJournalReceiver> it = receivers.iterator(); it.hasNext();) {
            DetailedJournalReceiver nextReceiver = it.next();
            if (nextReceiver.isSameReceiver(startPosition)) {
                if (startEqualsEndAndProcessed(startPosition, nextReceiver)) {
                    if (it.hasNext()) {
                        nextReceiver = it.next();
                        startPosition.setPosition(new JournalPosition(nextReceiver.start(), nextReceiver.info().receiver()), false);
                        return Optional.of(
                                paginateInSameReceiver(startPosition, nextReceiver, maxEntries));
                    }
                    else {
                        // we're at the end and we've processed everything
                        return Optional.of(
                                paginateInSameReceiver(startPosition, nextReceiver, maxEntries));
                    }
                }
                return Optional.of(
                        paginateInSameReceiver(startPosition, nextReceiver, maxEntries));
            }
        }

        log.error("Current position {} not found in available receivers {}", startPosition, receivers);
        return Optional.empty();
    }

    private boolean startEqualsEndAndProcessed(JournalProcessedPosition start, DetailedJournalReceiver last) {
        return start.processed() && start.getOffset().equals(last.end());
    }

}
