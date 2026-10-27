package com.orion.ingestion.anomaly;

public final class MetricsBucketAggregator {
    public long calls;
    public long errors;
    public final long[] hist;

    public MetricsBucketAggregator(int n) {
        this.hist = new long[n];
    }

    public void add(String suffix, long v) {
        if (suffix == null || suffix.isEmpty()) return;
        switch (suffix.charAt(0)) {
            case 'c' -> calls += v;
            case 'e' -> errors += v;
            case 'h' -> {
                int i;
                try {
                    i = Integer.parseInt(suffix.substring(1));
                } catch (NumberFormatException e) {
                    return;
                }
                if (i >= 0 && i < hist.length) hist[i] += v;
            }
            default -> { }
        }
    }

    public long percentile(double q, long[] bounds) {
        long total = 0;
        for (long h : hist) total += h;
        if (total == 0 || bounds.length == 0) return 0;
        long rank = (long) Math.ceil(q * total), cum = 0;
        for (int i = 0; i < hist.length; i++) {
            cum += hist[i];
            if (cum >= rank) return i < bounds.length ? bounds[i] : bounds[bounds.length - 1] + 1;
        }
        return 0;
    }

    public void merge(MetricsBucketAggregator o) {
        calls += o.calls;
        errors += o.errors;
        for (int i = 0; i < hist.length; i++) {
            hist[i] += o.hist[i];
        }
    }
}
