package com.eneik.production.services.worker.deepseek;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DeepSeekBudgetGuardClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private String startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    @DisplayName("canUseDeepSeek sends estimated_tokens query parameter and never estimated_usd")
    void canUseDeepSeekSendsEstimatedTokensQueryWithoutUsd() throws Exception {
        String baseUrl = startServer();
        AtomicReference<String> capturedRawUri = new AtomicReference<>();
        AtomicReference<String> capturedMethod = new AtomicReference<>();

        server.createContext("/budget/deepseek/can-use", exchange -> {
            capturedMethod.set(exchange.getRequestMethod());
            capturedRawUri.set(exchange.getRequestURI().toString());
            byte[] body = "{\"allowed\":true,\"reason\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        DeepSeekBudgetGuardClient client = new DeepSeekBudgetGuardClient(
                objectMapper,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(),
                List.of(baseUrl)
        );

        DeepSeekBudgetGuardClient.BudgetDecision decision =
                client.canUseDeepSeek(DeepSeekBudgetGuardClient.DEFAULT_ESTIMATED_TOKENS);

        assertTrue(decision.allowed());
        assertEquals("ok", decision.reason());
        assertEquals("GET", capturedMethod.get());
        assertEquals("/budget/deepseek/can-use?estimated_tokens=32000", capturedRawUri.get());
        assertFalse(capturedRawUri.get().contains("estimated_usd"),
                "Pre-flight budget query must never send deprecated estimated_usd parameter");
    }

    @Test
    @DisplayName("canUseDeepSeek returns denied decision when bridge reports daily token limit reached")
    void canUseDeepSeekReturnsDeniedWhenDailyTokenLimitReached() throws Exception {
        String baseUrl = startServer();

        server.createContext("/budget/deepseek/can-use", exchange -> {
            byte[] body = "{\"allowed\":false,\"reason\":\"deepseek_daily_tokens_limit(4000000/4000000)\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        DeepSeekBudgetGuardClient client = new DeepSeekBudgetGuardClient(
                objectMapper,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(),
                List.of(baseUrl)
        );

        DeepSeekBudgetGuardClient.BudgetDecision decision = client.canUseDeepSeek(32_000);

        assertFalse(decision.allowed());
        assertEquals("deepseek_daily_tokens_limit(4000000/4000000)", decision.reason());
    }

    @Test
    @DisplayName("recordUsage posts real token counters without USD fields and accepts recorded_tokens response")
    void recordUsagePostsRealTokenCountersAndAcceptsTokenResponse() throws Exception {
        String baseUrl = startServer();
        AtomicReference<String> capturedMethod = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        server.createContext("/budget/deepseek/record", exchange -> {
            capturedMethod.set(exchange.getRequestMethod());
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"recorded_tokens\":10500,\"unit\":\"tokens\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        DeepSeekBudgetGuardClient client = new DeepSeekBudgetGuardClient(
                objectMapper,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(),
                List.of(baseUrl)
        );

        assertDoesNotThrow(() -> client.recordUsage("deepseek-chat", 8000, 2500, 3000, "deepseek_worktree"));

        assertEquals("POST", capturedMethod.get());
        assertNotNull(capturedBody.get());
        JsonNode payload = objectMapper.readTree(capturedBody.get());
        assertEquals("deepseek-chat", payload.get("model").asText());
        assertEquals(8000, payload.get("prompt_tokens").asInt());
        assertEquals(2500, payload.get("completion_tokens").asInt());
        assertEquals(3000, payload.get("prompt_cache_hit_tokens").asInt());
        assertEquals(10500, payload.get("total_tokens").asInt());
        assertEquals("deepseek_worktree", payload.get("source").asText());
        assertFalse(payload.has("estimated_usd"), "Token usage payload must not contain USD fields");
        assertFalse(payload.has("usd"), "Token usage payload must not contain USD fields");
    }
}
