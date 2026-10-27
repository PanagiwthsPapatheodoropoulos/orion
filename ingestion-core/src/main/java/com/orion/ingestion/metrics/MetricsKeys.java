package com.orion.ingestion.metrics;

public final class MetricsKeys {
    private MetricsKeys() {}
    public static final String SERVICES_ZSET = "orion:services";
    public static final String EDGES_ZSET = "orion:edges";
    public static final String ROUTES_ZSET = "orion:routes";   // member: service + ROUTE_SEP + route, score: last seen ms
    public static final String ROUTE_SEP = "\t";
    public static final String THRESHOLDS_HASH = "orion:thresholds";
    public static final String LATENCY_BOUNDS_KEY = "orion:config:latency-bounds";
    public static final String EDGE_SEP = "->";
    public static final String LAST_SPAN_KEY = "orion:last-span-ms";
    public static String svcBucket(long minute) { return "orion:m:" + minute + ":svc"; }
    public static String edgeBucket(long minute) { return "orion:m:" + minute + ":edge"; }
    /** hash: service (or external peer) -> number of traces where the error ORIGINATED there */
    public static String originBucket(long minute) { return "orion:m:" + minute + ":origin"; }
}
