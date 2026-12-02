package com.eneik.production.services.worker.deepseek;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * HTTP client for the host-side DeepSeek budget guard endpoints exposed by sovereign_host_bridge.
 * Enforces daily token limits, balance floors, and exhaustion cooldowns across Java and Python contours.
 */
@Component
public class DeepSeekBudgetGuardClient {

    public static final int DEFAULT_ESTIMATED_TOKENS = 32_000;

    private static final Logger log = LoggerFactory.getLogger(DeepSeekBudgetGuardClient.class);
    private static final Duration BRIDGE_TIMEOUT = Duration.ofSeconds(3);

    public record BudgetDecision(boolean allowed, String reason) {}

    private final ObjectMapper objectMapper;
    private volatile HttpClient httpClient;
    private volatile List<String> bridgeBaseUrls;

    @Autowired
    public DeepSeekBudgetGuardClient(ObjectMapper objectMapper) {
        this(objectMapper, HttpClient.newBuilder().connectTimeout(BRIDGE_TIMEOUT).build(), resolveDefaultBaseUrls());
    }

    public DeepSeekBudgetGuardClient() {
        this(new ObjectMapper());
    }

    DeepSeekBudgetGuardClient(ObjectMapper objectMapper, HttpClient httpClient, List<String> bridgeBaseUrls) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.httpClient = httpClient != null ? httpClient : HttpClient.newBuilder().connectTimeout(BRIDGE_TIMEOUT).build();
        this.bridgeBaseUrls = (bridgeBaseUrls != null && !bridgeBaseUrls.isEmpty())
                ? List.copyOf(bridgeBaseUrls)
                : resolveDefaultBaseUrls();
    }

    void configureBridgeForTesting(List<String> baseUrls, HttpClient client) {
        if (baseUrls != null && !baseUrls.isEmpty()) {
            this.bridgeBaseUrls = List.copyOf(baseUrls);
        }
        if (client != null) {
            this.httpClient = client;
        }
    }

    public BudgetDecision canUseDeepSeek(int estimatedTokens) {
        String query = "/budget/deepseek/can-use?estimated_tokens=" + Math.max(0, estimatedTokens);
        for (String baseUrl : bridgeBaseUrls) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + query))
                        .timeout(BRIDGE_TIMEOUT)
                        .GET()
                        .build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 && response.body() != null && !response.body().isBlank()) {
                    JsonNode node = objectMapper.readTree(response.body());
                    boolean allowed = node.path("allowed").asBoolean(true);
                    String reason = node.path("reason").asText(allowed ? "ok" : "budget_guard_blocked");
                    return new BudgetDecision(allowed, reason);
                }
            } catch (Exception e) {
                log.debug("DeepSeekBudgetGuardClient canUseDeepSeek failed on {}: {}", baseUrl, e.getMessage());
            }
        }
        log.debug("DeepSeekBudgetGuardClient: host bridge unavailable for can-use check; failing open");
        return new BudgetDecision(true, "bridge_unavailable");
    }

    public void recordUsage(String model, int promptTokens, int completionTokens, int cachedTokens, String source) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model != null && !model.isBlank() ? model : "deepseek-chat");
        payload.put("prompt_tokens", Math.max(0, promptTokens));
        payload.put("completion_tokens", Math.max(0, completionTokens));
        payload.put("prompt_cache_hit_tokens", Math.max(0, cachedTokens));
        payload.put("total_tokens", Math.max(0, promptTokens) + Math.max(0, completionTokens));
        payload.put("source", source != null && !source.isBlank() ? source : "java_router");
        postBestEffort("/budget/deepseek/record", payload);
    }

    public void markExhausted(String reason) {
        Map<String, Object> payload = Map.of("reason", reason != null ? reason : "http_402");
        postBestEffort("/budget/deepseek/exhausted", payload);
    }

    private void postBestEffort(String path, Map<String, Object> payload) {
        String body;
        try {
            body = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            return;
        }
        for (String baseUrl : bridgeBaseUrls) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + path))
                        .header("Content-Type", "application/json")
                        .timeout(BRIDGE_TIMEOUT)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    return;
                }
            } catch (Exception e) {
                log.debug("DeepSeekBudgetGuardClient POST {} failed on {}: {}", path, baseUrl, e.getMessage());
            }
        }
    }

    private static List<String> resolveDefaultBaseUrls() {
        List<String> urls = new ArrayList<>();
        String envUrl = System.getenv("SOVEREIGN_HOST_BRIDGE_URL");
        if (envUrl != null && !envUrl.isBlank()) {
            try {
                URI uri = URI.create(envUrl.trim());
                if (uri.getScheme() != null && uri.getAuthority() != null) {
                    urls.add(uri.getScheme() + "://" + uri.getAuthority());
                }
            } catch (Exception ignored) {
                // Ignore malformed override and fall back to standard bridge URLs
            }
        }
        for (String fallback : List.of(
                "http://host.docker.internal:8095",
                "http://172.17.0.1:8095",
                "http://127.0.0.1:8095")) {
            if (!urls.contains(fallback)) {
                urls.add(fallback);
            }
        }
        return List.copyOf(urls);
    }
}
