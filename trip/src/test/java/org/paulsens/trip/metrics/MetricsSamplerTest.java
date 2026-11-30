package org.paulsens.trip.metrics;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Map;
import org.paulsens.trip.util.LogCapture;
import org.testng.annotations.Test;
import software.amazon.awssdk.http.HttpMetric;
import software.amazon.awssdk.metrics.MetricCollection;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/** One minute's records from the meters, a metric with nothing behind it left out, and the catalog's lookups. */
public class MetricsSamplerTest {

    @Test
    public void aMinuteHoldsEveryMetricThatHasNumbers() {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new JvmMemoryMetrics().bindTo(registry);
        Timer.builder("jvm.gc.pause").register(registry).record(Duration.ofMillis(8));
        final PoolMetricPublisher pool = new PoolMetricPublisher();
        final MetricsSampler sampler = new MetricsSampler(pool);

        final Map<String, Map<String, Number>> minute = sampler.sample(registry);
        assertFalse(minute.containsKey("ddb.pool"), "no DynamoDB client (local mode): no pool record, not zeros");
        assertTrue(minute.get("jvm.heap").get("used").doubleValue() > 0);
        assertTrue(minute.get("jvm.heap").get("max").doubleValue() >= minute.get("jvm.heap").get("used")
                .doubleValue());
        assertEquals(minute.get("jvm.gc").get("pauses"), 1L);
        assertEquals(minute.get("http.requests").get("count"), 0L, "no request timer in this registry");

        assertFalse(sampler.sample(new SimpleMeterRegistry()).containsKey("jvm.heap"), "no heap meters, no record");
    }

    /**
     * The first publish after start peeks at the current minute; the regular publish at its end must still see the
     * minute's peaks, or the startup burst would vanish from the minute's final record.
     */
    @Test
    public void aPeekLeavesTheMinutesPeaksForTheMinutesEnd() {
        final PoolMetricPublisher pool = new PoolMetricPublisher();
        pool.publish(PoolMetricPublisherTest.call(9, 2));
        final MetricsSampler sampler = new MetricsSampler(pool);
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        assertEquals(sampler.peek(registry).get("ddb.pool").get("max"), 9L);
        final Map<String, Number> ended = sampler.sample(registry).get("ddb.pool");
        assertEquals(ended.get("max"), 9L, "still there after the peek");
        assertEquals(ended.get("pending"), 2L);
        assertEquals(ended.get("calls"), 1L);
        assertEquals(sampler.sample(registry).get("ddb.pool").get("max"), 0L, "the next minute starts over");
    }

    /** A pool report the publisher could not read shows in the log: the first minute, then at most hourly. */
    @Test
    public void unreadPoolReportsAreLoggedTheFirstMinuteAndThenHourly() {
        final PoolMetricPublisher pool = new PoolMetricPublisher();
        final MetricCollection broken = mock(MetricCollection.class);
        when(broken.metricValues(HttpMetric.LEASED_CONCURRENCY)).thenThrow(new IllegalStateException("new SDK"));
        final MetricsSampler sampler = new MetricsSampler(pool);
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (LogCapture logged = LogCapture.of(MetricsSampler.class)) {
            sampler.sample(registry);
            assertEquals(logged.lines().size(), 0, "no failures, nothing to say");
            pool.publish(broken);
            sampler.sample(registry);
            assertEquals(logged.lines().size(), 1, "the first minute with a failure");
            assertTrue(logged.lines().get(0).message().contains("new SDK"), "says why");
            for (int minute = 1; minute < ValkeyMeterRegistry.LOG_EVERY; minute++) {
                pool.publish(broken);
                sampler.sample(registry);
            }
            assertEquals(logged.lines().size(), 1, "quiet for the rest of the hour");
            pool.publish(broken);
            sampler.sample(registry);
            assertEquals(logged.lines().size(), 2, "an hour on, still failing");
        }
    }

    @Test
    public void theCatalogNamesItsMetricsAndFields() {
        assertEquals(MetricCatalog.metric("ddb.pool").orElseThrow(), MetricCatalog.DDB_POOL);
        assertTrue(MetricCatalog.metric("nope").isEmpty());
        assertEquals(MetricCatalog.DDB_POOL.field("max").orElseThrow().limit(), "limit");
        assertTrue(MetricCatalog.HTTP_REQUESTS.field("count").orElseThrow().isCount());
        assertFalse(MetricCatalog.HTTP_REQUESTS.field("maxMs").orElseThrow().isCount());
        assertTrue(MetricCatalog.JVM_GC.field("nope").isEmpty());
        final MinuteMax peak = new MinuteMax();
        peak.record(3);
        peak.record(1);
        assertEquals(peak.drain(), 3L);
        assertEquals(peak.drain(), 0L);
    }
}
