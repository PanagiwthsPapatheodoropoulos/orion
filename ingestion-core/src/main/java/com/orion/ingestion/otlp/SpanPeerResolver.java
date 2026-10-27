package com.orion.ingestion.otlp;

import com.orion.ingestion.otlp.model.KeyValue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.net.URI;
import java.util.Locale;
import java.util.Set;

public final class SpanPeerResolver {
    private SpanPeerResolver() {}

    public static String resolve(List<KeyValue> attrs) {
        if (attrs == null) return null;
        Map<String, String> m = new HashMap<>(attrs.size() * 2);
        for (var kv : attrs) {
            if (kv.value() != null && kv.value().getActualValue() != null) {
                m.put(kv.key(), String.valueOf(kv.value().getActualValue()));
            }
        }
        if (m.get("peer.service") != null) return m.get("peer.service");
        String db = m.get("db.system");
        if (db != null) return db + ":" + firstNonNull(m.get("db.name"), m.get("db.namespace"), db);
        String ms = m.get("messaging.system");
        if (ms != null) return ms + ":" + firstNonNull(m.get("messaging.destination.name"), m.get("messaging.destination"), ms);
        String url = firstNonNull(m.get("url.full"), m.get("http.url"));
        String host = firstNonNull(m.get("server.address"), m.get("net.peer.name"), m.get("net.sock.peer.addr"), uriPart(url, true));
        // several local apps all say "localhost": the port is what tells them apart
        if (host != null && LOOPBACK.contains(host.toLowerCase(Locale.ROOT))) {
            String port = firstNonNull(m.get("server.port"), m.get("net.peer.port"), uriPart(url, false));
            if (port != null) return host + ":" + port;
        }
        return host;
    }

    private static final Set<String> LOOPBACK =
            Set.of("localhost", "127.0.0.1", "::1", "[::1]", "host.docker.internal");

    private static String uriPart(String url, boolean host) {
        if (url == null) return null;
        try {
            URI u = URI.create(url.trim());
            if (host) return u.getHost();
            return u.getPort() < 0 ? null : String.valueOf(u.getPort());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String firstNonNull(String... values) {
        for (String v : values) if (v != null) return v;
        return null;
    }
}
