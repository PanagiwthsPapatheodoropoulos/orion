package com.orion.ingestion.findings;

import com.orion.ingestion.findings.analysis.Normalizers;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NormalizersFrameTest {
    @Test
    void goSkipsStdlib() {
        String st = "goroutine 1 [running]:\nruntime/debug.Stack()\n\t/usr/local/go/src/runtime/debug/stack.go:24 +0x5e\nmain.load(0x1)\n\t/app/orders/handler.go:42 +0x1d\n";
        assertThat(Normalizers.appFrame(st)).isEqualTo("/app/orders/handler.go:42");
    }

    @Test
    void rustSkipsRustc() {
        String st = "   0: core::panicking::panic\n             at /rustc/abc/library/core/src/panicking.rs:144:5\n   1: shop::orders::load\n             at ./src/orders.rs:42:13\n";
        assertThat(Normalizers.appFrame(st)).isEqualTo("./src/orders.rs:42 (shop::orders::load)");
    }

    @Test
    void viteDevFrame() {
        String st = "Error: boom\n    at App (http://localhost:5173/src/App.tsx?t=1700:42:13)\n";
        assertThat(Normalizers.appFrame(st)).isEqualTo("/src/App.tsx:42");
    }

    @Test
    void driverFramesAreNotApplicationFrames() {
        String st = "org.postgresql.util.PSQLException: boom\n\tat org.postgresql.core.v3.QueryExecutorImpl.receive(QueryExecutorImpl.java:2713)\n\tat com.shop.OrderRepo.load(OrderRepo.java:42)\n";
        assertThat(Normalizers.appFrame(st)).isEqualTo("OrderRepo.java:42 (com.shop.OrderRepo.load)");
        assertThat(Normalizers.appFrames(st, 5)).hasSize(1);
    }

    @Test
    void whereColumnsSurviveInlinedLiterals() {
        assertThat(Normalizers.whereColumns("SELECT * FROM orders WHERE customer_id = 512 AND status = 'NEW'"))
                .containsExactly("customer_id", "status");
    }
}
