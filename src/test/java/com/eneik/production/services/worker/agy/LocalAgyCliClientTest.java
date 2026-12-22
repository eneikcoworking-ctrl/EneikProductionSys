package com.eneik.production.services.worker.agy;

import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.services.settings.SystemSettingsService;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.deepseek.ScopeStatus;
import com.eneik.production.services.worker.worktree.ExclusionaryReasonViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalAgyCliClientTest {

    private LocalAgyCommandBuilder commandBuilder;
    private LocalAgyOutputParser outputParser;
    private SystemSettingsService settingsService;
    private LocalAgyCliClient client;

    @BeforeEach
    void setUp() {
        commandBuilder = new LocalAgyCommandBuilder();
        outputParser = new LocalAgyOutputParser();
        settingsService = mock(SystemSettingsService.class);
        client = new LocalAgyCliClient(commandBuilder, outputParser, settingsService);
    }

    @Test
    @DisplayName("Executes local agy CLI with correct user, model and parses response")
    void testSuccessfulExecution() throws Exception {
        when(settingsService.isKnownKey("worker_local_agy_user")).thenReturn(true);
        when(settingsService.effectiveValue("worker_local_agy_user")).thenReturn("remotecli3");

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Implement Service");
        task.setCynefinDomain("clear");
        task.setFileScope("[\"src/main/A.java\"]");
        task.setDescription("Add A class");

        String mockOutput = """
                ```json
                {
                  "summary": "Created A",
                  "rationale": "Clear domain task",
                  "scope_status": "SUFFICIENT",
                  "missing_files": [],
                  "files": [
                    {
                      "path": "src/main/A.java",
                      "operation": "CREATE",
                      "mode": "FULL_CONTENT",
                      "content": "public class A {}",
                      "patch_blocks": []
                    }
                  ]
                }
                ```
                """;

        AtomicReference<java.util.List<String>> executedCommand = new AtomicReference<>();
        client.setProcessRunner((command, timeout) -> {
            executedCommand.set(command);
            return new LocalAgyCliClient.ProcessResult(0, mockOutput, "");
        });

        DeepSeekResponse response = client.generateSolution(task, "", null, null);

        assertNotNull(response);
        assertEquals("Created A", response.summary());
        assertEquals(ScopeStatus.SUFFICIENT, response.scopeStatus());
        assertEquals(1, response.files().size());

        // Verify command arguments
        assertNotNull(executedCommand.get());
        assertTrue(executedCommand.get().contains("sudo"));
        assertTrue(executedCommand.get().contains("remotecli3"));
        assertTrue(executedCommand.get().contains("--model"));
        assertTrue(executedCommand.get().contains("Gemini 4 Neon (Medium)"));
    }

    @Test
    @DisplayName("Raz Deontic Gate: setting forbidden user (remotecli) aborts execution immediately")
    void testForbiddenUserAbortsExecution() {
        when(settingsService.isKnownKey("worker_local_agy_user")).thenReturn(true);
        when(settingsService.effectiveValue("worker_local_agy_user")).thenReturn("remotecli");

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());

        assertThrows(ExclusionaryReasonViolationException.class, () ->
                client.generateSolution(task, "", null, null)
        );
    }

    @Test
    @DisplayName("Account with remotecli name overrides default worker user")
    void testExecutionUserFromAccount() throws Exception {
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Task for specific worker");
        task.setCynefinDomain("clear");
        task.setFileScope("[]");

        com.eneik.production.models.persistence.AccountEntity account = new com.eneik.production.models.persistence.AccountEntity();
        account.setName("remotecli5");

        String mockOutput = """
                ```json
                {
                  "summary": "OK",
                  "scope_status": "SUFFICIENT",
                  "files": []
                }
                ```
                """;

        AtomicReference<java.util.List<String>> executedCommand = new AtomicReference<>();
        client.setProcessRunner((command, timeout) -> {
            executedCommand.set(command);
            return new LocalAgyCliClient.ProcessResult(0, mockOutput, "");
        });

        client.generateSolution(task, "", account, null);

        assertNotNull(executedCommand.get());
        assertTrue(executedCommand.get().contains("sudo"));
        assertTrue(executedCommand.get().contains("remotecli5"));
    }

    @Test
    @DisplayName("Account with forbidden core user name (remotecli) is rejected by Raz Deontic Gate")
    void testExecutionUserFromForbiddenAccount() {
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());

        com.eneik.production.models.persistence.AccountEntity account = new com.eneik.production.models.persistence.AccountEntity();
        account.setName("remotecli");

        assertThrows(ExclusionaryReasonViolationException.class, () ->
                client.generateSolution(task, "", account, null)
        );
    }

    @Test
    @DisplayName("Gate 19-3 (D013): Bridge connectTimeout is short and separated from readTimeout sufficient for agy generation")
    void gate19_3_bridgeConnectAndReadTimeoutsAreSeparated() {
        java.time.Duration connectTimeout = client.getBridgeConnectTimeout();
        java.time.Duration readTimeout = client.resolveBridgeReadTimeout(LocalAgyCommandBuilder.DEFAULT_TIMEOUT_SECONDS);

        assertTrue(connectTimeout.toSeconds() <= 10, "connectTimeout must stay short for fast failover");
        assertTrue(readTimeout.toSeconds() >= 420,
                "readTimeout must be sufficient for full agy generation (>= 420s), got " + readTimeout.toSeconds() + "s");
        assertTrue(readTimeout.compareTo(connectTimeout) > 0, "readTimeout must strictly exceed connectTimeout");
    }

    @Test
    @DisplayName("Gate 19-4 (D013/D008): Read timeout on accepted /execute-agy MUST NOT duplicate request to backup bridge IP")
    void gate19_4_readTimeoutSuppressesFailoverToBackupBridgeIp() throws Exception {
        java.util.concurrent.atomic.AtomicInteger primaryHits = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger backupHits = new java.util.concurrent.atomic.AtomicInteger(0);

        com.sun.net.httpserver.HttpServer primaryServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        primaryServer.createContext("/execute-agy", exchange -> {
            primaryHits.incrementAndGet();
            try {
                Thread.sleep(700);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"exitCode\":0,\"stdout\":\"late\",\"stderr\":\"\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (java.io.IOException ignored) {
            } finally {
                exchange.close();
            }
        });
        primaryServer.start();

        com.sun.net.httpserver.HttpServer backupServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        backupServer.createContext("/execute-agy", exchange -> {
            backupHits.incrementAndGet();
            byte[] body = "{\"exitCode\":0,\"stdout\":\"duplicate\",\"stderr\":\"\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        backupServer.start();

        try {
            String primaryUrl = "http://127.0.0.1:" + primaryServer.getAddress().getPort() + "/execute-agy";
            String backupUrl = "http://127.0.0.1:" + backupServer.getAddress().getPort() + "/execute-agy";
            client.configureBridgeForTesting(
                    java.util.List.of(primaryUrl, backupUrl),
                    java.time.Duration.ofSeconds(2),
                    java.time.Duration.ofMillis(200)
            );

            java.io.IOException thrown = assertThrows(java.io.IOException.class, () ->
                    client.callHostBridge("remotecli3", "gemini-3.8-flash-medium", "test prompt", 180)
            );

            assertTrue(thrown.getMessage().toLowerCase().contains("read timeout"),
                    "Exception must clearly report read timeout: " + thrown.getMessage());
            assertInstanceOf(java.net.http.HttpTimeoutException.class, thrown.getCause(),
                    "Underlying cause must be HttpTimeoutException");
            assertEquals(1, primaryHits.get(), "Primary bridge endpoint must have received the request once");
            assertEquals(0, backupHits.get(),
                    "Backup bridge IP must NOT receive a duplicate /execute-agy request after readTimeout");
        } finally {
            primaryServer.stop(0);
            backupServer.stop(0);
        }
    }

    @Test
    @DisplayName("Gate 19-5 (D013): Genuine connect failure on primary endpoint still fails over to backup bridge IP")
    void gate19_5_connectFailureStillFailsOverToBackupBridgeIp() throws Exception {
        java.util.concurrent.atomic.AtomicInteger backupHits = new java.util.concurrent.atomic.AtomicInteger(0);

        // Allocate and immediately close a local port to guarantee an immediate ConnectException
        int closedPort;
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            closedPort = ss.getLocalPort();
        }

        com.sun.net.httpserver.HttpServer backupServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        backupServer.createContext("/execute-agy", exchange -> {
            backupHits.incrementAndGet();
            byte[] body = "{\"exitCode\":0,\"stdout\":\"backup-ok\",\"stderr\":\"\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        backupServer.start();

        try {
            String unreachablePrimary = "http://127.0.0.1:" + closedPort + "/execute-agy";
            String backupUrl = "http://127.0.0.1:" + backupServer.getAddress().getPort() + "/execute-agy";
            client.configureBridgeForTesting(
                    java.util.List.of(unreachablePrimary, backupUrl),
                    java.time.Duration.ofSeconds(2),
                    java.time.Duration.ofSeconds(5)
            );

            LocalAgyCliClient.ProcessResult res = client.callHostBridge(
                    "remotecli3", "gemini-3.8-flash-medium", "test prompt", 180);

            assertEquals(0, res.exitCode());
            assertEquals("backup-ok", res.stdout());
            assertEquals(1, backupHits.get(), "Backup bridge endpoint must serve request on primary connect failure");
        } finally {
            backupServer.stop(0);
        }
    }

    @Test
    @DisplayName("Pass 1: callHostBridge forwards model, attempt, escalate, taskId and does NOT failover on HTTP 503/429")
    void pass1_bridgeForwardsAttemptAndSuppressesFailoverOnPolicyRejection() throws Exception {
        java.util.concurrent.atomic.AtomicInteger primaryHits = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger backupHits = new java.util.concurrent.atomic.AtomicInteger(0);
        AtomicReference<String> capturedBody = new AtomicReference<>();

        com.sun.net.httpserver.HttpServer primaryServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        primaryServer.createContext("/execute-agy", exchange -> {
            primaryHits.incrementAndGet();
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            byte[] body = "{\"exitCode\":1,\"stderr\":\"Factory auto-paused by Quota Governor\",\"provider\":\"quota_governor_paused\"}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        primaryServer.start();

        com.sun.net.httpserver.HttpServer backupServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        backupServer.createContext("/execute-agy", exchange -> {
            backupHits.incrementAndGet();
            byte[] body = "{\"exitCode\":0,\"stdout\":\"should-not-hit\",\"stderr\":\"\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        backupServer.start();

        try {
            String primaryUrl = "http://127.0.0.1:" + primaryServer.getAddress().getPort() + "/execute-agy";
            String backupUrl = "http://127.0.0.1:" + backupServer.getAddress().getPort() + "/execute-agy";
            client.configureBridgeForTesting(
                    java.util.List.of(primaryUrl, backupUrl),
                    java.time.Duration.ofSeconds(2),
                    java.time.Duration.ofSeconds(5)
            );

            assertThrows(java.io.IOException.class, () ->
                    client.callHostBridge("remotecli3", "Gemini 4 Neon (High)", "prompt", 180, 2, "task-999")
            );
            assertEquals(1, primaryHits.get());
            assertEquals(0, backupHits.get(), "HTTP 503 policy rejection must NOT fail over to backup IPs");
            String sent = capturedBody.get();
            assertNotNull(sent);
            assertTrue(sent.contains("\"attempt\":2"));
            assertTrue(sent.contains("\"escalate\":true"));
            assertTrue(sent.contains("\"taskId\":\"task-999\""));
            assertTrue(sent.contains("Gemini 4 Neon (High)"));
        } finally {
            primaryServer.stop(0);
            backupServer.stop(0);
        }
    }

    @Test
    @DisplayName("Pass 5.1: callHostBridge and generateSolution preserve tokensUsed/promptTokens/completionTokens into DeepSeekResponse")
    void pass51_bridgeTokensPropagatedToDeepSeekResponse() throws Exception {
        String mockAgyJson = """
                {
                  "summary": "Implemented module",
                  "rationale": "Exact scope",
                  "scope_status": "SUFFICIENT",
                  "missing_files": [],
                  "files": []
                }
                """;
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String bridgeBody = mapper.writeValueAsString(java.util.Map.of(
                "exitCode", 0,
                "stdout", mockAgyJson,
                "stderr", "",
                "tokensUsed", 28450,
                "promptTokens", 24000,
                "completionTokens", 4450,
                "cachedTokens", 12000
        ));

        com.sun.net.httpserver.HttpServer bridgeServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        bridgeServer.createContext("/execute-agy", exchange -> {
            byte[] bytes = bridgeBody.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        bridgeServer.start();

        try {
            String url = "http://127.0.0.1:" + bridgeServer.getAddress().getPort() + "/execute-agy";
            client.configureBridgeForTesting(
                    java.util.List.of(url),
                    java.time.Duration.ofSeconds(2),
                    java.time.Duration.ofSeconds(5)
            );
            LocalAgyCliClient.ProcessResult res = client.callHostBridge(
                    "remotecli3", "Gemini 4 Neon (Medium)", "prompt", 180, 1, "task-tok");
            assertEquals(28450, res.tokensUsed());
            assertEquals(24000, res.promptTokens());
            assertEquals(4450, res.completionTokens());
            assertEquals(12000, res.cachedTokens());

            // Also verify end-to-end via generateSolution with a custom runner carrying bridge tokens
            client.setProcessRunner((cmd, timeout) -> res);
            TaskEntity task = new TaskEntity();
            task.setId(UUID.randomUUID());
            task.setTitle("Token accounting task");
            task.setCynefinDomain("clear");
            task.setFileScope("[]");
            DeepSeekResponse parsed = client.generateSolution(task, "", null, null);
            assertEquals(24000, parsed.promptTokens());
            assertEquals(4450, parsed.completionTokens());
            assertEquals(12000, parsed.cachedTokens());
        } finally {
            bridgeServer.stop(0);
        }
    }
}
