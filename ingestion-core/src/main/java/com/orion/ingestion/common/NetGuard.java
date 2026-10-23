package com.orion.ingestion.common;

import org.apache.hc.client5.http.SystemDefaultDnsResolver;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Set;

/** Decides which addresses ORION may connect to on behalf of a user-supplied URL (webhooks). */
public final class NetGuard {
    private NetGuard() {}

    /** ORION_NOTIFY_ALLOW_PRIVATE=true lets webhooks reach private LAN ranges. Loopback, link-local and cloud metadata stay blocked. */
    private static final boolean ALLOW_PRIVATE =
            Boolean.parseBoolean(System.getenv().getOrDefault("ORION_NOTIFY_ALLOW_PRIVATE", "false"));

    /**
     * Metadata endpoints that are NOT link-local and would otherwise slip through when private ranges are allowed:
     * AWS IPv6 IMDS (fd00:ec2::254, inside the ULA range), Alibaba (100.100.100.200, inside CGNAT), Oracle, Azure wireserver.
     * 169.254.169.254 / fe80:: are already covered by isLinkLocalAddress().
     */
    private static final Set<InetAddress> METADATA = Set.of(
            literal("fd00:ec2::254"), literal("100.100.100.200"), literal("192.0.0.192"), literal("168.63.129.16"));

    private static InetAddress literal(String ip) {
        try {
            return InetAddress.getByName(ip);   // literals only: no DNS lookup happens
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    public static boolean blocked(InetAddress a) {
        if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress() || a.isMulticastAddress()) return true;
        if (METADATA.contains(a)) return true;   // before the ALLOW_PRIVATE shortcut
        if (ALLOW_PRIVATE) return false;
        if (a.isSiteLocalAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) return (b[0] & 0xff) == 0 || ((b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64);   // 0.0.0.0/8, CGNAT 100.64.0.0/10
        return b.length == 16 && (b[0] & 0xfe) == 0xfc;                                                    // fc00::/7 unique local
    }

    /** Early, readable feedback (settings save, test button). The connection itself is guarded again by GuardedDns. */
    public static void requirePublic(String host) throws UnknownHostException {
        for (InetAddress a : InetAddress.getAllByName(host)) {
            if (blocked(a)) throw new UnknownHostException("host resolves to a blocked address (" + a.getHostAddress() + ")");
        }
    }

    /** The HTTP client resolves names through this class, so the addresses checked ARE the addresses connected to: no re-resolution, no DNS rebinding. */
    public static final class GuardedDns extends SystemDefaultDnsResolver {
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            InetAddress[] all = super.resolve(host);
            for (InetAddress a : all) {
                if (blocked(a)) throw new UnknownHostException("blocked address " + a.getHostAddress() + " for " + host);
            }
            return all;
        }
    }
}
