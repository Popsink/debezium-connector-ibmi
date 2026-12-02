/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400.metrics;

import java.math.BigInteger;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import io.debezium.connector.base.ChangeEventQueueMetrics;
import io.debezium.connector.common.CdcSourceTaskContext;
import io.debezium.connector.db2as400.As400Partition;
import io.debezium.connector.db2as400.SanitisedValues;
import io.debezium.pipeline.metrics.CapturedTablesSupplier;
import io.debezium.pipeline.metrics.DefaultStreamingChangeEventSourceMetrics;
import io.debezium.pipeline.source.spi.EventMetadataProvider;

public class As400StreamingChangeEventSourceMetrics extends DefaultStreamingChangeEventSourceMetrics<As400Partition> implements As400ChangeEventSourceMetricsMXBean {
    private final AtomicLong journalBehind = new AtomicLong();
    private final AtomicLong journalOffset = new AtomicLong();
    private final AtomicLong lastProcessedMs = new AtomicLong();
    private final AtomicInteger journalBehindGrowthSamples = new AtomicInteger();
    private final AtomicLong journalProductionRate = new AtomicLong();
    private final AtomicLong journalReadRate = new AtomicLong();
    private final AtomicLong journalClosingRate = new AtomicLong();
    private final SanitisedValues sanitisedValues;

    public <T extends CdcSourceTaskContext> As400StreamingChangeEventSourceMetrics(T taskContext, ChangeEventQueueMetrics changeEventQueueMetrics,
                                                                                   EventMetadataProvider metadataProvider,
                                                                                   CapturedTablesSupplier capturedTablesSupplier,
                                                                                   SanitisedValues sanitisedValues) {
        super(taskContext, changeEventQueueMetrics, metadataProvider, capturedTablesSupplier);
        this.sanitisedValues = sanitisedValues;
    }

    @Override
    public long getJournalBehind() {
        return journalBehind.get();
    }

    public void setJournalBehind(BigInteger behind) {
        this.journalBehind.lazySet(behind.longValue());
    }

    @Override
    public long getJournalOffset() {
        return journalOffset.get();
    }

    public void setJournalOffset(BigInteger offset) {
        this.journalOffset.lazySet(offset.longValue());
    }

    @Override
    public long getLastProcessedMs() {
        return lastProcessedMs.get();
    }

    public void setLastProcessedMs(long lastProccessedMs) {
        this.lastProcessedMs.lazySet(lastProccessedMs);
    }

    @Override
    public int getJournalBehindGrowthSamples() {
        return journalBehindGrowthSamples.get();
    }

    public void setJournalBehindGrowthSamples(int samples) {
        this.journalBehindGrowthSamples.lazySet(samples);
    }

    @Override
    public long getJournalProductionRate() {
        return journalProductionRate.get();
    }

    public void setJournalProductionRate(long entriesPerSecond) {
        this.journalProductionRate.lazySet(entriesPerSecond);
    }

    @Override
    public long getJournalReadRate() {
        return journalReadRate.get();
    }

    public void setJournalReadRate(long entriesPerSecond) {
        this.journalReadRate.lazySet(entriesPerSecond);
    }

    @Override
    public long getJournalClosingRate() {
        return journalClosingRate.get();
    }

    public void setJournalClosingRate(long entriesPerSecond) {
        this.journalClosingRate.lazySet(entriesPerSecond);
    }

    @Override
    public long getSanitisedValues() {
        return sanitisedValues.total();
    }

    @Override
    public Map<String, Long> getSanitisedValuesByColumn() {
        return sanitisedValues.byColumn();
    }
}
