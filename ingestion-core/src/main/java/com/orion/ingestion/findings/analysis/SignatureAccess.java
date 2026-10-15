package com.orion.ingestion.findings.analysis;

public final class SignatureAccess {
    private SignatureAccess() {}

    public static String of(SpanView s) { return Signatures.of(s); }
}
