package com.orion.ingestion.common;

import java.util.regex.Pattern;

/** One redaction routine shared by the Docker log viewer, the findings pipeline and the AI prompt. */
public final class LogMasker {
    private LogMasker() {}

    private static final Pattern JWT = Pattern.compile("eyJ[\\w-]{10,}\\.[\\w-]{10,}\\.[\\w-]{5,}");
    private static final Pattern URL_CREDS = Pattern.compile("(?i)([a-z][a-z0-9+.-]*://)([^/\\s:@]+):([^@\\s/]+)@");
    // no leading [\\w.-]*: it made every attempt quadratic on long unbroken strings; the masked output is identical
    private static final Pattern KV = Pattern.compile(
            "(?i)((?:password|passwd|pwd|secret|token|api[_-]?key|authorization)[\"']?\\s*[=:]\\s*[\"']?)(?:(?:Bearer|Basic)\\s+)?[^\\s,;\"'}]+");
    private static final Pattern CLI = Pattern.compile("(?i)(--?[\\w-]*(?:password|secret|token|api-?key)\\s+)\\S+");
    private static final Pattern BEARER = Pattern.compile("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+");

    private static final int MAX_INPUT = 8_000;   // regex work stays bounded no matter what a container prints

    public static String mask(String s) {
        if (s == null || s.isEmpty()) return s;
        if (s.length() > MAX_INPUT) s = s.substring(0, MAX_INPUT);
        String m = JWT.matcher(s).replaceAll("<jwt>");
        m = URL_CREDS.matcher(m).replaceAll("$1<redacted>@");
        m = KV.matcher(m).replaceAll("$1<redacted>");
        m = CLI.matcher(m).replaceAll("$1<redacted>");
        m = BEARER.matcher(m).replaceAll("$1 <redacted>");
        return EMAIL.matcher(m).replaceAll("<email>");
    }
}
