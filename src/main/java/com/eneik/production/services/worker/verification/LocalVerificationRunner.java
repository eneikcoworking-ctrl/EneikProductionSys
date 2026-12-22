package com.eneik.production.services.worker.verification;

import com.eneik.production.models.persistence.TaskEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Popperian Falsification Gate (D008), Dennett's Blind Arbiter, and Goldman's
 * Level of Abstraction Lock (D010) enforcing zero-stub reality across worktree tasks.
 * Holds a global host semaphore Semaphore(1) to strictly isolate Hetzner host memory (RAM <= 1.2 GiB).
 * LLM synthesizer has NO authority to choose check commands or skip severe tests.
 */
@Component
public class LocalVerificationRunner {

    private static final Logger log = LoggerFactory.getLogger(LocalVerificationRunner.class);

    // Hetzner host invariant: strictly one compiler container running at any point in time
    public static final Semaphore HOST_VERIFICATION_SEMAPHORE = new Semaphore(1);

    private static final int TIMEOUT_SECONDS = 300; // 5 minutes max
    private final java.net.http.HttpClient sharedHttpClient = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(3))
            .build();

    private final SimulationStubDetector stubDetector;

    @Autowired(required = false)
    private com.eneik.production.services.settings.SystemSettingsService settingsService;

    public LocalVerificationRunner() {
        this(new SimulationStubDetector());
    }

    @Autowired
    public LocalVerificationRunner(SimulationStubDetector stubDetector) {
        this.stubDetector = stubDetector != null ? stubDetector : new SimulationStubDetector();
    }

    public void setSettingsService(com.eneik.production.services.settings.SystemSettingsService settingsService) {
        this.settingsService = settingsService;
    }

    private boolean isExternalUiOwned(TaskEntity task) {
        return task != null && com.eneik.production.services.settings.SystemSettingsService.isExternalUiOwnedProject(settingsService, task.getProject());
    }

    /**
     * Executes Popperian severe verification test on worktree under Semaphore(1) protection,
     * followed by Goldman D010 philosophical audit against stubs and simulacra.
     */
    public VerificationResult runVerification(Path worktreePath, TaskEntity task) {
        if (task != null && (task.isWishlistCompiler() || task.isCarrier())) {
            log.info("LocalVerificationRunner: Carrier/compiler task detected for {}, skipping verification", task.getId());
            return VerificationResult.success(0, "Carrier/compiler task — skipped Maven build");
        }

        if (task != null && isNonJavaAssetOrContractScope(worktreePath, task.getFileScope())) {
            log.info("LocalVerificationRunner: Non-Java contract/asset scope {} detected for {}, skipping Maven build", task.getFileScope(), task.getId());
            VerificationResult stubAudit = auditWorktreeAgainstSimulacra(worktreePath, task);
            if (!stubAudit.passed()) {
                return stubAudit;
            }
            return VerificationResult.success(0, "Contract/asset scope verified clean");
        }

        log.info("Popper Severe Test D008: acquiring host verification semaphore (available: {})...",
                HOST_VERIFICATION_SEMAPHORE.availablePermits());

        // Alvin Goldman Level of Abstraction Lock (D010): Strict conjugated build step compiling Svelte to static/index.html.
        // Pass 3 (Stage 1): Broken frontend build MUST fail honestly (zero synthesizeStaticHtmlFromSvelte fake HTML).
        // Mechanism #13 (4C): Skip UI sync for projects whose UI is externally owned by aesthetic-master.
        if (isExternalUiOwned(task)) {
            log.info("Mechanism #13 (4C): Skipping compileAndSyncFrontendStrict for external-UI-owned project {}",
                    task.getProject() != null ? task.getProject().getName() : "unknown");
        } else {
            VerificationResult frontendResult = compileAndSyncFrontendStrict(worktreePath);
            if (!frontendResult.passed()) {
                return frontendResult;
            }
        }

        boolean acquired = false;
        try {
            acquired = HOST_VERIFICATION_SEMAPHORE.tryAcquire(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!acquired) {
                log.error("Popper Severe Test: timeout acquiring host verification semaphore after {}s", TIMEOUT_SECONDS);
                return VerificationResult.failure(124, "Timed out waiting for host verification semaphore", "SEMAPHORE_TIMEOUT");
            }

            log.info("Host semaphore acquired. Running blind arbitration for task {} in {}",
                    task != null ? task.getId() : "null", worktreePath);

            List<String> targetCommand = resolveArbiterCommand(worktreePath, task);
            VerificationResult result = executeInIsolatedContainer(worktreePath, targetCommand);

            if (result.passed()) {
                VerificationResult stubAudit = auditWorktreeAgainstSimulacra(worktreePath, task);
                if (!stubAudit.passed()) {
                    return stubAudit;
                }
            }

            return result;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return VerificationResult.failure(130, "Verification interrupted", "INTERRUPTED");
        } finally {
            if (acquired) {
                HOST_VERIFICATION_SEMAPHORE.release();
                log.info("Released host verification semaphore (available: {})", HOST_VERIFICATION_SEMAPHORE.availablePermits());
            }
        }
    }

    /**
     * Goldman Level of Abstraction Lock (D010):
     * Audits modified files in task scope against cardboard stubs, fake domains, and 1x1 pixels.
     */
    public VerificationResult auditWorktreeAgainstSimulacra(Path worktreePath, TaskEntity task) {
        if (worktreePath == null || !Files.isDirectory(worktreePath) || stubDetector == null) {
            return VerificationResult.success(0, "Stub audit skipped: no worktree");
        }
        List<String> filesToCheck = new ArrayList<>();
        String scope = task != null ? task.getFileScope() : null;
        if (scope != null && !scope.isBlank()) {
            String clean = scope.replace('[', ' ').replace(']', ' ').replace('"', ' ').replace('\'', ' ').trim();
            for (String part : clean.split("[,\\r\\n]+")) {
                String relPath = part.trim();
                if (!relPath.isEmpty()) {
                    filesToCheck.add(relPath);
                }
            }
        }
        if (filesToCheck.isEmpty()) {
            try {
                ProcessBuilder pb = new ProcessBuilder("git", "diff", "--name-only", "HEAD~1");
                pb.directory(worktreePath.toFile());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                try (var r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        line = line.trim();
                        if (!line.isEmpty()) filesToCheck.add(line);
                    }
                }
                p.waitFor();
            } catch (Exception ignored) {
            }
        }
        if (filesToCheck.isEmpty()) {
            return VerificationResult.success(0, "Stub audit clean");
        }
        for (String relPath : filesToCheck) {
            Path filePath = worktreePath.resolve(relPath).normalize();
            if (Files.isRegularFile(filePath) && !relPath.contains("SimulationStubDetector")) {
                try {
                    String content = Files.readString(filePath, StandardCharsets.UTF_8);
                    SimulationStubDetector.StubAuditReport report = stubDetector.auditArtifact(content, relPath);
                    if (report.hasSimulacra()) {
                        log.warn("Goldman D010 Gate REJECTED task {} due to simulacra in {}: {}",
                                task != null ? task.getId() : "null", relPath, report.detectedSimulacra());
                        return VerificationResult.failure(101,
                                "Goldman Level of Abstraction Lock (D010): Simulacra/Stub detected in " + relPath + ": " + report.detectedSimulacra(),
                                "D010_SIMULACRA_DETECTED: " + report.detectedSimulacra().get(0));
                    }
                } catch (Exception e) {
                    log.debug("Stub audit could not read {}: {}", relPath, e.getMessage());
                }
            }
        }

        // ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK (D010): Verify static/index.html is not decoupled from App.svelte
        // Mechanism #13 (4C): Skip abstraction lock on static/index.html when UI is externally owned by aesthetic-master.
        if (!isExternalUiOwned(task)) {
            VerificationResult abstractionLock = verifyLevelOfAbstractionLock(worktreePath);
            if (!abstractionLock.passed()) {
                return abstractionLock;
            }
        } else {
            log.info("Mechanism #13 (4C): Skipping verifyLevelOfAbstractionLock on static/index.html for external-UI-owned project {}",
                    task.getProject() != null ? task.getProject().getName() : "unknown");
        }

        return VerificationResult.success(0, "Goldman D010 Gate: Verified clean of simulacra");
    }

    /**
     * Blind Arbiter (Homuncular Functionalism):
     * Deterministically derives verification command from project nature and target classes.
     * The LLM synthesizer has ZERO authority to change or skip this command.
     */
    public List<String> resolveArbiterCommand(Path worktreePath, TaskEntity task) {
        if (worktreePath == null) {
            return List.of("mvn", "test");
        }

        if (Files.exists(worktreePath.resolve("pom.xml"))) {
            List<String> cmd = new ArrayList<>(Arrays.asList("mvn", "test"));
            if (!requiresFullMavenSuite(task)) {
                String targetTest = extractTargetTest(task);
                if (targetTest != null && !targetTest.isBlank()) {
                    cmd.add("-Dtest=" + targetTest);
                    // Pass 3 (Stage 1): -DfailIfNoTests=false is FORBIDDEN (Popper D008).
                    // If a targeted test does not exist or runs 0 tests, Maven must fail honestly.
                }
            }
            return cmd;
        }

        if (Files.exists(worktreePath.resolve("package.json"))) {
            return List.of("npm", "test", "--", "--run");
        }

        if (hasPythonProjectFiles(worktreePath)) {
            return List.of("pytest", "-q");
        }

        // Generic fallback check
        return List.of("mvn", "test");
    }

    /**
     * Pass 5 (live calibration fix): Detects Python worktrees even when a task only writes stdlib
     * Python + tests (e.g. sqlite3) without a root requirements.txt / pyproject.toml yet, preventing
     * false fallback to `mvn test` on non-Java repos.
     */
    static boolean hasPythonProjectFiles(Path worktreePath) {
        if (worktreePath == null || !Files.isDirectory(worktreePath)) {
            return false;
        }
        if (Files.exists(worktreePath.resolve("requirements.txt"))
                || Files.exists(worktreePath.resolve("pytest.ini"))
                || Files.exists(worktreePath.resolve("pyproject.toml"))) {
            return true;
        }
        try (var stream = Files.walk(worktreePath, 4)) {
            return stream.anyMatch(p -> {
                if (!Files.isRegularFile(p)) {
                    return false;
                }
                Path rel = worktreePath.relativize(p);
                for (Path part : rel) {
                    String seg = part.toString();
                    if (".git".equals(seg) || ".eneik".equals(seg) || "node_modules".equals(seg)
                            || "target".equals(seg) || ".venv".equals(seg) || "__pycache__".equals(seg)) {
                        return false;
                    }
                }
                return p.getFileName().toString().endsWith(".py");
            });
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Pass 3 (Stage 1): Selects the isolated verification Docker image matching the real project stack
     * (Java / Node / Python) instead of hardcoding maven:3.9.9-eclipse-temurin-21 for every stack.
     */
    public String resolveDockerImage(Path worktreePath, List<String> buildCommand) {
        if (buildCommand != null && !buildCommand.isEmpty()) {
            String bin = buildCommand.get(0).toLowerCase(java.util.Locale.ROOT);
            if ("npm".equals(bin) || "npx".equals(bin) || "node".equals(bin) || "vitest".equals(bin)) {
                return "node:20-alpine";
            }
            if ("pytest".equals(bin) || "python".equals(bin) || "python3".equals(bin)) {
                return "python:3.12-slim";
            }
            if ("mvn".equals(bin) || "./mvnw".equals(bin)) {
                return "maven:3.9.9-eclipse-temurin-21";
            }
        }
        if (worktreePath != null) {
            if (Files.exists(worktreePath.resolve("pom.xml"))) {
                return "maven:3.9.9-eclipse-temurin-21";
            }
            if (Files.exists(worktreePath.resolve("package.json"))) {
                return "node:20-alpine";
            }
            if (hasPythonProjectFiles(worktreePath)) {
                return "python:3.12-slim";
            }
        }
        return "maven:3.9.9-eclipse-temurin-21";
    }

    private static boolean requiresFullMavenSuite(TaskEntity task) {
        if (task == null) {
            return false;
        }
        String scope = task.getFileScope() != null ? task.getFileScope().toLowerCase(java.util.Locale.ROOT) : "";
        if (scope.contains("db/migration")
                || scope.contains("application.properties")
                || scope.contains("application.yml")
                || scope.contains("application.yaml")
                || scope.contains("pom.xml")) {
            return true;
        }
        String title = task.getTitle() != null ? task.getTitle().toLowerCase(java.util.Locale.ROOT) : "";
        return title.contains("main_ci_recovery")
                || title.contains("main-repair")
                || title.contains("mainbranchtestsuite")
                || title.contains("flyway")
                || title.contains("ci green");
    }

    /**
     * Builds and executes docker command with strict cgroup limits (-m 1200m --cpus 1.5).
     * If docker daemon is not accessible, falls back gracefully to host execution under the same semaphore.
     */
    public VerificationResult executeInIsolatedContainer(Path worktreePath, List<String> buildCommand) {
        boolean dockerAvailable = isDockerAvailable();
        String dockerImage = resolveDockerImage(worktreePath, buildCommand);

        List<String> fullCmd = new ArrayList<>();
        if (dockerAvailable) {
            fullCmd.addAll(Arrays.asList(
                    "docker", "run", "--rm",
                    "--memory=1200m",
                    "--memory-swap=1600m",
                    "--cpus=1.5",
                    "-v", worktreePath.toAbsolutePath().normalize().toString() + ":/workspace",
                    "-w", "/workspace",
                    dockerImage
            ));
            fullCmd.addAll(buildCommand);
        } else {
            VerificationResult bridgeResult = tryVerifyViaHostBridge(worktreePath, buildCommand, dockerImage);
            if (bridgeResult != null) {
                return bridgeResult;
            }
            // Local fallback execution (maintaining semaphore protection)
            fullCmd.addAll(buildCommand);
        }

        log.info("Executing verification command (image={}): {}", dockerImage, fullCmd);
        return runProcess(worktreePath, fullCmd, TIMEOUT_SECONDS, true);
    }

    /**
     * Pass 3 (Stage 1): Only pure documentation / license files may skip test execution.
     * Code, .sql migrations, resources, Python, Node/TS/Svelte, HTML/CSS/JSON NEVER skip tests.
     */
    boolean isNonJavaAssetOrContractScope(Path worktreePath, String rawScope) {
        if (rawScope == null || rawScope.isBlank()) {
            return false;
        }
        String clean = rawScope.replace('[', ' ').replace(']', ' ').replace('"', ' ').replace('\'', ' ').trim();
        if (clean.isEmpty()) {
            return false;
        }
        for (String part : clean.split("[,\\r\\n]+")) {
            String p = part.trim().toLowerCase(java.util.Locale.ROOT);
            if (p.isEmpty()) continue;
            // Pure documentation/license files only; every code/config/resource/SQL/frontend file triggers tests
            boolean pureDoc = p.endsWith(".md") || p.endsWith(".txt") || p.equals("license") || p.endsWith("/license");
            if (!pureDoc) {
                return false;
            }
        }
        return true;
    }

    private VerificationResult tryVerifyViaHostBridge(Path worktreePath, List<String> buildCommand, String dockerImage) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var reqNode = mapper.createObjectNode();
            reqNode.put("worktreePath", worktreePath.toAbsolutePath().normalize().toString());
            reqNode.put("image", dockerImage);
            var cmdArr = reqNode.putArray("command");
            for (String c : buildCommand) {
                cmdArr.add(c);
            }
            java.net.http.HttpClient client = this.sharedHttpClient;
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("http://host.docker.internal:8095/verify-worktree"))
                    .header("Content-Type", "application/json")
                    .timeout(java.time.Duration.ofSeconds(TIMEOUT_SECONDS))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(reqNode)))
                    .build();
            java.net.http.HttpResponse<String> response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200 || response.statusCode() == 500) {
                var body = mapper.readTree(response.body());
                int exitCode = body.path("exitCode").asInt(1);
                String output = body.path("output").asText("");
                return evaluateTestExecutionOutcome(exitCode, output, true);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public List<String> buildDockerCommandTokens(Path worktreePath, List<String> buildCommand) {
        String dockerImage = resolveDockerImage(worktreePath, buildCommand);
        List<String> tokens = new ArrayList<>(Arrays.asList(
                "docker", "run", "--rm",
                "--memory=1200m",
                "--memory-swap=1600m",
                "--cpus=1.5",
                "-v", worktreePath.toAbsolutePath().normalize().toString() + ":/workspace",
                "-w", "/workspace",
                dockerImage
        ));
        tokens.addAll(buildCommand);
        return tokens;
    }

    private VerificationResult runProcess(Path workDir, List<String> command, int timeoutSeconds, boolean enforceNonZeroTests) {
        StringBuilder output = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(command)
                    .directory(workDir.toFile())
                    .redirectErrorStream(true);

            Process process = pb.start();

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append("\n");
                }
            }

            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                log.error("Process timed out after {}s: {}", timeoutSeconds, command);
                return VerificationResult.failure(124, output.toString(), "COMMAND_TIMEOUT");
            }

            return evaluateTestExecutionOutcome(process.exitValue(), output.toString(), enforceNonZeroTests);
        } catch (Exception e) {
            log.error("Failed to execute verification process {}: {}", command, e.getMessage());
            return VerificationResult.failure(1, output.toString() + "\n" + e.getMessage(), "EXECUTION_EXCEPTION: " + e.getMessage());
        }
    }

    public record TestCounts(int testsRun, int testsPassed, int testsFailed, int testsSkipped) {}

    /**
     * Pass 3 (Stage 1): Deterministic parser for Surefire (Maven), pytest, and Vitest/Jest test counts.
     */
    public static TestCounts parseTestCounts(String output) {
        if (output == null || output.isBlank()) {
            return new TestCounts(0, 0, 0, 0);
        }
        // 1. Maven Surefire summary (prefer final Results block line, else last summary line)
        java.util.regex.Pattern surefire = java.util.regex.Pattern.compile(
                "Tests run:\\s*(\\d+),\\s*Failures:\\s*(\\d+),\\s*Errors:\\s*(\\d+),\\s*Skipped:\\s*(\\d+)");
        java.util.regex.Matcher m = surefire.matcher(output);
        boolean foundSurefire = false;
        int sfRun = 0, sfFail = 0, sfSkip = 0;
        int resultsIdx = output.lastIndexOf("Results:");
        if (resultsIdx >= 0) {
            java.util.regex.Matcher rm = surefire.matcher(output.substring(resultsIdx));
            if (rm.find()) {
                sfRun = Integer.parseInt(rm.group(1));
                sfFail = Integer.parseInt(rm.group(2)) + Integer.parseInt(rm.group(3));
                sfSkip = Integer.parseInt(rm.group(4));
                foundSurefire = true;
            }
        }
        if (!foundSurefire) {
            while (m.find()) {
                sfRun = Integer.parseInt(m.group(1));
                sfFail = Integer.parseInt(m.group(2)) + Integer.parseInt(m.group(3));
                sfSkip = Integer.parseInt(m.group(4));
                foundSurefire = true;
            }
        }
        if (foundSurefire) {
            int passed = Math.max(0, sfRun - sfFail - sfSkip);
            return new TestCounts(sfRun, passed, sfFail, sfSkip);
        }

        // 2. pytest summary (e.g. "5 passed, 1 failed in 0.42s" or "no tests ran in 0.01s")
        if (output.toLowerCase(java.util.Locale.ROOT).contains("no tests ran")) {
            return new TestCounts(0, 0, 0, 0);
        }
        int pyPassed = extractLastInt(output, "(\\d+)\\s+passed");
        int pyFailed = extractLastInt(output, "(\\d+)\\s+failed") + extractLastInt(output, "(\\d+)\\s+error");
        int pySkipped = extractLastInt(output, "(\\d+)\\s+skipped");
        if (pyPassed > 0 || pyFailed > 0 || pySkipped > 0) {
            return new TestCounts(pyPassed + pyFailed + pySkipped, pyPassed, pyFailed, pySkipped);
        }

        // 3. Vitest / Jest summary (e.g. "Tests: 3 passed, 3 total" or "Tests  4 passed (4)")
        java.util.regex.Matcher vitest = java.util.regex.Pattern.compile(
                "Tests\\s+.*?(\\d+)\\s+passed", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(output);
        if (vitest.find()) {
            int p = Integer.parseInt(vitest.group(1));
            int f = extractLastInt(output, "Tests\\s+.*?(\\d+)\\s+failed");
            return new TestCounts(p + f, p, f, 0);
        }

        return new TestCounts(0, 0, 0, 0);
    }

    private static int extractLastInt(String text, String regex) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(regex, java.util.regex.Pattern.CASE_INSENSITIVE).matcher(text);
        int val = 0;
        while (matcher.find()) {
            val = Integer.parseInt(matcher.group(1));
        }
        return val;
    }

    /**
     * Pass 3 (Stage 1, Popper D008): Evaluates test runner exit code AND falsifiability (`testsRun > 0`).
     * Exit code 0 with 0 executed tests is NEVER a PASS — it is a falsification failure (`ZERO_TESTS_EXECUTED`).
     */
    public VerificationResult evaluateTestExecutionOutcome(int exitCode, String output, boolean enforceNonZeroTests) {
        TestCounts counts = parseTestCounts(output);
        if (exitCode != 0) {
            String signature = DuhemQuineDetector.extractErrorSignature(output);
            log.warn("Popper Severe Test FAILED (exit code {}, testsRun={}, testsFailed={}): {}",
                    exitCode, counts.testsRun(), counts.testsFailed(), signature);
            return VerificationResult.failureWithCounts(exitCode, output, signature,
                    counts.testsRun(), counts.testsPassed(), counts.testsFailed());
        }
        if (counts.testsFailed() > 0) {
            return VerificationResult.failureWithCounts(1, output,
                    "TEST_FAILURES_REPORTED: " + counts.testsFailed() + " failed",
                    counts.testsRun(), counts.testsPassed(), counts.testsFailed());
        }
        if (enforceNonZeroTests && counts.testsRun() <= 0) {
            log.warn("Popper Severe Test D008 REJECTED: exit code 0 but testsRun=0 (zero tests executed is not falsification)");
            return VerificationResult.failureWithCounts(103, output,
                    "ZERO_TESTS_EXECUTED: Popper D008 requires testsRun > 0; 0 tests ran is not falsification",
                    0, 0, 0);
        }
        log.info("Popper Severe Test PASSED (exit code 0, testsRun={}, testsPassed={})",
                counts.testsRun(), counts.testsPassed());
        return VerificationResult.successWithCounts(0, output,
                counts.testsRun(), counts.testsPassed(), counts.testsFailed(), false);
    }

    /**
     * Pass 3 (Stage 1, Popper Red-to-Green): Verifies that after the fix, tests actually ran (`testsRun > 0`),
     * all passed, AND either the baseline was red (failed test transitioned Red -> Green) or test coverage grew.
     */
    public VerificationResult verifyRedToGreen(VerificationResult beforeBaseline, VerificationResult afterFix) {
        if (afterFix == null || !afterFix.passed() || afterFix.testsRun() <= 0 || afterFix.testsFailed() > 0) {
            return VerificationResult.failureWithCounts(
                    afterFix != null ? (afterFix.exitCode() == 0 ? 103 : afterFix.exitCode()) : 1,
                    afterFix != null ? afterFix.output() : "",
                    afterFix != null && afterFix.errorSignature() != null
                            ? afterFix.errorSignature()
                            : "RED_TO_GREEN_FAILED: afterFix did not pass with testsRun > 0",
                    afterFix != null ? afterFix.testsRun() : 0,
                    afterFix != null ? afterFix.testsPassed() : 0,
                    afterFix != null ? afterFix.testsFailed() : 0);
        }
        boolean wasRed = beforeBaseline != null && (!beforeBaseline.passed() || beforeBaseline.testsFailed() > 0);
        boolean testCountGrew = beforeBaseline == null || afterFix.testsRun() > beforeBaseline.testsRun();
        if (!wasRed && !testCountGrew) {
            return VerificationResult.failureWithCounts(104, afterFix.output(),
                    "RED_TO_GREEN_NOT_DEMONSTRATED: neither a failing baseline test turned green nor did testsRun increase ("
                            + beforeBaseline.testsRun() + " -> " + afterFix.testsRun() + ")",
                    afterFix.testsRun(), afterFix.testsPassed(), afterFix.testsFailed());
        }
        return VerificationResult.successWithCounts(0, afterFix.output(),
                afterFix.testsRun(), afterFix.testsPassed(), afterFix.testsFailed(), true);
    }

    private boolean isDockerAvailable() {
        try {
            Process p = new ProcessBuilder("docker", "info").start();
            boolean ok = p.waitFor(5, TimeUnit.SECONDS);
            return ok && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private String extractTargetTest(TaskEntity task) {
        if (task == null || task.getFileScope() == null) {
            return null;
        }
        String scope = task.getFileScope();
        java.util.LinkedHashSet<String> testNames = new java.util.LinkedHashSet<>();
        for (String part : scope.split("[,\\s\"]+")) {
            String cleaned = part.replace("[", "").replace("]", "").replace("'", "").trim();
            if (cleaned.endsWith("Test.java")) {
                int lastSlash = Math.max(cleaned.lastIndexOf('/'), cleaned.lastIndexOf('\\'));
                String testName = lastSlash >= 0 ? cleaned.substring(lastSlash + 1) : cleaned;
                testNames.add(testName.replace(".java", ""));
            }
        }
        return testNames.isEmpty() ? null : String.join(",", testNames);
    }

    /**
     * Alvin Goldman Level of Abstraction Lock (D010, ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK):
     * Eliminates the build and delivery gap where Svelte components in frontend/src/App.svelte
     * are decoupled from static distribution in static/index.html.
     * Synchronizes and compiles the component interface into src/main/resources/static/index.html
     * so that client runtime (:8097) always serves the authentic Svelte frontend.
     */
    /**
     * Pass 3 (Stage 1): Strict frontend compilation and sync.
     * `synthesizeStaticHtmlFromSvelte` is permanently REMOVED: if a Svelte/frontend build fails
     * or only raw uncompiled Svelte source exists without a built index.html, returns honest FAIL.
     */
    public VerificationResult compileAndSyncFrontendStrict(Path worktreePath) {
        if (worktreePath == null || !Files.isDirectory(worktreePath)) {
            return VerificationResult.success(0, "No worktree");
        }

        Path appSvelte = worktreePath.resolve("frontend/src/App.svelte");
        Path frontendIndex = worktreePath.resolve("frontend/index.html");
        Path frontendPkg = worktreePath.resolve("frontend/package.json");

        if (!Files.exists(appSvelte) && !Files.exists(frontendIndex) && !Files.exists(frontendPkg)) {
            return VerificationResult.success(0, "No frontend sources present");
        }

        try {
            Path staticDir = worktreePath.resolve("src/main/resources/static");
            Files.createDirectories(staticDir);
            Path targetIndex = staticDir.resolve("index.html");

            // 1. If frontend/package.json exists, npm run build MUST succeed honestly — no silent fallback.
            if (Files.exists(frontendPkg)) {
                StringBuilder buildOut = new StringBuilder();
                Process p = new ProcessBuilder("npm", "run", "build")
                        .directory(worktreePath.resolve("frontend").toFile())
                        .redirectErrorStream(true)
                        .start();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        buildOut.append(line).append('\n');
                    }
                }
                boolean done = p.waitFor(60, TimeUnit.SECONDS);
                if (!done) {
                    p.destroyForcibly();
                    return VerificationResult.failure(124, buildOut.toString(),
                            "FRONTEND_BUILD_TIMEOUT: npm run build timed out");
                }
                if (p.exitValue() != 0) {
                    return VerificationResult.failure(p.exitValue(), buildOut.toString(),
                            "FRONTEND_BUILD_FAILED: npm run build exited with code " + p.exitValue());
                }
                Path distIndex = worktreePath.resolve("frontend/dist/index.html");
                if (!Files.exists(distIndex)) {
                    return VerificationResult.failure(105, buildOut.toString(),
                            "FRONTEND_BUILD_MISSING_DIST: npm run build succeeded but frontend/dist/index.html is missing");
                }
                String distHtml = cleanseAndEnforceInstitutionalIntegrity(Files.readString(distIndex, StandardCharsets.UTF_8));
                Files.writeString(targetIndex, distHtml, StandardCharsets.UTF_8);
                log.info("ELVIN_GOLDMAN_16 (D010): Compiled Svelte frontend from dist to {}", targetIndex);
                syncToTargetClassesIfPresent(worktreePath, targetIndex);
                return VerificationResult.success(0, "Frontend compiled cleanly");
            }

            // 2. Plain HTML frontend (no package.json): copy authentic frontend/index.html if valid
            if (Files.exists(frontendIndex)) {
                String sourceHtml = Files.readString(frontendIndex, StandardCharsets.UTF_8);
                if (!sourceHtml.isBlank()) {
                    sourceHtml = cleanseAndEnforceInstitutionalIntegrity(sourceHtml);
                    if (containsRawUncompiledSvelte(sourceHtml)) {
                        return VerificationResult.failure(105, sourceHtml,
                                "FRONTEND_UNCOMPILED_SVELTE: frontend/index.html contains raw uncompiled Svelte syntax");
                    }
                    boolean needsSync = true;
                    if (Files.exists(targetIndex)) {
                        String existingTarget = Files.readString(targetIndex, StandardCharsets.UTF_8);
                        boolean targetHasLeakyBranding = existingTarget.contains("DeepSeek") || existingTarget.contains("ChatGPT");
                        if (!targetHasLeakyBranding && existingTarget.equals(sourceHtml)) {
                            needsSync = false;
                        }
                    }
                    if (needsSync) {
                        Files.writeString(targetIndex, sourceHtml, StandardCharsets.UTF_8);
                        log.info("ELVIN_GOLDMAN_16 (D010): Synchronized authentic frontend to static/index.html ({} bytes)", sourceHtml.length());
                        syncToTargetClassesIfPresent(worktreePath, targetIndex);
                    }
                    return VerificationResult.success(0, "Frontend index synchronized");
                }
            }

            // 3. Raw App.svelte without package.json or built index.html is NEVER wrapped in fake HTML
            if (Files.exists(appSvelte)) {
                return VerificationResult.failure(105,
                        "App.svelte exists without frontend/package.json or built frontend/index.html",
                        "FRONTEND_BUILD_FAILED: uncompiled App.svelte cannot be served as static HTML (synthesizeStaticHtmlFromSvelte removed)");
            }
        } catch (Exception e) {
            log.error("ELVIN_GOLDMAN_16 (D010): Failed to compile/sync frontend: {}", e.getMessage());
            return VerificationResult.failure(105, e.getMessage(),
                    "FRONTEND_BUILD_FAILED: " + e.getMessage());
        }
        return VerificationResult.success(0, "No frontend changes");
    }

    public boolean compileAndSyncFrontendToStatic(Path worktreePath) {
        if (worktreePath == null || !Files.isDirectory(worktreePath)) {
            return false;
        }
        Path appSvelte = worktreePath.resolve("frontend/src/App.svelte");
        Path frontendIndex = worktreePath.resolve("frontend/index.html");
        Path frontendPkg = worktreePath.resolve("frontend/package.json");
        if (!Files.exists(appSvelte) && !Files.exists(frontendIndex) && !Files.exists(frontendPkg)) {
            return false;
        }
        return compileAndSyncFrontendStrict(worktreePath).passed();
    }

    private static boolean containsRawUncompiledSvelte(String html) {
        if (html == null) return false;
        return html.contains("{#if ") || html.contains("{#each ") || html.contains("on:click=")
                || html.contains("<script lang=\"ts\">");
    }

    /**
     * Alvin Goldman Level of Abstraction Lock (D010, ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK):
     * Falsifies decoupling between frontend component specification and static presentation layer.
     * Strictly domain-neutral (Pass 2: zero client-specific hardcodes).
     */
    public VerificationResult verifyLevelOfAbstractionLock(Path worktreePath) {
        if (worktreePath == null || !Files.isDirectory(worktreePath)) {
            return VerificationResult.success(0, "Abstraction lock clean");
        }
        Path appSvelte = worktreePath.resolve("frontend/src/App.svelte");
        if (!Files.exists(appSvelte)) {
            return VerificationResult.success(0, "No Svelte component present");
        }

        Path staticIndex = worktreePath.resolve("src/main/resources/static/index.html");
        if (!Files.exists(staticIndex)) {
            compileAndSyncFrontendToStatic(worktreePath);
            if (!Files.exists(staticIndex)) {
                return VerificationResult.failure(102,
                        "ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK (D010): static/index.html is missing while App.svelte exists",
                        "D010_LEVEL_OF_ABSTRACTION_GAP: missing static/index.html");
            }
        }

        try {
            String staticHtml = Files.readString(staticIndex, StandardCharsets.UTF_8);

            // Mechanism #8 (D010): Domain-neutral leaky LLM branding detection
            if (staticHtml.contains("DeepSeek") || staticHtml.contains("ChatGPT")) {
                compileAndSyncFrontendToStatic(worktreePath);
                staticHtml = Files.readString(staticIndex, StandardCharsets.UTF_8);
                if (staticHtml.contains("DeepSeek") || staticHtml.contains("ChatGPT")) {
                    return VerificationResult.failure(102,
                            "ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK (D010): static/index.html leaks internal LLM model branding",
                            "D010_LEVEL_OF_ABSTRACTION_GAP: leaky model branding");
                }
            }
        } catch (Exception e) {
            log.debug("verifyLevelOfAbstractionLock error: {}", e.getMessage());
        }

        return VerificationResult.success(0, "ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK: verified clean");
    }

    /**
     * Mechanism #8 (D010): Domain-neutral UI purity — strips leaked internal LLM model names
     * without injecting any client-specific branding, endpoints, or scripts.
     */
    public String cleanseAndEnforceInstitutionalIntegrity(String rawHtml) {
        if (rawHtml == null) return "";
        String cleansed = rawHtml;

        // D010: Eliminate leaky internal LLM model branding (strictly domain-neutral)
        cleansed = cleansed.replaceAll("(?i)\\bdeepseek(?:-coder|-chat|-r1|-v3|-v4)?\\b", "AI Assistant");
        cleansed = cleansed.replaceAll("(?i)\\bchatgpt\\b", "AI Assistant");

        return cleansed;
    }

    private void syncToTargetClassesIfPresent(Path worktreePath, Path sourceIndex) {
        try {
            Path targetClassesStatic = worktreePath.resolve("target/classes/static");
            if (Files.isDirectory(targetClassesStatic)) {
                Files.copy(sourceIndex, targetClassesStatic.resolve("index.html"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Extracts actionable Surefire test failures and compiler errors from verbose build logs,
     * stripping Maven footer boilerplate so worker reflection sees the real root cause.
     */
    public static String extractFailureFeedback(String output, int maxChars) {
        if (output == null || output.isBlank()) {
            return "";
        }
        int limit = maxChars > 0 ? maxChars : 1500;
        String[] lines = output.split("\\r?\\n");
        boolean[] selected = new boolean[lines.length];
        boolean anyMatched = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (isFailureSignalLine(line)) {
                anyMatched = true;
                int start = Math.max(0, i - 1);
                int end = Math.min(lines.length - 1, i + 3);
                for (int j = start; j <= end; j++) {
                    if (!isBoilerplateMavenError(lines[j])) {
                        selected[j] = true;
                    }
                }
            }
        }

        if (!anyMatched) {
            return output.length() <= limit ? output : output.substring(output.length() - limit);
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (!selected[i]) {
                continue;
            }
            String line = lines[i];
            if (sb.length() + line.length() + 1 > limit) {
                if (sb.isEmpty()) {
                    sb.append(line, 0, Math.min(line.length(), limit));
                }
                break;
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(line);
        }
        return sb.toString();
    }

    private static boolean isFailureSignalLine(String line) {
        if (line == null || line.isBlank() || isBoilerplateMavenError(line)) {
            return false;
        }
        return line.contains("<<< FAILURE!")
                || line.contains("<<< ERROR!")
                || line.contains("AssertionFailedError")
                || line.contains("Failures:")
                || line.contains("Errors:")
                || line.contains("COMPILATION ERROR")
                || line.contains("cannot find symbol")
                || line.trim().startsWith("[ERROR]");
    }

    private static boolean isBoilerplateMavenError(String line) {
        if (line == null) {
            return false;
        }
        String trimmed = line.trim();
        if (!trimmed.startsWith("[ERROR]")) {
            return false;
        }
        return trimmed.contains("Failed to execute goal")
                || trimmed.contains("Re-run Maven using the -X")
                || trimmed.contains("To see the full stack trace")
                || trimmed.contains("For more information about the errors")
                || trimmed.contains("-> [Help 1]");
    }
}
