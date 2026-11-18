package com.orion.ingestion.fixes;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "orion.fixes")
public record FixProperties(
        @DefaultValue("") String aiApiKey,
        @DefaultValue("") String geminiApiKey,
        @DefaultValue("") String groqApiKey,
        @DefaultValue("https://api.anthropic.com/v1/messages") String aiUrl,
        @DefaultValue("auto") String aiProvider,            // auto | gemini | groq | anthropic | openai
        @DefaultValue("") String aiModel,
        @DefaultValue("4096") int aiMaxTokens,
        @DefaultValue("0") int aiContextBytes,              // 0 = automatic by provider (120KB for Gemini, 20KB for Groq, 30KB default)
        @DefaultValue("true") boolean aiVerify,              // second pass that re-checks the answer against the whole files
        @DefaultValue("30") int contextLines,
        @DefaultValue("300000") long maxFileBytes,
        @DefaultValue("true") boolean applyEnabled,
        @DefaultValue("50000") int maxVisitedFiles,        // every file looked at while walking a project (not only source files)
        @DefaultValue("20000") int maxIndexedFiles,        // source files kept for call-graph analysis
        @DefaultValue("67108864") long maxScanBytes,       // total bytes read for call-graph analysis
        @DefaultValue("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions") String geminiUrl,
        @DefaultValue("https://api.groq.com/openai/v1/chat/completions") String groqUrl,
        @DefaultValue("gemini-3.5-flash-lite") String geminiModel,
        @DefaultValue("openai/gpt-oss-120b") String groqModel,
        @DefaultValue("claude-sonnet-5-5") String anthropicModel,
        @DefaultValue("gpt-4o-mini") String openaiModel) {

    /** An empty environment variable (compose passes "" when unset) means "use the built-in default", never "no model". */
    public FixProperties {
        geminiModel = orDefault(geminiModel, "gemini-3.5-flash-lite");
        groqModel = orDefault(groqModel, "openai/gpt-oss-120b");
        anthropicModel = orDefault(anthropicModel, "claude-sonnet-5-5");
        openaiModel = orDefault(openaiModel, "gpt-4o-mini");
    }

    private static String orDefault(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v.trim();
    }
}
