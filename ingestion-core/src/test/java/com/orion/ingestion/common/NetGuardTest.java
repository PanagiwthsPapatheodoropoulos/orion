package com.orion.ingestion.common;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class NetGuardTest {
    @Test
    void blocksLoopbackMetadataAndPrivateRanges() throws Exception {
        for (String ip : List.of("127.0.0.1", "::1", "169.254.169.254", "0.0.0.0", "10.1.2.3", "172.16.5.4",
                "192.168.1.9", "100.64.0.1", "fd00::1", "224.0.0.1")) {
            assertThat(NetGuard.blocked(InetAddress.getByName(ip))).as(ip).isTrue();
        }
    }

    @Test
    void allowsPublicAddresses() throws Exception {
        for (String ip : List.of("8.8.8.8", "1.1.1.1", "2606:4700:4700::1111")) {
            assertThat(NetGuard.blocked(InetAddress.getByName(ip))).as(ip).isFalse();
        }
    }
}
