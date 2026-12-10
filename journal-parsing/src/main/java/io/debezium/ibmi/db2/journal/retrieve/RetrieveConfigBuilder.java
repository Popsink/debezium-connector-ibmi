/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400;

import io.debezium.ibmi.db2.journal.data.types.As400TextFactory;
import io.debezium.ibmi.db2.journal.retrieve.RetrievalCriteria.JournalCode;

public class RetrieveConfigBuilder {

    private static final Logger log = LoggerFactory.getLogger(RetrieveConfigBuilder.class);

    private Connect<AS400, IOException> as400;
    private As400TextFactory textFactory = As400TextFactory.localeDefault();
    private JournalInfo journalInfo;
    private File dumpFolder;
    private int journalBufferSize = ParameterListBuilder.DEFAULT_JOURNAL_BUFFER_SIZE;
    private JournalCode[] filterCodes = new JournalCode[]{};
    private List<FileFilter> includeFiles = Collections.<FileFilter> emptyList();
    private int maxServerSideEntries = RetrieveConfig.DEFAULT_MAX_SERVER_SIDE_ENTRIES;
    private long pointerHandleThreshold = PointerHandles.DEFAULT_THRESHOLD;
    private boolean filtering;
    private boolean prefetch = true;
    private boolean transactions;
    private int readConnections = 1;
    private int initialReadConnections = 1;
    private int catchUpBacklogBuffers = RetrieveConfig.DEFAULT_CATCH_UP_BACKLOG_BUFFERS;
    private Connect<AS400, IOException> connectionOpener;

    public RetrieveConfigBuilder() {
    }

    public RetrieveConfigBuilder withAs400(Connect<AS400, IOException> as400) {
        this.as400 = as400;
        return this;
    }

    /**
     * Pins character conversion to the remote system's CCSID; without it jt400 guesses one from the
     * local default locale.
     */
    public RetrieveConfigBuilder withTextFactory(As400TextFactory textFactory) {
        this.textFactory = textFactory;
        return this;
    }

    public RetrieveConfigBuilder withJournalInfo(JournalInfo journalInfo) {
        this.journalInfo = journalInfo;
        return this;
    }

    public RetrieveConfigBuilder withDumpFolder(String dumpFolder) {
        if (dumpFolder != null && !dumpFolder.isBlank()) {
            final File f = new File(dumpFolder);
            if (f.exists()) {
                this.dumpFolder = f;
                return this;
            }
            else {
                log.error("ignoring dump folder {} as it doesn't exist", dumpFolder);
            }
        }
        return this;
    }

    public RetrieveConfigBuilder withJournalBufferSize(int journalBufferSize) {
        this.journalBufferSize = journalBufferSize;
        return this;
    }

    public RetrieveConfigBuilder withFilterCodes(JournalCode[] filterCodes) {
        if (filterCodes == null) {
            this.filterCodes = new JournalCode[]{};
        }
        else {
            this.filterCodes = filterCodes;
        }
        return this;
    }

    public RetrieveConfigBuilder withServerFiltering(boolean filtering) {
        this.filtering = filtering;
        return this;
    }

    public RetrieveConfigBuilder withIncludeFiles(List<FileFilter> includeFiles) {
        if (includeFiles != null) {
            if (includeFiles.size() <= 300) {
                this.includeFiles = includeFiles;
            }
            else {
                log.error("ignoring filter list as too many files included {} limit 300", includeFiles.size());
                this.includeFiles = Collections.<FileFilter> emptyList();
            }
        }
        else {
            this.includeFiles = Collections.<FileFilter> emptyList();
        }

        return this;
    }

    /** How many pointer handles may accumulate before the connection is replaced to free them. */
    public RetrieveConfigBuilder withPointerHandleThreshold(Long pointerHandleThreshold) {
        if (pointerHandleThreshold != null && pointerHandleThreshold.longValue() > 0) {
            this.pointerHandleThreshold = pointerHandleThreshold.longValue();
        }
        return this;
    }

    public RetrieveConfigBuilder withMaxServerSideEntries(Integer maxServerSideEntries) {
        if (maxServerSideEntries != null) {
            this.maxServerSideEntries = maxServerSideEntries.intValue();
        }
        return this;
    }

    /**
     * Whether to fetch the next block of the journal while the current one is being read - see
     * {@link RetrieveJournal}. On by default; off falls back to one retrieve at a time.
     */
    public RetrieveConfigBuilder withPrefetch(boolean prefetch) {
        this.prefetch = prefetch;
        return this;
    }

    /**
     * Whether the source buffers transactions ({@code transaction.management}): a file-filtered read then still
     * keeps every commit entry, which belongs to no file, and the head probe stays unfiltered - see {@link RetrieveJournal}.
     */
    public RetrieveConfigBuilder withTransactions(boolean transactions) {
        this.transactions = transactions;
        return this;
    }

    /**
     * The most connections a catch-up reads the journal on at once, the main one included, each with a call in flight
     * on a sub-range of its own (Popsink/data-plane#6878). The connections past the first are opened with
     * {@code connectionOpener}, which must open a new one each time it is asked. One, or no opener, keeps every read on
     * the main connection.
     */
    public RetrieveConfigBuilder withReadConnections(int readConnections, Connect<AS400, IOException> connectionOpener) {
        this.readConnections = Math.max(1, readConnections);
        this.connectionOpener = connectionOpener;
        return this;
    }

    /** How many read connections, the main one included, are opened at start, ahead of a catch-up; see {@link ReadConnections#warmUp}. */
    public RetrieveConfigBuilder withInitialReadConnections(int initialReadConnections) {
        this.initialReadConnections = Math.max(1, initialReadConnections);
        return this;
    }

    /**
     * How many buffers a catch-up must have left in its range before it reads on a second connection, and on each
     * further one: below it, one call reads the rest of the range, as with a single connection.
     */
    public RetrieveConfigBuilder withCatchUpBacklogBuffers(int catchUpBacklogBuffers) {
        this.catchUpBacklogBuffers = Math.max(1, catchUpBacklogBuffers);
        return this;
    }

    public RetrieveConfig build() {
        return new RetrieveConfig(as400, textFactory, journalInfo, journalBufferSize, filtering, filterCodes, includeFiles, maxServerSideEntries, dumpFolder,
                pointerHandleThreshold, prefetch, transactions, readConnections, initialReadConnections, catchUpBacklogBuffers, connectionOpener);
    }
}
