package com.orion.ingestion.fixes;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.fixes.FixDtos.FileEdit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.function.IntFunction;

/**
 * Multi-provider LLM client supporting Google AI Studio (Gemini), Groq, Anthropic, and OpenAI-compatible endpoints.
 * Automatically selects the active provider and fails over if one hits a rate limit (HTTP 429).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiPatchClient {

    public record AiResult(String title, String rationale, List<FileEdit> edits) {}

    public record AiReview(String verdict, double confidence, List<String> notes) {}

    record Target(String name, String url, String key, String model, boolean isAnthropic, int defaultContextBytes) {}

    private static final String DEFAULT_ANTHROPIC_URL = "https://api.anthropic.com/v1/messages";
    /** Groq free tier counts tokens per minute: above this the request is refused locally instead of being cut in half. */
    private static final int GROQ_MAX_PROMPT_CHARS = 16_000;

    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "host.docker.internal");
    private static final Set<String> VERDICTS = Set.of("CONFIRMED", "UNSURE", "REJECTED");

    private final FixProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private boolean isLocal(String url) {
        try {
            return LOCAL_HOSTS.contains(String.valueOf(URI.create(url).getHost()).toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    List<Target> targets() {
        List<Target> list = new ArrayList<>();
        String pref = props.aiProvider() == null ? "auto" : props.aiProvider().trim().toLowerCase(Locale.ROOT);
        String customKey = props.aiApiKey() == null ? "" : props.aiApiKey().trim();
        String geminiKey = props.geminiApiKey() == null ? "" : props.geminiApiKey().trim();
        String groqKey = props.groqApiKey() == null ? "" : props.groqApiKey().trim();
        String explicitUrl = props.aiUrl() == null || props.aiUrl().isBlank() ? DEFAULT_ANTHROPIC_URL : props.aiUrl().trim();

        Target custom = null;
        if (!customKey.isBlank() || isLocal(explicitUrl)) {
            boolean claude = "anthropic".equals(pref) || (!"openai".equals(pref) && explicitUrl.contains("anthropic.com"));
            String model = props.aiModel() != null && !props.aiModel().isBlank()
                    ? props.aiModel().trim()
                    : (claude ? props.anthropicModel() : props.openaiModel());
            custom = new Target(claude ? "anthropic" : "custom", explicitUrl, customKey, model, claude, 30000);
        }

        Target gemini = null;
        if (!geminiKey.isBlank()) {
            String model = ("gemini".equals(pref) || custom == null) && props.aiModel() != null && !props.aiModel().isBlank()
                    ? props.aiModel().trim()
                    : props.geminiModel();
            gemini = new Target("gemini", props.geminiUrl(), geminiKey, model, false, 120000);
        }

        Target groq = null;
        if (!groqKey.isBlank()) {
            String model = ("groq".equals(pref) || (custom == null && gemini == null)) && props.aiModel() != null && !props.aiModel().isBlank()
                    ? props.aiModel().trim()
                    : props.groqModel();
            groq = new Target("groq", props.groqUrl(), groqKey, model, false, 8000);   // files + evidence + instructions must fit GROQ_MAX_PROMPT_CHARS
        }

        if ("groq".equals(pref)) {
            if (groq != null) list.add(groq);
            if (gemini != null) list.add(gemini);
            if (custom != null) list.add(custom);
        } else if ("gemini".equals(pref)) {
            if (gemini != null) list.add(gemini);
            if (groq != null) list.add(groq);
            if (custom != null) list.add(custom);
        } else if ("anthropic".equals(pref)) {
            if (custom != null) list.add(custom);
            if (gemini != null) list.add(gemini);
            if (groq != null) list.add(groq);
        } else {
            // "auto": prioritize Gemini (huge context window and free tier) -> Groq (ultra fast) -> Custom
            if (gemini != null) list.add(gemini);
            if (groq != null) list.add(groq);
            if (custom != null) list.add(custom);
        }
        return list;
    }

    public Target primary() {
        List<Target> ts = targets();
        return ts.isEmpty() ? null : ts.get(0);
    }

    public boolean enabled() {
        return !targets().isEmpty();
    }

    public String providerName() {
        List<Target> ts = targets();
        if (ts.isEmpty()) return "none";
        if (ts.size() == 1) return ts.get(0).name();
        return ts.get(0).name() + " (" + ts.get(1).name() + " failover)";
    }

    public String modelName() {
        Target p = primary();
        return p != null ? p.model() : (props.aiModel() == null || props.aiModel().isBlank() ? "none" : props.aiModel());
    }

    public int contextBytes() {
        if (props.aiContextBytes() > 0) return props.aiContextBytes();
        Target p = primary();
        return p != null ? p.defaultContextBytes() : 30000;
    }

    /** One request across targets, returns the model's text, failing over on 429/network errors if multiple targets exist. */
    public String complete(String system, String user) throws IOException {
        return complete(system, budget -> user);
    }

    /** The prompt is built PER TARGET from that target's own context budget, so a failover never cuts a file in half. */
    public String complete(String system, IntFunction<String> userForBudget) throws IOException {
        List<Target> ts = targets();
        if (ts.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "No AI API key is configured. Add GEMINI_API_KEY or GROQ_API_KEY to your .env file and restart ingestion-core.");
        }
        ResponseStatusException lastEx = null;
        for (int i = 0; i < ts.size(); i++) {
            Target t = ts.get(i);
            try {
                return executeOne(t, system, userForBudget.apply(budgetOf(t)));
            } catch (ResponseStatusException e) {
                lastEx = e;
                if (i + 1 >= ts.size()) throw e;
                Target next = ts.get(i + 1);
                log.warn("AI provider '{}' failed (HTTP {}: {}); failing over to '{}'...",
                        t.name(), e.getStatusCode().value(), e.getReason(), next.name());
            } catch (IOException e) {
                lastEx = new ResponseStatusException(HttpStatus.BAD_GATEWAY, t.name() + " connection failed: " + e.getMessage());
                if (i + 1 < ts.size()) {
                    Target next = ts.get(i + 1);
                    log.warn("AI provider '{}' error ({}); failing over to '{}'...", t.name(), e.getMessage(), next.name());
                } else {
                    throw e;
                }
            }
        }
        throw lastEx != null ? lastEx : new ResponseStatusException(HttpStatus.BAD_GATEWAY, "All configured AI providers failed.");
    }

    private int budgetOf(Target t) {
        return props.aiContextBytes() > 0 ? props.aiContextBytes() : t.defaultContextBytes();
    }

    private String executeOne(Target t, String system, String user) throws IOException {
        URI uri = URI.create(t.url());
        if (!"https".equalsIgnoreCase(uri.getScheme()) && !isLocal(t.url())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "AI URL must use https (plain http is only accepted for localhost / Ollama)");
        }
        boolean claude = t.isAnthropic();
        if ("groq".equals(t.name()) && user.length() > GROQ_MAX_PROMPT_CHARS) {
            // never cut the prompt blindly (it can contain the very file to fix): fail over / report instead
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "The request is too large for groq (" + user.length()
                    + " chars, limit " + GROQ_MAX_PROMPT_CHARS + "). Lower ORION_AI_CONTEXT_BYTES.");
        }
        String key = t.key();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", t.model());
        body.put("max_tokens", props.aiMaxTokens());
        if (claude) {
            body.put("system", system);
            body.put("messages", List.of(Map.of("role", "user", "content", user)));
        } else {
            body.put("temperature", 0.1);
            body.put("messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
        }
        HttpRequest.Builder rb = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(120)).header("content-type", "application/json");
        if (claude) rb.header("x-api-key", key).header("anthropic-version", "2023-06-01");
        else if (!key.isBlank()) rb.header("Authorization", "Bearer " + key);

        HttpResponse<String> res;
        try {
            res = http.send(rb.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI request interrupted");
        }
        int code = res.statusCode();
        String raw = res.body() == null ? "" : res.body();
        if (code / 100 != 2) {
            log.warn("AI provider ({}) answered HTTP {}: {}", t.name(), code, raw.length() > 300 ? raw.substring(0, 300) : raw);
            if (code == 429) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "The " + t.name() + " rate limit was reached. Set ORION_AI_VERIFY=false or lower context size.");
            }
            if (code == 401 || code == 403) {
                log.error("AI provider '{}' rejected its API key (HTTP {}). Check the key in .env: this provider is skipped until it is fixed.", t.name(), code);
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI provider (" + t.name() + ") rejected the API key (HTTP " + code + ").");
            }
            if (code == 404) {
                log.error("AI provider '{}' does not know the model '{}'. Set ORION_AI_MODEL or ORION_FIXES_{}_MODEL to a model ID your account offers.",
                        t.name(), t.model(), t.name().toUpperCase(Locale.ROOT));
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI provider (" + t.name() + ") does not know the model '" + t.model() + "'.");
            }
            if (code == 413) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The request is too large for " + t.name() + ": lower context size.");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI provider (" + t.name() + ") answered HTTP " + code
                    + (raw.isBlank() ? "" : ": " + (raw.length() > 200 ? raw.substring(0, 200) : raw)));
        }
        JsonNode root = mapper.readTree(raw);
        if (claude) {
            if ("max_tokens".equals(root.path("stop_reason").asText())) throw cutOff();
            StringBuilder text = new StringBuilder();
            for (JsonNode c : root.path("content")) {
                if ("text".equals(c.path("type").asText())) text.append(c.path("text").asText());
            }
            return text.toString();
        }
        JsonNode choice = root.path("choices").path(0);
        if ("length".equals(choice.path("finish_reason").asText())) throw cutOff();
        return choice.path("message").path("content").asText("");
    }

    private static ResponseStatusException cutOff() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "The AI answer was cut off. Raise ORION_FIXES_AI_MAX_TOKENS or lower ORION_AI_CONTEXT_BYTES.");
    }

    private JsonNode json(String raw) {
        int a = raw.indexOf('{');
        int b = raw.lastIndexOf('}');
        if (a < 0 || b <= a) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The AI answer was not valid JSON (a larger model usually fixes this).");
        }
        try {
            return mapper.readTree(raw.substring(a, b + 1));
        } catch (JsonProcessingException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The AI answer was not valid JSON (a larger model usually fixes this).");
        }
    }

    public AiResult propose(String system, String user) throws IOException {
        return propose(system, budget -> user);
    }

    public AiResult propose(String system, IntFunction<String> userForBudget) throws IOException {
        JsonNode j = json(complete(system, userForBudget));
        List<FileEdit> edits = new ArrayList<>();
        for (JsonNode e : j.path("edits")) {
            edits.add(new FileEdit(e.path("path").asText(""), e.path("old_text").asText(""), e.path("new_text").asText("")));
        }
        return new AiResult(j.path("title").asText("AI suggestion"), j.path("rationale").asText(""), edits);
    }

    /** Second, independent pass: does the proposed change hold up against the whole files? */
    public AiReview review(String system, String user) throws IOException {
        return review(system, budget -> user);
    }

    public AiReview review(String system, IntFunction<String> userForBudget) throws IOException {
        JsonNode j = json(complete(system, userForBudget));
        String verdict = j.path("verdict").asText("UNSURE").trim().toUpperCase(Locale.ROOT);
        if (!VERDICTS.contains(verdict)) verdict = "UNSURE";
        List<String> notes = new ArrayList<>();
        for (JsonNode n : j.path("notes")) {
            if (notes.size() < 8) notes.add(n.asText(""));
        }
        double conf = Math.max(0, Math.min(1, j.path("confidence").asDouble(0)));
        return new AiReview(verdict, conf, notes);
    }
}
