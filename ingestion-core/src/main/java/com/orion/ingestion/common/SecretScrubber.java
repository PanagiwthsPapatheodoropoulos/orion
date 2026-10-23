package com.orion.ingestion.common;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redaction for text that LEAVES ORION (AI prompts, the "copy all for AI" report).
 * Unlike LogMasker it never truncates (source files must stay whole) and never touches e-mail addresses.
 */
public final class SecretScrubber {
    private SecretScrubber() {}

    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]{0,8000}?-----END [A-Z ]*PRIVATE KEY-----");
    private static final Pattern TOKEN_PREFIX = Pattern.compile(
            "\\b(?:sk-(?:ant-)?[A-Za-z0-9_-]{20,}|(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}|gh[pousr]_[A-Za-z0-9]{30,}"
                    + "|github_pat_[A-Za-z0-9_]{40,}|glpat-[A-Za-z0-9_-]{20,}|AKIA[0-9A-Z]{16}|xox[abprs]-[A-Za-z0-9-]{10,}"
                    + "|AIza[0-9A-Za-z_-]{30,}|eyJ[\\w-]{10,}\\.[\\w-]{10,}\\.[\\w-]{5,})");
    private static final Pattern BEARER = Pattern.compile("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern URL_CREDS = Pattern.compile("(?i)([a-z][a-z0-9+.-]*://)([^/\\s:@]+):([^@\\s/]+)@");
    /** "password": "x", password = 'x', api_key: "x" (the key may be quoted, as in JSON). */
    private static final Pattern INLINE = Pattern.compile(
            "(?i)(password|secret|api[_-]?key|token)([\"']?\\s*[=:]\\s*)([\"'])([^\"']{8,})\\3");

    public static String redact(String text) {
        if (text == null || text.isEmpty()) return text;
        String s = PRIVATE_KEY.matcher(text).replaceAll("<REDACTED PRIVATE KEY>");
        s = TOKEN_PREFIX.matcher(s).replaceAll("<REDACTED>");
        s = BEARER.matcher(s).replaceAll("$1 <REDACTED>");
        s = URL_CREDS.matcher(s).replaceAll("$1<REDACTED>@");
        return INLINE.matcher(s).replaceAll(r ->
                Matcher.quoteReplacement(r.group(1) + r.group(2) + r.group(3) + "<REDACTED>" + r.group(3)));
    }
}
