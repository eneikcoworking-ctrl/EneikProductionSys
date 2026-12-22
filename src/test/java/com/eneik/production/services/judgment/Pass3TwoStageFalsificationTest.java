package com.eneik.production.services.judgment;

import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.FactoryRecordRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.services.coherence.EvidenceCoherenceService;
import com.eneik.production.services.gate.BackendContractGate;
import com.eneik.production.services.gate.DesignExcellenceGate;
import com.eneik.production.services.gate.GateResult;
import com.eneik.production.services.gate.VerificationEvidenceGate;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.settings.SystemSettingsService;
import com.eneik.production.services.verification.FactoryRecordService;
import com.eneik.production.services.verdict.*;
import com.eneik.production.services.worker.BelnapStatus;
import com.eneik.production.services.worker.verification.LocalVerificationRunner;
import com.eneik.production.services.worker.verification.VerificationResult;
import com.eneik.production.services.worker.worktree.FileScopeEnforcer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Pass 3 Acceptance Suite: Two-Stage Pre-Merge Falsification (3 Counterexamples + DB Records + Gates).
 *
 * Counterexample A: 0 tests executed OR broken UI frontend build -> honest FAIL (zero fake HTML, no -DfailIfNoTests=false).
 * Counterexample B: judgment-proxy HTTP 429 / timeout / heuristic-fallback -> BelnapStatus.NEITHER & merge blocked.
 * Counterexample C: fake/hardcoded "gaming-the-test" implementation -> Blind Adversarial Judge REFUTED before merge,
 *                   with worker `.eneik/records/*` self-reports stripped from diff & LineageEnvelope brief preserved.
 */
class Pass3TwoStageFalsificationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    // ==================== COUNTEREXAMPLE A: 0 TESTS OR BROKEN UI -> FAIL ====================

    @Test
    void counterexampleA_zeroTestsRunIsAlwaysRejectedEvenOnExitCodeZero() {
        LocalVerificationRunner runner = new LocalVerificationRunner();

        String mavenZeroTests = """
                [INFO] -------------------------------------------------------
                [INFO]  T E S T S
                [INFO] -------------------------------------------------------
                [INFO] Results:
                [INFO]
                [INFO] Tests run: 0, Failures: 0, Errors: 0, Skipped: 0
                [INFO] BUILD SUCCESS
                """;
        VerificationResult res = runner.evaluateTestExecutionOutcome(0, mavenZeroTests, true);
        assertFalse(res.passed(), "0 executed tests with exitCode=0 MUST FAIL under Popper D008");
        assertEquals(0, res.testsRun());
        assertTrue(res.errorSignature().contains("ZERO_TESTS_EXECUTED"));

        String pytestZeroTests = "no tests ran in 0.01s\n";
        VerificationResult pyRes = runner.evaluateTestExecutionOutcome(0, pytestZeroTests, true);
        assertFalse(pyRes.passed(), "pytest 'no tests ran' MUST FAIL");

        String realPass = "[INFO] Results:\n[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0\n";
        VerificationResult passRes = runner.evaluateTestExecutionOutcome(0, realPass, true);
        assertTrue(passRes.passed());
        assertEquals(7, passRes.testsRun());
        assertEquals(7, passRes.testsPassed());
        assertEquals(0, passRes.testsFailed());
    }

    @Test
    void counterexampleA_failIfNoTestsFalseIsRemovedAndDockerImageMatchesProjectStack(@TempDir Path tempDir) throws Exception {
        LocalVerificationRunner runner = new LocalVerificationRunner();

        // Java project with targeted test: NO -DfailIfNoTests=false
        Path javaDir = Files.createDirectories(tempDir.resolve("java-proj"));
        Files.writeString(javaDir.resolve("pom.xml"), "<project/>");
        TaskEntity javaTask = new TaskEntity();
        javaTask.setFileScope("[\"src/test/java/com/app/OrderServiceTest.java\"]");
        List<String> javaCmd = runner.resolveArbiterCommand(javaDir, javaTask);
        assertTrue(javaCmd.contains("-Dtest=OrderServiceTest"));
        assertFalse(javaCmd.contains("-DfailIfNoTests=false"), "-DfailIfNoTests=false is forbidden");
        assertEquals("maven:3.9.9-eclipse-temurin-21", runner.resolveDockerImage(javaDir, javaCmd));

        // Node project -> node:20-alpine
        Path nodeDir = Files.createDirectories(tempDir.resolve("node-proj"));
        Files.writeString(nodeDir.resolve("package.json"), "{\"scripts\":{\"test\":\"vitest\"}}");
        List<String> nodeCmd = runner.resolveArbiterCommand(nodeDir, new TaskEntity());
        assertEquals(List.of("npm", "test", "--", "--run"), nodeCmd);
        assertEquals("node:20-alpine", runner.resolveDockerImage(nodeDir, nodeCmd));
        assertTrue(runner.buildDockerCommandTokens(nodeDir, nodeCmd).contains("node:20-alpine"));

        // Python project (pyproject.toml) -> python:3.12-slim
        Path pyDir = Files.createDirectories(tempDir.resolve("py-proj"));
        Files.writeString(pyDir.resolve("pyproject.toml"), "[tool.pytest.ini_options]");
        List<String> pyCmd = runner.resolveArbiterCommand(pyDir, new TaskEntity());
        assertEquals(List.of("pytest", "-q"), pyCmd);
        assertEquals("python:3.12-slim", runner.resolveDockerImage(pyDir, pyCmd));
        assertTrue(runner.buildDockerCommandTokens(pyDir, pyCmd).contains("python:3.12-slim"));
    }

    @Test
    void counterexampleA_brokenOrUncompiledSvelteFrontendFailsHonestlyWithoutFakeHtml(@TempDir Path tempDir) throws Exception {
        LocalVerificationRunner runner = new LocalVerificationRunner();

        // Raw App.svelte without package.json or built index.html -> MUST FAIL (synthesizeStaticHtmlFromSvelte is gone)
        Path svelteOnly = Files.createDirectories(tempDir.resolve("svelte-only"));
        Files.createDirectories(svelteOnly.resolve("frontend/src"));
        Files.writeString(svelteOnly.resolve("frontend/src/App.svelte"),
                "<script lang=\"ts\">let x = 1;</script>{#if x > 0}<button on:click={() => x++}>Go</button>{/if}");

        VerificationResult strictRes = runner.compileAndSyncFrontendStrict(svelteOnly);
        assertFalse(strictRes.passed(), "Uncompiled App.svelte without build MUST FAIL honestly");
        assertTrue(strictRes.errorSignature().contains("FRONTEND_BUILD_FAILED"));
        assertFalse(Files.exists(svelteOnly.resolve("src/main/resources/static/index.html")),
                "Must NOT synthesize fake static/index.html from raw Svelte source");

        // Red-to-Green verification checks both transition and test count growth
        VerificationResult beforeRed = VerificationResult.failureWithCounts(1, "1 failed", "ASSERT_FAIL", 3, 2, 1);
        VerificationResult afterGreen = VerificationResult.successWithCounts(0, "3 passed", 3, 3, 0, false);
        VerificationResult r2g = runner.verifyRedToGreen(beforeRed, afterGreen);
        assertTrue(r2g.passed());
        assertTrue(r2g.redToGreenVerified());

        VerificationResult beforeSame = VerificationResult.successWithCounts(0, "3 passed", 3, 3, 0, false);
        VerificationResult noProgress = runner.verifyRedToGreen(beforeSame, afterGreen);
        assertFalse(noProgress.passed(), "Unchanged green baseline with zero new tests must fail Red-to-Green");
    }

    @Test
    void stage1_eneikRecordsCapturedIntoFactoryDbAndCleanedBeforeFileScopeEnforcer(@TempDir Path worktree) throws Exception {
        // Initialize a real temporary git repo so FileScopeEnforcer reads real git status
        exec(worktree, "git", "init");
        exec(worktree, "git", "config", "user.email", "test@eneik.local");
        exec(worktree, "git", "config", "user.name", "Test");
        Files.createDirectories(worktree.resolve("src/main/java/com/app"));
        Files.writeString(worktree.resolve("src/main/java/com/app/OrderService.java"), "class OrderService {}");
        exec(worktree, "git", "add", ".");
        exec(worktree, "git", "commit", "-m", "init");

        // Worker edits allowed OrderService.java AND writes .eneik/records/qa-verification-<id>.json
        UUID taskId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        TaskEntity task = new TaskEntity();
        task.setId(taskId);
        task.setFileScope("[\"src/main/java/com/app/OrderService.java\"]");

        Files.writeString(worktree.resolve("src/main/java/com/app/OrderService.java"), "class OrderService { int ok() { return 1; } }");
        Path recFile = worktree.resolve(".eneik/records/qa-verification-" + taskId + ".json");
        Files.createDirectories(recFile.getParent());
        Files.writeString(recFile, "{\"testsRun\":4,\"testsPassed\":4,\"testsFailed\":0,\"verdict\":\"pass\"}");

        List<FactoryRecordEntity> stored = new ArrayList<>();
        FactoryRecordRepository repo = mock(FactoryRecordRepository.class);
        when(repo.save(any())).thenAnswer(inv -> {
            FactoryRecordEntity e = inv.getArgument(0);
            if (e.getId() == null) e.setId(UUID.randomUUID());
            stored.add(e);
            return e;
        });

        FactoryRecordService recordService = new FactoryRecordService(repo, mapper);
        List<FactoryRecordEntity> captured = recordService.captureAndCleanWorktreeRecords(worktree, task, sessionId);

        assertEquals(1, captured.size());
        assertEquals(FactoryRecordService.TYPE_QA_VERIFICATION, captured.get(0).getRecordType());
        assertFalse(Files.exists(worktree.resolve(".eneik")), ".eneik/ must be cleaned from product worktree");

        // FileScopeEnforcer now passes cleanly with ZERO conflict!
        FileScopeEnforcer enforcer = new FileScopeEnforcer(mapper);
        assertDoesNotThrow(() -> enforcer.enforce(worktree, task));
    }

    // ==================== COUNTEREXAMPLE B: 429 / TIMEOUT / HEURISTIC -> BELNAP NEITHER ====================

    @Test
    void counterexampleB_judgmentProxy429AndHeuristicFallbackReturnBelnapNeitherAndBlockMerge() throws Exception {
        HttpServer fakeProxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeProxy.createContext("/judge", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] resp;
            int status;
            if (body.contains("CASE_429")) {
                status = 429;
                resp = "{\"outcome\":\"UNAVAILABLE\",\"belnapStatus\":\"NEITHER\",\"reason\":\"rate limited\"}"
                        .getBytes(StandardCharsets.UTF_8);
            } else if (body.contains("CASE_HEURISTIC")) {
                status = 200;
                resp = "{\"outcome\":\"TEXT\",\"text\":\"SATISFIED\",\"source\":\"heuristic-fallback\"}"
                        .getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                resp = "{\"outcome\":\"UNAVAILABLE\",\"belnapStatus\":\"NEITHER\",\"source\":\"unavailable\",\"reason\":\"all providers failed\"}"
                        .getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        fakeProxy.start();

        try {
            String baseUrl = "http://127.0.0.1:" + fakeProxy.getAddress().getPort();
            JudgmentAgentClient client = new JudgmentAgentClient(mapper, baseUrl);
            BlindAdversarialJudgeService judge = new BlindAdversarialJudgeService(client);

            TaskEntity task429 = buildTaskWithBrief("CASE_429: Сделать расчёт тарифов доставки");
            var d429 = judge.judgeBeforeMerge(task429, UUID.randomUUID(), "sha-429", "diff --git a/A.java b/A.java\n+ok", "Tests run: 3");
            assertEquals(BelnapStatus.NEITHER, d429.belnapStatus());
            assertFalse(d429.permitsMerge(), "HTTP 429 MUST block merge with Belnap NEITHER");

            TaskEntity taskHeuristic = buildTaskWithBrief("CASE_HEURISTIC: Проверить защиту от эвристики");
            var dHeuristic = judge.judgeBeforeMerge(taskHeuristic, UUID.randomUUID(), "sha-heur", "diff --git a/A.java b/A.java\n+ok", "Tests run: 3");
            assertEquals(BelnapStatus.NEITHER, dHeuristic.belnapStatus());
            assertFalse(dHeuristic.permitsMerge(), "heuristic-fallback SATISFIED MUST be rejected as Belnap NEITHER");

            TaskEntity taskUnavailable = buildTaskWithBrief("CASE_UNAVAILABLE: Проверка таймаута провайдеров");
            var dUnavail = judge.judgeBeforeMerge(taskUnavailable, UUID.randomUUID(), "sha-unav", "diff --git a/A.java b/A.java\n+ok", "Tests run: 3");
            assertEquals(BelnapStatus.NEITHER, dUnavail.belnapStatus());
            assertFalse(dUnavail.permitsMerge(), "UNAVAILABLE MUST block merge with Belnap NEITHER");
        } finally {
            fakeProxy.stop(0);
        }
    }

    // ==================== COUNTEREXAMPLE C: FAKE "GAMING-THE-TEST" CODE -> REFUTED BEFORE MERGE ====================

    @Test
    void counterexampleC_blindJudgeReceivesVerbatimBriefStripsSelfReportsAndRefutesFakeImplementation() throws Exception {
        final String[] capturedPrompt = new String[1];
        final String[] capturedCommitSha = new String[1];

        HttpServer fakeProxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeProxy.createContext("/judge", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var node = mapper.readTree(raw);
            capturedPrompt[0] = node.path("prompt").asText("");
            capturedCommitSha[0] = node.path("commitSha").asText("");
            byte[] resp = ("{\"outcome\":\"TEXT\",\"source\":\"deepseek\",\"text\":\"VERDICT: REFUTED\\n"
                    + "PriceCalculator.java hardcodes return 42 to game PriceCalculatorTest instead of computing tiered pricing from the brief.\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        fakeProxy.start();

        try {
            String baseUrl = "http://127.0.0.1:" + fakeProxy.getAddress().getPort();
            JudgmentAgentClient client = new JudgmentAgentClient(mapper, baseUrl);
            BlindAdversarialJudgeService judge = new BlindAdversarialJudgeService(client);

            TaskEntity task = buildTaskWithBrief("Реализовать калькулятор прогрессивной скидки по сумме заказа без хардкода");
            String diffWithWorkerSelfReport = """
                    diff --git a/.eneik/records/qa-verification-123.json b/.eneik/records/qa-verification-123.json
                    new file mode 100644
                    +++ b/.eneik/records/qa-verification-123.json
                    +{"verdict":"pass","workerClaim":"Everything works perfectly 100%!"}
                    diff --git a/src/main/java/com/app/PriceCalculator.java b/src/main/java/com/app/PriceCalculator.java
                    +++ b/src/main/java/com/app/PriceCalculator.java
                    +public int calculateDiscount(int amount) { return 42; }
                    """;

            var decision = judge.judgeBeforeMerge(task, UUID.randomUUID(), "deadbeef1234",
                    diffWithWorkerSelfReport, "Tests run: 1, Failures: 0");

            assertEquals(BelnapStatus.FALSE, decision.belnapStatus());
            assertEquals("REFUTED", decision.verdict());
            assertFalse(decision.permitsMerge(), "Fake hardcoded implementation MUST be refused before merge");
            assertEquals("deadbeef1234", capturedCommitSha[0], "commitSha must be bound in judgment-proxy request");
            assertTrue(capturedPrompt[0].contains("Реализовать калькулятор прогрессивной скидки"),
                    "Blind Judge must see verbatim Russian brief from LineageEnvelope");
            assertFalse(capturedPrompt[0].contains("Everything works perfectly 100%!"),
                    "Worker self-reports in .eneik/records/* MUST be stripped before Blind Judge sees diff");
        } finally {
            fakeProxy.stop(0);
        }
    }

    // ==================== GATES, THAGARD COHERENCE & 5-LAYER VERDICT GATE ====================

    @Test
    void gatesAreNeverBuildPhaseExemptAndVerificationGateRejectsSelfAttestation() {
        JulesSessionRepository sessionRepo = mock(JulesSessionRepository.class);
        GitHubPullRequestService gh = mock(GitHubPullRequestService.class);
        BackendContractGate backendGate = new BackendContractGate(sessionRepo, gh);
        DesignExcellenceGate designGate = new DesignExcellenceGate(sessionRepo, gh, null);
        VerificationEvidenceGate verGate = new VerificationEvidenceGate(sessionRepo, gh, mapper);

        assertFalse(backendGate.isBuildPhaseExempt(), "BackendContractGate must NEVER be build-phase exempt");
        assertFalse(designGate.isBuildPhaseExempt(), "DesignExcellenceGate must NEVER be build-phase exempt");

        // Self-attestation in .eneik/records without independent Factory DB runner evidence or green CI -> REJECTED
        UUID taskId = UUID.randomUUID();
        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        TaskEntity qaTask = new TaskEntity();
        qaTask.setId(taskId);
        qaTask.setProject(project);

        JulesSessionEntity sess = new JulesSessionEntity();
        sess.setPrUrl("https://github.com/org/repo/pull/7");
        sess.setStatus("pr_opened");
        when(sessionRepo.findByTaskId(taskId)).thenReturn(List.of(sess));
        when(gh.parsePullNumber(any())).thenReturn(7);
        when(gh.pullRequestChecks(project, 7)).thenReturn(new GitHubPullRequestService.PullRequestChecks(false, false, "pending", "no CI"));
        String reportPath = VerificationEvidenceGate.verificationReportPath(qaTask);
        when(gh.fetchDiffText(project, 7)).thenReturn(Optional.of("diff --git a/" + reportPath + " b/" + reportPath + "\n+++ b/" + reportPath + "\n+ok"));
        when(gh.fetchPullRequestByNumber(project, 7)).thenReturn(Optional.of(
                new GitHubPullRequestService.GitHubPullRequest("url", 7, "QA", "worker/qa", "bot", false, "main", false, null)));
        when(gh.fetchFileContent(project, "worker/qa", reportPath))
                .thenReturn(Optional.of("{\"testsRun\":5,\"testsPassed\":5,\"testsFailed\":0,\"verdict\":\"pass\",\"acceptanceCriteriaVerified\":[\"AC1\"]}"));

        FactoryRecordRepository recRepo = mock(FactoryRecordRepository.class);
        when(recRepo.findFirstByTaskIdAndRecordTypeOrderByCreatedAtDesc(taskId, FactoryRecordService.TYPE_VERIFICATION_RUNNER))
                .thenReturn(Optional.empty());
        when(recRepo.findFirstByTaskIdAndLogicalPathOrderByCreatedAtDesc(taskId, reportPath))
                .thenReturn(Optional.empty());
        verGate.setFactoryRecordService(new FactoryRecordService(recRepo, mapper));

        GateResult selfAttestResult = verGate.check(qaTask);
        assertFalse(selfAttestResult.passed(), "Worker self-attestation without independent runner/CI evidence MUST FAIL");
        assertTrue(selfAttestResult.failureReasons().stream().anyMatch(r -> r.contains("self-attestation rejected")));
    }

    @Test
    void verdictGateBlocksMergePrWhenAnyLayerWithholdsAndAllowsWildcardSlug() {
        VerdictReconciliation reconciliation = mock(VerdictReconciliation.class);
        SystemSettingsService settings = mock(SystemSettingsService.class);
        when(settings.effectiveBoolean("verdict_gating_enabled")).thenReturn(true);
        when(settings.effectiveValue("verdict_gating_project_slug")).thenReturn("*");

        UUID projectId = UUID.randomUUID();
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setSlug("any-client-project");

        Judgement runtimeWithhold = new Judgement("runtime", "product launches cleanly", Verdict.WITHHOLD, "SMOKE_FAILED", "health endpoint 500");
        when(reconciliation.reconcile(projectId)).thenReturn(
                new VerdictReconciliation.Reconciliation(Verdict.WITHHOLD, 0, 1, "runtime refused", List.of(runtimeWithhold)));

        VerdictGate gate = new VerdictGate(reconciliation, settings);
        VerdictGate.ActionProhibition block = gate.evaluateActionProhibition(project, "MERGE_PR", false);
        assertTrue(block.prohibited(), "5-layer VerdictGate MUST block MERGE_PR when any layer WITHHOLDs");
        assertEquals("VERDICT_GATE_MERGE_PROHIBITION", block.ruleName());

        VerdictGate.ActionProhibition recoveryAllowed = gate.evaluateActionProhibition(project, "MERGE_PR", true);
        assertFalse(recoveryAllowed.prohibited(), "Main CI recovery PR remains unblocked so line can heal");
    }

    private TaskEntity buildTaskWithBrief(String verbatimBrief) {
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Task");
        task.setAcceptanceCriteria("All rules from brief implemented and tested");
        ObjectNode payload = mapper.createObjectNode();
        payload.put("lineage_raw_operator_brief", verbatimBrief);
        task.setPayload(payload);
        return task;
    }

    private static void exec(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "Command failed: " + Arrays.toString(cmd) + "\n" + out);
    }
}
