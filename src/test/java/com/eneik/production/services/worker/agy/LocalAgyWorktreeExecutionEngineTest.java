package com.eneik.production.services.worker.agy;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.worker.BelnapStatus;
import com.eneik.production.services.worker.WorkerEngineType;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.deepseek.ScopeStatus;
import com.eneik.production.services.worker.verification.LocalVerificationRunner;
import com.eneik.production.services.worker.worktree.FileScopeEnforcer;
import com.eneik.production.services.worker.worktree.GitWorktreeExecutionManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class LocalAgyWorktreeExecutionEngineTest {

    @Test
    @DisplayName("dispatch initializes session with non-null externalSessionId and skips maven for carrier task")
    void testDispatch(@TempDir Path tempDir) throws Exception {
        LocalAgyCliClient agyClient = mock(LocalAgyCliClient.class);
        GitWorktreeExecutionManager worktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer fileScopeEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner verificationRunner = mock(LocalVerificationRunner.class);
        JulesSessionRepository sessionRepository = mock(JulesSessionRepository.class);
        AccountRepository accountRepository = mock(AccountRepository.class);
        GitHubPullRequestService githubPrService = mock(GitHubPullRequestService.class);

        LocalAgyWorktreeExecutionEngine engine = new LocalAgyWorktreeExecutionEngine(
                agyClient, worktreeManager, fileScopeEnforcer, verificationRunner, sessionRepository, accountRepository, githubPrService
        );

        TaskEntity task = new TaskEntity();
        UUID taskId = UUID.randomUUID();
        task.setId(taskId);
        task.setTitle("Compiler Task");
        task.setFileScope("[\".eneik/records/task-plan-1.json\"]");
        ProjectEntity project = new ProjectEntity();
        project.setName("test-product");
        task.setProject(project);

        ObjectMapper mapper = new ObjectMapper();
        var payload = mapper.createObjectNode();
        payload.put(TaskEntity.CARRIER_PAYLOAD_KEY, TaskEntity.WISHLIST_COMPILER_TASK_TYPE);
        task.setPayload(payload);

        AccountEntity account = new AccountEntity();
        account.setName("remotecli3");

        when(sessionRepository.save(any(JulesSessionEntity.class))).thenAnswer(invocation -> {
            JulesSessionEntity s = invocation.getArgument(0);
            if (s.getId() == null) {
                s.setId(UUID.randomUUID());
            }
            return s;
        });

        when(worktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(worktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(fileScopeEnforcer.parseDeclaredScope(any())).thenReturn(List.of(".eneik/records/task-plan-1.json"));
        when(worktreeManager.readScopedFiles(any(), any())).thenReturn("{}");
        Path planFile = tempDir.resolve(".eneik/records/task-plan-1.json");
        java.nio.file.Files.createDirectories(planFile.getParent());
        java.nio.file.Files.writeString(planFile, "{\"tasks\":[]}");

        DeepSeekResponse mockResponse = new DeepSeekResponse("Compiled", "OK", ScopeStatus.SUFFICIENT, List.of(), List.of(), 0, 0, 0, "gemini", "{}");
        when(agyClient.generateSolution(any(), any(), any(), any())).thenReturn(mockResponse);

        when(githubPrService.createPullRequest(any(), any(), any(), any(), any()))
                .thenReturn(java.util.Optional.of(new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/owner/repo/pull/1", 1, "title", "head", "author", false, "base", false, java.time.Instant.now()
                )));

        var result = engine.dispatch(task, account, "NORMAL");

        // Verify session was saved with non-null externalSessionId
        ArgumentCaptor<JulesSessionEntity> captor = ArgumentCaptor.forClass(JulesSessionEntity.class);
        verify(sessionRepository, atLeastOnce()).save(captor.capture());
        JulesSessionEntity firstSaved = captor.getAllValues().get(0);
        assertNotNull(firstSaved.getExternalSessionId(), "ExternalSessionId must never be null");
        assertTrue(firstSaved.getExternalSessionId().startsWith("local-agy-"));

        // Verify verificationRunner was NEVER called because task is carrier/compiler
        verify(verificationRunner, never()).runVerification(any(), any());

        assertNotNull(result);
        assertNotNull(result.externalSessionId());
        assertTrue(result.externalSessionId().startsWith("local-agy-"));
    }

    @Test
    @DisplayName("dispatch fails honestly with push_failed and resyncs mirror without opening PR when git push throws")
    void dispatchFailsHonestlyWhenPushThrows(@TempDir Path tempDir) throws Exception {
        LocalAgyCliClient agyClient = mock(LocalAgyCliClient.class);
        GitWorktreeExecutionManager worktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer fileScopeEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner verificationRunner = mock(LocalVerificationRunner.class);
        JulesSessionRepository sessionRepository = mock(JulesSessionRepository.class);
        AccountRepository accountRepository = mock(AccountRepository.class);
        GitHubPullRequestService githubPrService = mock(GitHubPullRequestService.class);

        LocalAgyWorktreeExecutionEngine engine = new LocalAgyWorktreeExecutionEngine(
                agyClient, worktreeManager, fileScopeEnforcer, verificationRunner, sessionRepository, accountRepository, githubPrService
        );

        ProjectEntity project = new ProjectEntity();
        project.setName("test-product");
        TaskEntity task = buildCodeTask(project);
        AccountEntity account = new AccountEntity();
        account.setName("remotecli3");

        stubHappyDraftExecution(tempDir, agyClient, worktreeManager, fileScopeEnforcer, sessionRepository);
        when(verificationRunner.runVerification(any(), any()))
                .thenReturn(com.eneik.production.services.worker.verification.VerificationResult.success(0, "ok"));
        doThrow(new RuntimeException("remote rejected non-fast-forward"))
                .when(worktreeManager).push(eq(tempDir), anyString());

        var result = engine.dispatch(task, account, "NORMAL");

        assertFalse(result.success());
        assertEquals(WorkerEngineType.LOCAL_AGY, result.engineType());
        assertNull(result.prUrl());
        assertTrue(result.errorMessage().contains("PUSH_FAILED"));
        verify(githubPrService, never()).createPullRequest(any(), any(), any(), any(), any());
        verify(worktreeManager).resyncMirrorWithOriginMain(project);

        ArgumentCaptor<JulesSessionEntity> captor = ArgumentCaptor.forClass(JulesSessionEntity.class);
        verify(sessionRepository, atLeastOnce()).save(captor.capture());
        JulesSessionEntity finalSaved = captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertEquals("push_failed", finalSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), finalSaved.getBelnapStatus());
        assertNull(finalSaved.getPrUrl());
        assertNotNull(finalSaved.getClosedAt());
    }

    @Test
    @DisplayName("dispatch fails honestly with pr_creation_failed and resyncs mirror when GitHub PR returns empty")
    void dispatchFailsHonestlyWhenPullRequestCreationReturnsEmpty(@TempDir Path tempDir) throws Exception {
        LocalAgyCliClient agyClient = mock(LocalAgyCliClient.class);
        GitWorktreeExecutionManager worktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer fileScopeEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner verificationRunner = mock(LocalVerificationRunner.class);
        JulesSessionRepository sessionRepository = mock(JulesSessionRepository.class);
        AccountRepository accountRepository = mock(AccountRepository.class);
        GitHubPullRequestService githubPrService = mock(GitHubPullRequestService.class);

        LocalAgyWorktreeExecutionEngine engine = new LocalAgyWorktreeExecutionEngine(
                agyClient, worktreeManager, fileScopeEnforcer, verificationRunner, sessionRepository, accountRepository, githubPrService
        );

        ProjectEntity project = new ProjectEntity();
        project.setName("test-product");
        TaskEntity task = buildCodeTask(project);
        AccountEntity account = new AccountEntity();
        account.setName("remotecli3");

        stubHappyDraftExecution(tempDir, agyClient, worktreeManager, fileScopeEnforcer, sessionRepository);
        when(verificationRunner.runVerification(any(), any()))
                .thenReturn(com.eneik.production.services.worker.verification.VerificationResult.success(0, "ok"));
        when(githubPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        var result = engine.dispatch(task, account, "NORMAL");

        assertFalse(result.success());
        assertEquals(WorkerEngineType.LOCAL_AGY, result.engineType());
        assertNull(result.prUrl());
        assertTrue(result.errorMessage().contains("PR_CREATION_FAILED"));
        verify(worktreeManager).push(eq(tempDir), anyString());
        verify(worktreeManager).resyncMirrorWithOriginMain(project);

        ArgumentCaptor<JulesSessionEntity> captor = ArgumentCaptor.forClass(JulesSessionEntity.class);
        verify(sessionRepository, atLeastOnce()).save(captor.capture());
        JulesSessionEntity finalSaved = captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertEquals("pr_creation_failed", finalSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), finalSaved.getBelnapStatus());
        assertNull(finalSaved.getPrUrl());
        assertNotNull(finalSaved.getClosedAt());
    }

    @Test
    @DisplayName("dispatch rejects orphan history before push or PR and resyncs mirror")
    void dispatchRejectsOrphanHistoryBeforePushAndPullRequest(@TempDir Path tempDir) throws Exception {
        LocalAgyCliClient agyClient = mock(LocalAgyCliClient.class);
        GitWorktreeExecutionManager worktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer fileScopeEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner verificationRunner = mock(LocalVerificationRunner.class);
        JulesSessionRepository sessionRepository = mock(JulesSessionRepository.class);
        AccountRepository accountRepository = mock(AccountRepository.class);
        GitHubPullRequestService githubPrService = mock(GitHubPullRequestService.class);

        LocalAgyWorktreeExecutionEngine engine = new LocalAgyWorktreeExecutionEngine(
                agyClient, worktreeManager, fileScopeEnforcer, verificationRunner, sessionRepository, accountRepository, githubPrService
        );

        ProjectEntity project = new ProjectEntity();
        project.setName("test-product");
        TaskEntity task = buildCodeTask(project);
        AccountEntity account = new AccountEntity();
        account.setName("remotecli3");

        stubHappyDraftExecution(tempDir, agyClient, worktreeManager, fileScopeEnforcer, sessionRepository);
        when(verificationRunner.runVerification(any(), any()))
                .thenReturn(com.eneik.production.services.worker.verification.VerificationResult.success(0, "ok"));
        doThrow(new IllegalStateException("No common history with origin/main"))
                .when(worktreeManager).verifyCommonHistoryWithBase(eq(tempDir), eq("main"));

        var result = engine.dispatch(task, account, "NORMAL");

        assertFalse(result.success());
        assertEquals(WorkerEngineType.LOCAL_AGY, result.engineType());
        assertNull(result.prUrl());
        assertTrue(result.errorMessage().contains("PR_CREATION_FAILED"));
        verify(worktreeManager, never()).push(any(), anyString());
        verify(githubPrService, never()).createPullRequest(any(), any(), any(), any(), any());
        verify(worktreeManager).resyncMirrorWithOriginMain(project);

        ArgumentCaptor<JulesSessionEntity> captor = ArgumentCaptor.forClass(JulesSessionEntity.class);
        verify(sessionRepository, atLeastOnce()).save(captor.capture());
        JulesSessionEntity finalSaved = captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertEquals("pr_creation_failed", finalSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), finalSaved.getBelnapStatus());
        assertNull(finalSaved.getPrUrl());
    }

    @Test
    @DisplayName("poll treats push_failed and pr_creation_failed statuses as terminal failures")
    void pollRecognizesPushFailedAndPrCreationFailedAsTerminalFailures() {
        JulesSessionRepository sessionRepository = mock(JulesSessionRepository.class);
        LocalAgyWorktreeExecutionEngine engine = new LocalAgyWorktreeExecutionEngine(
                mock(LocalAgyCliClient.class),
                mock(GitWorktreeExecutionManager.class),
                mock(FileScopeEnforcer.class),
                mock(LocalVerificationRunner.class),
                sessionRepository,
                mock(AccountRepository.class),
                mock(GitHubPullRequestService.class)
        );

        UUID pushFailedId = UUID.randomUUID();
        JulesSessionEntity pushFailed = new JulesSessionEntity();
        pushFailed.setId(pushFailedId);
        pushFailed.setStatus("push_failed");
        pushFailed.setBelnapStatus(BelnapStatus.NEITHER.name());
        pushFailed.setClosureReason("PUSH_FAILED: rejected");
        when(sessionRepository.findById(pushFailedId)).thenReturn(Optional.of(pushFailed));

        var pushPoll = engine.poll(pushFailedId);
        assertTrue(pushPoll.isFailed());
        assertFalse(pushPoll.isCompleted());
        assertEquals("PUSH_FAILED: rejected", pushPoll.errorMessage());

        UUID prFailedId = UUID.randomUUID();
        JulesSessionEntity prFailed = new JulesSessionEntity();
        prFailed.setId(prFailedId);
        prFailed.setStatus("pr_creation_failed");
        prFailed.setBelnapStatus(BelnapStatus.NEITHER.name());
        prFailed.setClosureReason("PR_CREATION_FAILED: 422");
        when(sessionRepository.findById(prFailedId)).thenReturn(Optional.of(prFailed));

        var prPoll = engine.poll(prFailedId);
        assertTrue(prPoll.isFailed());
        assertFalse(prPoll.isCompleted());
        assertEquals("PR_CREATION_FAILED: 422", prPoll.errorMessage());
    }

    private TaskEntity buildCodeTask(ProjectEntity project) {
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Implement feature");
        task.setFileScope("[\"src/main/java/App.java\"]");
        task.setProject(project);
        return task;
    }

    private void stubHappyDraftExecution(
            Path tempDir,
            LocalAgyCliClient agyClient,
            GitWorktreeExecutionManager worktreeManager,
            FileScopeEnforcer fileScopeEnforcer,
            JulesSessionRepository sessionRepository) throws Exception {
        when(sessionRepository.save(any(JulesSessionEntity.class))).thenAnswer(invocation -> {
            JulesSessionEntity s = invocation.getArgument(0);
            if (s.getId() == null) {
                s.setId(UUID.randomUUID());
            }
            return s;
        });
        when(worktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(worktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(fileScopeEnforcer.parseDeclaredScope(any())).thenReturn(List.of(".eneik/records/task-plan-1.json"));
        when(worktreeManager.readScopedFiles(any(), any())).thenReturn("{}");
        DeepSeekResponse mockResponse = new DeepSeekResponse(
                "Compiled", "OK", ScopeStatus.SUFFICIENT, List.of(), List.of(), 0, 0, 0, "gemini", "{}"
        );
        when(agyClient.generateSolution(any(), any(), any(), any())).thenReturn(mockResponse);
    }

    @Test
    @DisplayName("Popper D008/WO #60-B: Dynamic Scope Expansion allows up to 4 attempts and reflectionFeedback surfaces Surefire AssertionFailedError")
    void testDynamicScopeExpansionAllowsFourAttemptsAndExtractsSurefireFeedback(@TempDir Path tempDir) throws Exception {
        LocalAgyCliClient agyClient = mock(LocalAgyCliClient.class);
        GitWorktreeExecutionManager worktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer fileScopeEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner verificationRunner = mock(LocalVerificationRunner.class);
        JulesSessionRepository sessionRepository = mock(JulesSessionRepository.class);
        AccountRepository accountRepository = mock(AccountRepository.class);
        GitHubPullRequestService githubPrService = mock(GitHubPullRequestService.class);

        LocalAgyWorktreeExecutionEngine engine = new LocalAgyWorktreeExecutionEngine(
                agyClient, worktreeManager, fileScopeEnforcer, verificationRunner, sessionRepository, accountRepository, githubPrService
        );

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Fix migration");
        task.setFileScope("[\"src/main/resources/db/migration/V1__init.sql\"]");
        task.setProject(project);

        AccountEntity account = new AccountEntity();
        account.setName("remotecli3");

        when(sessionRepository.save(any(JulesSessionEntity.class))).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });
        when(worktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(worktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(worktreeManager.listRepositoryFiles(any())).thenReturn(List.of(
                "pom.xml",
                "src/main/resources/db/migration/V1__init.sql",
                "src/test/java/com/eneik/factory/MigrationTest.java"
        ));
        when(fileScopeEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/resources/db/migration/V1__init.sql"));
        when(worktreeManager.readScopedFiles(any(), any())).thenReturn("-- sql");

        DeepSeekResponse draft1ScopeInsufficient = new DeepSeekResponse(
                "Need test", "missing test", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of("src/test/java/com/eneik/factory/MigrationTest.java"), List.of(), 10, 5, 2, "gemini", "{}"
        );
        DeepSeekResponse draft2Bad = new DeepSeekResponse("Patch 2", "ok", ScopeStatus.SUFFICIENT, List.of(), List.of(), 10, 5, 2, "gemini", "{2}");
        DeepSeekResponse draft3Bad = new DeepSeekResponse("Patch 3", "ok", ScopeStatus.SUFFICIENT, List.of(), List.of(), 10, 5, 2, "gemini", "{3}");
        DeepSeekResponse draft4Good = new DeepSeekResponse("Patch 4", "ok", ScopeStatus.SUFFICIENT, List.of(), List.of(), 10, 5, 2, "gemini", "{4}");

        when(agyClient.generateSolution(any(), any(), any(), any()))
                .thenReturn(draft1ScopeInsufficient, draft2Bad, draft3Bad, draft4Good);

        String verboseFailure = "[INFO] Scanning for projects...\n"
                + "[ERROR] Tests run: 1, Failures: 1, Errors: 0 <<< FAILURE!\n"
                + "org.opentest4j.AssertionFailedError: expected: <1> but was: <8>\n"
                + "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test: "
                + "x".repeat(700);
        when(verificationRunner.runVerification(any(), any()))
                .thenReturn(com.eneik.production.services.worker.verification.VerificationResult.failure(1, verboseFailure, "SUREFIRE_FAILURE_1"))
                .thenReturn(com.eneik.production.services.worker.verification.VerificationResult.failure(1, verboseFailure, "SUREFIRE_FAILURE_2"))
                .thenReturn(com.eneik.production.services.worker.verification.VerificationResult.success(0, "Tests run: 1, Failures: 0"));

        when(githubPrService.createPullRequest(any(), any(), any(), any(), any()))
                .thenReturn(Optional.of(new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/eneik-factory-v2/pull/99", 99, "Fix migration",
                        "worker/branch", "agent", false, "main", false, java.time.Instant.now()
                )));

        var result = engine.dispatch(task, account, "NORMAL");
        assertTrue(result.success(), "Task should succeed on draft #4 after Dynamic Scope Expansion");

        ArgumentCaptor<String> feedbackCaptor = ArgumentCaptor.forClass(String.class);
        verify(agyClient, times(4)).generateSolution(any(), any(), any(), feedbackCaptor.capture());
        String draft3Feedback = feedbackCaptor.getAllValues().get(2);
        assertNotNull(draft3Feedback);
        assertTrue(draft3Feedback.contains("AssertionFailedError"), "Feedback must contain AssertionFailedError, got: " + draft3Feedback);
        assertTrue(draft3Feedback.contains("<<< FAILURE!"), "Feedback must contain <<< FAILURE!, got: " + draft3Feedback);
    }
}
