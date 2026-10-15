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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Optional: asks an LLM for a minimal patch. Only used when ORION_FIXES_AI_API_KEY is set and the user clicks the button. */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiPatchClient {

    public record AiResult(String title, String rationale, List<FileEdit> edits) {}

    private final FixProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public boolean enabled() {
        return !props.aiApiKey().isBlank();
    }

    public AiResult propose(String system, String user) throws IOException {
        Map<String, Object> body = Map.of("model", props.aiModel(), "max_tokens", props.aiMaxTokens(), "system", system,
                "messages", List.of(Map.of("role", "user", "content", user)));
        HttpRequest req = HttpRequest.newBuilder(URI.create(props.aiUrl()))
                .timeout(Duration.ofSeconds(90))
                .header("content-type", "application/json")
                .header("x-api-key", props.aiApiKey())
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> res;
        try {
            res = http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI request interrupted");
        }
        if (res.statusCode() / 100 != 2) {
            String b = res.body() == null ? "" : res.body();
            log.warn("AI provider answered HTTP {}: {}", res.statusCode(), b.length() > 300 ? b.substring(0, 300) : b);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI provider answered HTTP " + res.statusCode());
        }
        try {
            StringBuilder text = new StringBuilder();
            for (JsonNode c : mapper.readTree(res.body()).path("content")) {
                if ("text".equals(c.path("type").asText())) text.append(c.path("text").asText());
            }
            String raw = text.toString();
            int a = raw.indexOf('{');
            int b = raw.lastIndexOf('}');
            if (a < 0 || b <= a) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI answer was not valid JSON");
            JsonNode j = mapper.readTree(raw.substring(a, b + 1));
            List<FileEdit> edits = new ArrayList<>();
            for (JsonNode e : j.path("edits")) {
                edits.add(new FileEdit(e.path("path").asText(""), e.path("old_text").asText(""), e.path("new_text").asText("")));
            }
            return new AiResult(j.path("title").asText("AI fix proposal"), j.path("rationale").asText(""), edits);
        } catch (JsonProcessingException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI answer was not valid JSON");
        }
    }
}
