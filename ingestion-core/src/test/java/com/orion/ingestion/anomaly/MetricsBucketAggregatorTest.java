package com.orion.ingestion.anomaly;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MetricsBucketAggregatorTest {
    @Test
    void percentileReturnsBucketUpperBound() {
        long[] bounds = {10, 100, 1000};
        var a = new MetricsBucketAggregator(4);
        a.add("h0", 50); a.add("h1", 40); a.add("h3", 10);   // 100 samples, 10 above the last bound
        assertThat(a.percentile(0.5, bounds)).isEqualTo(10);
        assertThat(a.percentile(0.6, bounds)).isEqualTo(100);
        assertThat(a.percentile(1.0, bounds)).isEqualTo(1001);
    }

    @Test
    void corruptSuffixesAreIgnoredInsteadOfThrowing() {
        var a = new MetricsBucketAggregator(3);
        a.add("", 5);
        a.add("hx", 5);
        a.add("h-1", 5);
        a.add("h99", 5);
        a.add("c", 2);
        assertThat(a.calls).isEqualTo(2);
        assertThat(a.hist).containsExactly(0, 0, 0);
    }
}
