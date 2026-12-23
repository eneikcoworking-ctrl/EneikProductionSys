package com.eneik.production.services.worker.agy;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.services.settings.SystemSettingsService;
import com.eneik.production.services.worker.deepseek.DeepSeekApiClient;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.security.AgyWorkerSecurityGuard;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Sovereign Zero-Cost Local Agy CLI Client.
 * Invokes the local agy CLI binary under dedicated product worker profiles (remotecli3 or root).
 * Enforces Raz Deontic Gate (D006) preventing L1/L2 identity conscription,
 * and parses output via LocalAgyOutputParser with Popperian Anti-Truncation Gate (D008).
 */
@Component
public class LocalAgyCliClient {

    private static final Logger log = LoggerFactory.getLogger(LocalAgyCliClient.class);

    private final LocalAgyCommandBuilder commandBuilder;
    private final LocalAgyOutputParser outputParser;
    private final SystemSettingsService settingsService;
    private ProcessRunner processRunner;
    private boolean customRunnerSet = false;
    private static final int STREAM_READER_POOL_SIZE = 8;
    private static final AtomicInteger STREAM_READER_SEQ = new AtomicInteger(1);
    private static final int DEFAULT_BRIDGE_CONNECT_TIMEOUT_SECONDS = 5;
    private static final int DEFAULT_BRIDGE_EXECUTION_TIMEOUT_SECONDS = 360;
    private static final int DEFAULT_BRIDGE_READ_TIMEOUT_BUFFER_SECONDS = 60;
    private final ExecutorService streamReaderPool = Executors.newFixedThreadPool(STREAM_READER_POOL_SIZE, r -> {
        Thread thread = new Thread(r, "local-agy-stream-reader-" + STREAM_READER_SEQ.getAndIncrement());
        thread.setDaemon(true);
        return thread;
    });
    private volatile java.time.Duration bridgeConnectTimeout = java.time.Duration.ofSeconds(
            parsePositiveIntEnv("SOVEREIGN_HOST_BRIDGE_CONNECT_TIMEOUT_SECONDS", DEFAULT_BRIDGE_CONNECT_TIMEOUT_SECONDS)
    );
    private volatile java.time.Duration bridgeReadTimeoutOverride = parseOptionalDurationSecondsEnv("SOVEREIGN_HOST_BRIDGE_READ_TIMEOUT_SECONDS");
    private volatile java.net.http.HttpClient sharedHttpClient = java.net.http.HttpClient.newBuilder()
            .connectTimeout(bridgeConnectTimeout)
            .build();
    private volatile List<String> bridgeUrls = List.of(
            System.getenv().getOrDefault("SOVEREIGN_HOST_BRIDGE_URL", "http://host.docker.internal:8095/execute-agy"),
            "http://172.17.0.1:8095/execute-agy",
            "http://127.0.0.1:8095/execute-agy"
    );

    @PreDestroy
    public void shutdown() {
        streamReaderPool.shutdownNow();
    }

    private static int parsePositiveIntEnv(String envName, int defaultValue) {
        String raw = System.getenv(envName);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static java.time.Duration parseOptionalDurationSecondsEnv(String envName) {
        String raw = System.getenv(envName);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? java.time.Duration.ofSeconds(parsed) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    void configureBridgeForTesting(List<String> urls, java.time.Duration connectTimeout, java.time.Duration readTimeout) {
        if (urls != null && !urls.isEmpty()) {
            this.bridgeUrls = List.copyOf(urls);
        }
        if (connectTimeout != null && !connectTimeout.isNegative() && !connectTimeout.isZero()) {
            this.bridgeConnectTimeout = connectTimeout;
            this.sharedHttpClient = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(connectTimeout)
                    .build();
        }
        this.bridgeReadTimeoutOverride = readTimeout;
    }

    java.time.Duration getBridgeConnectTimeout() {
        return bridgeConnectTimeout;
    }

    java.time.Duration resolveBridgeReadTimeout(int requestedTimeoutSeconds) {
        if (bridgeReadTimeoutOverride != null) {
            return bridgeReadTimeoutOverride;
        }
        int effectiveExecTimeout = Math.max(requestedTimeoutSeconds, DEFAULT_BRIDGE_EXECUTION_TIMEOUT_SECONDS);
        return java.time.Duration.ofSeconds(effectiveExecTimeout + DEFAULT_BRIDGE_READ_TIMEOUT_BUFFER_SECONDS);
    }

    @FunctionalInterface
    public interface ProcessRunner {
        ProcessResult run(List<String> command, int timeoutSeconds) throws IOException, InterruptedException;
    }

    public record ProcessResult(int exitCode, String stdout, String stderr,
                                int promptTokens, int completionTokens, int cachedTokens, int tokensUsed,
                                String actualModel) {
        public ProcessResult(int exitCode, String stdout, String stderr) {
            this(exitCode, stdout, stderr, 0, 0, 0, 0, null);
        }

        public ProcessResult(int exitCode, String stdout, String stderr,
                             int promptTokens, int completionTokens, int cachedTokens, int tokensUsed) {
            this(exitCode, stdout, stderr, promptTokens, completionTokens, cachedTokens, tokensUsed, null);
        }
    }

    public LocalAgyCliClient() {
        this(new LocalAgyCommandBuilder(), new LocalAgyOutputParser(), null);
    }

    @Autowired
    public LocalAgyCliClient(LocalAgyCommandBuilder commandBuilder,
                             LocalAgyOutputParser outputParser,
                             @Autowired(required = false) SystemSettingsService settingsService) {
        this.commandBuilder = commandBuilder != null ? commandBuilder : new LocalAgyCommandBuilder();
        this.outputParser = outputParser != null ? outputParser : new LocalAgyOutputParser();
        this.settingsService = settingsService;
        this.processRunner = this::defaultRunProcess;
    }

    public void setProcessRunner(ProcessRunner processRunner) {
        this.processRunner = processRunner;
        this.customRunnerSet = true;
    }

    /**
     * Resolves the configured execution user for local agy CLI worker execution.
     * Enforces Raz Deontic Gate: will fail if resolved user is remotecli or remotecli2.
     */
    public String resolveExecutionUser() {
        if (settingsService != null && settingsService.isKnownKey("worker_local_agy_user")) {
            String user = settingsService.effectiveValue("worker_local_agy_user");
            if (user != null && !user.isBlank()) {
                AgyWorkerSecurityGuard.validateWorkerExecutionUser(user);
                return user.trim();
            }
        }
        String envUser = System.getenv("WORKER_LOCAL_AGY_USER");
        if (envUser != null && !envUser.isBlank()) {
            AgyWorkerSecurityGuard.validateWorkerExecutionUser(envUser);
            return envUser.trim();
        }
        // Default product worker identity
        return "remotecli3";
    }

    /**
     * Generates code solution via local agy CLI.
     */
    public DeepSeekResponse generateSolution(TaskEntity task,
                                             String fileContentsContext,
                                             AccountEntity account,
                                             String reflectionFeedback) throws Exception {
        return generateSolution(task, fileContentsContext, account, reflectionFeedback, null);
    }

    /**
     * Generates code solution via local agy CLI with dynamic Role Charter and Memorilla (K=16) context.
     */
    public DeepSeekResponse generateSolution(TaskEntity task,
                                             String fileContentsContext,
                                             AccountEntity account,
                                             String reflectionFeedback,
                                             String workerDoctrineContext) throws Exception {
        return generateSolution(task, fileContentsContext, account, reflectionFeedback, workerDoctrineContext, resolveTaskAttempt(task));
    }

    /**
     * Generates code solution via local agy CLI with explicit attempt number for real model escalation.
     */
    public DeepSeekResponse generateSolution(TaskEntity task,
                                             String fileContentsContext,
                                             AccountEntity account,
                                             String reflectionFeedback,
                                             String workerDoctrineContext,
                                             int attempt) throws Exception {
        int effectiveAttempt = Math.max(1, attempt);
        String executionUser;
        if (account != null && account.getName() != null && account.getName().trim().startsWith("remotecli")) {
            executionUser = account.getName().trim();
        } else {
            executionUser = resolveExecutionUser();
        }
        AgyWorkerSecurityGuard.validateWorkerExecutionUser(executionUser);

        String cynefin = task != null ? task.getCynefinDomain() : "complicated";
        String model = commandBuilder.resolveModel(cynefin, effectiveAttempt);
        String taskId = task != null && task.getId() != null ? task.getId().toString() : "";

        String fullPrompt = buildAgyPrompt(task, fileContentsContext, reflectionFeedback, workerDoctrineContext);
        List<String> command = commandBuilder.buildCommand(
                executionUser,
                commandBuilder.resolveBinaryPath(executionUser),
                model,
                fullPrompt
        );

        log.info("LocalAgyCliClient: Executing agy under [{}] with model [{}] (attempt={}) for task {}",
                executionUser, model, effectiveAttempt, taskId.isEmpty() ? "unknown" : taskId);

        ProcessResult result;
        String binaryPath = commandBuilder.resolveBinaryPath(executionUser);
        boolean localBinaryExists = new File(binaryPath).canExecute();

        if (customRunnerSet || localBinaryExists) {
            try {
                result = processRunner.run(command, LocalAgyCommandBuilder.DEFAULT_TIMEOUT_SECONDS);
            } catch (IOException e) {
                if (!customRunnerSet && e.getMessage() != null && e.getMessage().contains("No such file")) {
                    log.info("Local binary not executable, falling back to host bridge for task {}", taskId.isEmpty() ? "unknown" : taskId);
                    result = callHostBridge(executionUser, model, fullPrompt, LocalAgyCommandBuilder.DEFAULT_TIMEOUT_SECONDS, effectiveAttempt, taskId);
                } else {
                    throw e;
                }
            }
        } else {
            log.info("Local binary {} absent or not executable; executing agy via Host Bridge for task {}",
                    binaryPath, taskId.isEmpty() ? "unknown" : taskId);
            result = callHostBridge(executionUser, model, fullPrompt, LocalAgyCommandBuilder.DEFAULT_TIMEOUT_SECONDS, effectiveAttempt, taskId);
        }

        if (result.exitCode() != 0) {
            log.error("LocalAgyCliClient: process failed with exit code {}. Stderr: {}",
                    result.exitCode(), result.stderr());
            throw new IOException("Local agy CLI process failed (exit " + result.exitCode() + "): " + result.stderr());
        }

        String stdout = result.stdout();
        if (stdout == null || stdout.isBlank()) {
            throw new IOException("Local agy CLI returned empty stdout");
        }

        int promptTokens = Math.max(0, result.promptTokens());
        int completionTokens = Math.max(0, result.completionTokens());
        int cachedTokens = Math.max(0, result.cachedTokens());
        int tokensUsed = Math.max(0, result.tokensUsed());
        if (promptTokens == 0 && completionTokens == 0 && tokensUsed > 0) {
            promptTokens = tokensUsed;
        }
        String effectiveModel = (result.actualModel() != null && !result.actualModel().isBlank())
                ? result.actualModel()
                : model;
        return outputParser.parse(stdout, effectiveModel, cachedTokens, promptTokens, completionTokens);
    }

    public static int resolveTaskAttempt(TaskEntity task) {
        if (task == null || task.getPayload() == null) {
            return 1;
        }
        int fromAttemptNumber = task.getPayload().path("attempt_number").asInt(0);
        int fromRecovery = task.getPayload().path("recovery_attempts").asInt(0);
        return Math.max(1, Math.max(fromAttemptNumber, fromRecovery + 1));
    }

    ProcessResult callHostBridge(String executionUser, String model, String prompt, int timeoutSeconds) throws IOException {
        return callHostBridge(executionUser, model, prompt, timeoutSeconds, 1, null);
    }

    ProcessResult callHostBridge(String executionUser,
                                 String model,
                                 String prompt,
                                 int timeoutSeconds,
                                 int attempt,
                                 String taskId) throws IOException {
        int effectivePayloadTimeoutSeconds = Math.max(timeoutSeconds, DEFAULT_BRIDGE_EXECUTION_TIMEOUT_SECONDS);
        int effectiveAttempt = Math.max(1, attempt);
        java.time.Duration effectiveReadTimeout = resolveBridgeReadTimeout(timeoutSeconds);
        String jsonPayload;
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            java.util.Map<String, Object> req = new java.util.LinkedHashMap<>();
            req.put("user", executionUser);
            req.put("model", model);
            req.put("attempt", effectiveAttempt);
            // LocalAgyCommandBuilder.resolveModel(cynefin, effectiveAttempt) already applied the
            // attempt >= 2 rung shift on the Java side; tell the bridge not to double-shift.
            req.put("escalate", false);
            req.put("modelPreEscalated", true);
            if (taskId != null && !taskId.isBlank()) {
                req.put("taskId", taskId);
            }
            req.put("prompt", prompt);
            req.put("timeoutSeconds", effectivePayloadTimeoutSeconds);
            jsonPayload = mapper.writeValueAsString(req);
        } catch (Exception e) {
            throw new IOException("Failed to serialize host bridge request: " + e.getMessage(), e);
        }

        java.net.http.HttpClient httpClient = this.sharedHttpClient;

        IOException lastException = null;
        for (String url : this.bridgeUrls) {
            try {
                java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                        .uri(java.net.URI.create(url))
                        .timeout(effectiveReadTimeout)
                        .header("Content-Type", "application/json; charset=utf-8")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonPayload, StandardCharsets.UTF_8))
                        .build();

                java.net.http.HttpResponse<String> response = httpClient.send(request, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() == 403) {
                    throw new com.eneik.production.services.worker.worktree.ExclusionaryReasonViolationException(
                            "Raz Deontic Gate Violation (D006) from Bridge: " + response.body()
                    );
                }

                if (response.statusCode() == 200) {
                    com.fasterxml.jackson.databind.JsonNode root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
                    int exitCode = root.has("exitCode") ? root.get("exitCode").asInt() : 0;
                    String stdout = root.has("stdout") ? root.get("stdout").asText() : "";
                    String stderr = root.has("stderr") ? root.get("stderr").asText() : "";
                    int tokensUsed = root.has("tokensUsed") ? Math.max(0, root.get("tokensUsed").asInt(0)) : 0;
                    int promptTokens = root.has("promptTokens") ? Math.max(0, root.get("promptTokens").asInt(0)) : 0;
                    int completionTokens = root.has("completionTokens") ? Math.max(0, root.get("completionTokens").asInt(0)) : 0;
                    int cachedTokens = root.has("cachedTokens") ? Math.max(0, root.get("cachedTokens").asInt(0)) : 0;
                    String actualModel = extractActualModelFromBridgeResponse(root);
                    return new ProcessResult(exitCode, stdout, stderr, promptTokens, completionTokens, cachedTokens, tokensUsed, actualModel);
                }

                // 503 (operator pause / Quota Governor) and 429 (task token cap / quota exhausted) are
                // authoritative policy decisions from the live bridge — do NOT retry backup IPs.
                if (response.statusCode() == 503 || response.statusCode() == 429) {
                    throw new BridgePolicyRejectionException(
                            "Host bridge policy rejection HTTP " + response.statusCode() + ": " + response.body()
                    );
                }

                throw new IOException("Host bridge returned HTTP " + response.statusCode() + ": " + response.body());
            } catch (com.eneik.production.services.worker.worktree.ExclusionaryReasonViolationException d006) {
                throw d006;
            } catch (BridgePolicyRejectionException policyRejection) {
                throw policyRejection;
            } catch (java.net.http.HttpConnectTimeoutException e) {
                log.warn("Connect timeout ({}ms) reaching bridge at {}; trying next backup endpoint: {}",
                        bridgeConnectTimeout.toMillis(), url, e.getMessage());
                lastException = e;
            } catch (java.net.http.HttpTimeoutException e) {
                log.error("Read timeout ({}s) waiting for accepted /execute-agy at {}; suppressing failover to backup bridge IPs to prevent duplicate execution: {}",
                        effectiveReadTimeout.toSeconds(), url, e.getMessage());
                throw new IOException("Sovereign Host Bridge read timeout at " + url
                        + " (request already accepted; failover to backup IPs suppressed): " + e.getMessage(), e);
            } catch (IOException e) {
                log.warn("Attempt to connect to bridge at {} failed: {}", url, e.getMessage());
                lastException = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Bridge request interrupted", e);
            }
        }

        throw new IOException("All Sovereign Host Bridge endpoints failed. Last error: " + (lastException != null ? lastException.getMessage() : "unknown"), lastException);
    }

    static String extractActualModelFromBridgeResponse(com.fasterxml.jackson.databind.JsonNode root) {
        if (root == null) {
            return null;
        }
        String modelUsed = root.path("modelUsed").asText("").trim();
        if (!modelUsed.isEmpty()) {
            return modelUsed;
        }
        String provider = root.path("provider").asText("").trim();
        if (provider.isEmpty()) {
            return null;
        }
        int colon = provider.indexOf(':');
        if (colon >= 0 && colon + 1 < provider.length()) {
            String stripped = provider.substring(colon + 1).trim();
            return stripped.isEmpty() ? null : stripped;
        }
        return provider;
    }

    static final class BridgePolicyRejectionException extends IOException {
        BridgePolicyRejectionException(String message) {
            super(message);
        }
    }

    public String buildAgyPrompt(TaskEntity task, String fileContentsContext, String reflectionFeedback) {
        return buildAgyPrompt(task, fileContentsContext, reflectionFeedback, null);
    }

    public String buildAgyPrompt(TaskEntity task, String fileContentsContext, String reflectionFeedback, String workerDoctrineContext) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are an autonomous sovereign coding agent operating within EneikProductionSys.\n");
        sb.append("## DEONTIC BOUNDARY (JOSEPH RAZ D006):\n");
        sb.append("You must ONLY modify files within the declared fileScope. Modifying or creating any other file is strictly forbidden.\n\n");

        if (task != null) {
            if (task.getRole() != null) {
                sb.append("### ACTIVE ROLE IDENTITY (BARCAN-TAG)\n");
                sb.append("Role Tag: ").append(task.getRole().getTag()).append("\n");
                if (task.getRole().getDescription() != null && !task.getRole().getDescription().isBlank()) {
                    sb.append("Role Description: ").append(task.getRole().getDescription()).append("\n");
                }
                sb.append("\n");
            }
            if (workerDoctrineContext != null && !workerDoctrineContext.isBlank()) {
                if (!workerDoctrineContext.contains("### ACTIVE ROLE CHARTER & MEMORILLA DOCTRINE MEMORY")) {
                    sb.append("### ACTIVE ROLE CHARTER & MEMORILLA DOCTRINE MEMORY (K=16)\n");
                }
                sb.append(workerDoctrineContext.stripTrailing()).append("\n\n");
            }
            sb.append("### TASK DEFINITION\n");
            sb.append("Title: ").append(task.getTitle()).append("\n");
            String scopeDisplay = task.getFileScope();
            if (scopeDisplay == null || scopeDisplay.isBlank() || "[]".equals(scopeDisplay.trim())) {
                scopeDisplay = "Product source tree (see REPOSITORY FILE TREE below; modifying .eneik/, .github/, or .env is strictly forbidden)";
            }
            sb.append("File Scope: ").append(scopeDisplay).append("\n");
            sb.append("Description & Acceptance Criteria:\n").append(task.getDescription()).append("\n\n");
            if (SystemSettingsService.isExternalUiOwnedProject(settingsService, task.getProject())) {
                sb.append(SystemSettingsService.EXTERNAL_UI_BOUNDARY_DIRECTIVE).append("\n");
            }
        } else if (workerDoctrineContext != null && !workerDoctrineContext.isBlank()) {
            sb.append(workerDoctrineContext.stripTrailing()).append("\n\n");
        }

        if (fileContentsContext != null && !fileContentsContext.isBlank()) {
            sb.append("### EXISTING FILES IN SCOPE:\n");
            sb.append(fileContentsContext).append("\n\n");
        }

        if (reflectionFeedback != null && !reflectionFeedback.isBlank()) {
            sb.append("### PREVIOUS ATTEMPT FEEDBACK (POPPER D008):\n");
            sb.append(reflectionFeedback).append("\n");
            sb.append("Fix the issues indicated above.\n\n");
        }

        sb.append("### REQUIRED JSON OUTPUT FORMAT\n");
        sb.append("You MUST return your answer STRICTLY as a single valid JSON object with the following schema:\n");
        sb.append("{\n");
        sb.append("  \"summary\": \"Brief explanation of changes\",\n");
        sb.append("  \"rationale\": \"Technical reasoning\",\n");
        sb.append("  \"scope_status\": \"SUFFICIENT\" or \"SCOPE_INSUFFICIENT\",\n");
        sb.append("  \"missing_files\": [],\n");
        sb.append("  \"files\": [\n");
        sb.append("    {\n");
        sb.append("      \"path\": \"relative/path/to/file\",\n");
        sb.append("      \"operation\": \"MODIFY\" or \"CREATE\",\n");
        sb.append("      \"mode\": \"FULL_CONTENT\" or \"PATCH_BLOCKS\",\n");
        sb.append("      \"content\": \"Full file content if mode=FULL_CONTENT\",\n");
        sb.append("      \"patch_blocks\": [\n");
        sb.append("        { \"search\": \"exact lines to find\", \"replace\": \"exact replacement lines\" }\n");
        sb.append("      ]\n");
        sb.append("    }\n");
        sb.append("  ]\n");
        sb.append("}\n");
        sb.append("IMPORTANT: Do NOT use lazy truncation markers like '// ... rest of code' or '/* ... */'. Provide complete, executable code.\n");

        return sb.toString();
    }

    private ProcessResult defaultRunProcess(List<String> command, int timeoutSeconds) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(false);

        Process process = pb.start();

        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();

        Future<?> outFuture = streamReaderPool.submit(() -> readStream(process.getInputStream(), stdout));
        Future<?> errFuture = streamReaderPool.submit(() -> readStream(process.getErrorStream(), stderr));

        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            outFuture.cancel(true);
            errFuture.cancel(true);
            throw new IOException("Local agy CLI process timed out after " + timeoutSeconds + " seconds");
        }

        try {
            outFuture.get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            outFuture.cancel(true);
        }
        try {
            errFuture.get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            errFuture.cancel(true);
        }

        int exitCode = process.exitValue();
        return new ProcessResult(exitCode, stdout.toString(), stderr.toString());
    }

    private void readStream(java.io.InputStream is, StringBuilder target) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                target.append(line).append("\n");
            }
        } catch (IOException ignored) {
        }
    }
}
