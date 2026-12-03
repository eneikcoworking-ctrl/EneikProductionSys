package com.eneik.production.services.worker;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.worker.deepseek.DeepSeekApiClient;
import com.eneik.production.services.worker.deepseek.DeepSeekOutputTruncatedException;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.deepseek.PatchOperation;
import com.eneik.production.services.worker.deepseek.ScopeStatus;
import com.eneik.production.services.worker.verification.LocalVerificationRunner;
import com.eneik.production.services.worker.verification.VerificationResult;
import com.eneik.production.services.worker.worktree.FileScopeEnforcer;
import com.eneik.production.services.worker.worktree.GitWorktreeExecutionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DeepSeekWorktreeExecutionEngineTest {

    @Test
    @DisplayName("Gate 4A-1 (D010): PR creation failure (422 no history in common) never returns fake local-repo/pulls URL and resyncs mirror")
    void prCreationFailureNeverFakesLocalRepoUrlAndTriggersMirrorResync(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        List<JulesSessionEntity> savedStates = new ArrayList<>();
        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedStates.add(s);
            return s;
        });

        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of("pom.xml", "src/main/java/App.java"));
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/java/App.java"));

        DeepSeekResponse response = new DeepSeekResponse(
                "Fix backend", "rationale", ScopeStatus.SUFFICIENT, List.of(),
                List.of(new PatchOperation("src/main/java/App.java", "MODIFY", "FULL_CONTENT", "class App {}", List.of())),
                100, 50, 20, "deepseek-chat", "{}"
        );
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(response);
        when(mockVerifier.runVerification(any(), any())).thenReturn(VerificationResult.success("BUILD SUCCESS"));

        // Simulate GitHub HTTP 422 "no history in common with main"
        when(mockPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        when(mockPrService.lastCreatePullRequestFailure()).thenReturn(Optional.of(
                new GitHubPullRequestService.PullRequestCreationFailure(422, "Validation Failed: no history in common with main", true)));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("knowledge-base-crie");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Backend fix");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertNotNull(result);
        assertFalse(result.success(), "Must NOT return COMPLETED when GitHub PR creation fails");
        assertEquals(BelnapStatus.FALSE, result.belnapStatus());
        assertNull(result.prUrl(), "Must NEVER synthesize fake local-repo/pulls URL");
        assertTrue(result.errorMessage().contains("422"), "Error message must carry HTTP 422 diagnostic");
        assertTrue(result.errorMessage().contains("no history in common"), "Error message must mention no history in common");

        verify(mockWorktreeManager, times(1)).resyncMirrorWithOriginMain(project);

        JulesSessionEntity lastSaved = savedStates.get(savedStates.size() - 1);
        assertEquals("pr_creation_failed", lastSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), lastSaved.getBelnapStatus());
        assertNull(lastSaved.getPrUrl());
        assertFalse(String.valueOf(lastSaved.getPrUrl()).contains("local-repo/pulls"));
    }

    @Test
    @DisplayName("Gate 4A-1b (D010): git push failure aborts PR publication and never fakes success")
    void pushFailureAbortsPullRequestCreation(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of("pom.xml"));
        doThrow(new RuntimeException("git push failed with exit code 128")).when(mockWorktreeManager).push(any(), any());

        DeepSeekResponse response = new DeepSeekResponse(
                "Fix", "rat", ScopeStatus.SUFFICIENT, List.of(), List.of(), 10, 10, 10, "deepseek-chat", "{}");
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(response);
        when(mockVerifier.runVerification(any(), any())).thenReturn(VerificationResult.success("OK"));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("knowledge-base-crie");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Push fail test");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertNull(result.prUrl());
        verify(mockPrService, never()).createPullRequest(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Gate 4B (D003/D002): Passes repo file tree and classifies foreign *.py SCOPE_INSUFFICIENT in Java/Maven repo as POISONED_CROSS_STACK_SCOPE_INSUFFICIENT")
    void classifiesCrossStackPythonScopeInsufficientInJavaMavenRepo(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        List<JulesSessionEntity> savedStates = new ArrayList<>();
        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedStates.add(s);
            return s;
        });

        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of(
                "pom.xml",
                "src/main/java/ru/crie/CrieApplication.java",
                "src/main/java/ru/crie/api/ChatController.java"
        ));
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of());

        DeepSeekResponse scopeResponse = new DeepSeekResponse(
                "Missing python files", "rat", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of("crie_persistent_memory.py", "crie_document_parser.py", "crie_assistant_api.py"),
                List.of(), 100, 50, 20, "deepseek-chat", "{}"
        );
        ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
        when(mockClient.generateSolution(any(), contextCaptor.capture(), any(), any())).thenReturn(scopeResponse);

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("knowledge-base-crie");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Legacy Python task");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertTrue(contextCaptor.getValue().contains("REPOSITORY FILE TREE"),
                "Prompt context must include git ls-files repository tree");
        assertTrue(contextCaptor.getValue().contains("pom.xml"));

        assertFalse(result.success());
        assertTrue(result.errorMessage().startsWith("POISONED_CROSS_STACK_SCOPE_INSUFFICIENT"),
                "Expected POISONED_CROSS_STACK_SCOPE_INSUFFICIENT, got: " + result.errorMessage());

        JulesSessionEntity lastSaved = savedStates.get(savedStates.size() - 1);
        assertEquals("scope_insufficient", lastSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), lastSaved.getBelnapStatus());
        assertTrue(lastSaved.getClosureReason().contains("POISONED_CROSS_STACK_SCOPE_INSUFFICIENT"));
    }

    @Test
    @DisplayName("Gate 4A-1c: Reuses pre-saved local-agy-* session from JulesDispatchService without leaving orphaned running session")
    void reusesPreSavedSessionFromJulesDispatchService(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        UUID taskId = UUID.randomUUID();
        UUID preSavedId = UUID.randomUUID();
        JulesSessionEntity preSaved = new JulesSessionEntity();
        preSaved.setId(preSavedId);
        preSaved.setTaskId(taskId);
        preSaved.setStatus("running");
        preSaved.setExternalSessionId("local-agy-" + UUID.randomUUID());
        preSaved.setWorkerEngine("HYBRID");

        when(mockSessionRepo.findById(preSavedId)).thenReturn(Optional.of(preSaved));
        when(mockSessionRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of("pom.xml"));

        DeepSeekResponse response = new DeepSeekResponse(
                "Done", "rat", ScopeStatus.SUFFICIENT, List.of(), List.of(), 10, 10, 10, "deepseek-chat", "{}");
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(response);
        when(mockVerifier.runVerification(any(), any())).thenReturn(VerificationResult.success("OK"));
        when(mockPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.of(
                new GitHubPullRequestService.GitHubPullRequest("https://github.com/org/repo/pull/7", 7, "feat", "worker/t", "bot", false, "main", false, null)));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("knowledge-base-crie");
        TaskEntity task = new TaskEntity();
        task.setId(taskId);
        task.setTitle("Reuse session");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER", preSavedId);

        assertTrue(result.success());
        assertEquals(preSavedId, result.sessionId(), "Must reuse pre-saved session ID");
        assertEquals("pr_opened", preSaved.getStatus());
        assertEquals("DEEPSEEK_WORKTREE", preSaved.getWorkerEngine());
        assertTrue(preSaved.getExternalSessionId().startsWith("deepseek-"));
        verify(mockSessionRepo, never()).findByTaskId(any());
    }

    @Test
    @DisplayName("Gate 22-1 (D002/D008): 1-step greenfield retry recovers non-existent same-stack SCOPE_INSUFFICIENT, filters unsafe paths, and passes FileScopeEnforcer")
    void greenfieldRetryRecoversNonExistentSameStackScopeInsufficientAndPassesScopeEnforcer(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer realScopeEnforcer = spy(new FileScopeEnforcer());
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });

        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of(
                "pom.xml",
                "src/main/java/com/eneik/v2/App.java"
        ));

        String newJavaFile = "src/main/java/com/eneik/v2/NewEngineService.java";
        doReturn(List.of(newJavaFile)).when(realScopeEnforcer).readGitStatusPorcelain(tempDir);

        DeepSeekResponse attempt1ScopeInsufficient = new DeepSeekResponse(
                "Missing greenfield service", "file does not exist yet", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of(newJavaFile, "../outside.java", "/etc/passwd", ".git/config"),
                List.of(), 100, 50, 20, "deepseek-chat", "{}"
        );
        PatchOperation createdFilePatch = new PatchOperation(
                newJavaFile, "CREATE", "FULL_CONTENT", "package com.eneik.v2; public class NewEngineService {}", List.of());
        DeepSeekResponse attempt2Sufficient = new DeepSeekResponse(
                "Created greenfield service", "created from scratch", ScopeStatus.SUFFICIENT,
                List.of(),
                List.of(createdFilePatch), 120, 60, 40, "deepseek-chat", "{}"
        );

        ArgumentCaptor<String> feedbackCaptor = ArgumentCaptor.forClass(String.class);
        when(mockClient.generateSolution(any(), any(), any(), feedbackCaptor.capture()))
                .thenReturn(attempt1ScopeInsufficient, attempt2Sufficient);
        when(mockVerifier.runVerification(any(), any())).thenReturn(VerificationResult.success("BUILD SUCCESS"));
        when(mockPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.of(
                new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/eneik-factory-v2/pull/22", 22, "feat", "worker/t", "bot", false, "main", false, null)));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, realScopeEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Create NewEngineService");
        task.setFileScope("[\"src/main/java/com/eneik/v2/App.java\"]");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertTrue(result.success(), "Greenfield 1-step retry must recover and open PR; got error: " + result.errorMessage());
        assertEquals("https://github.com/eneikdru/eneik-factory-v2/pull/22", result.prUrl());
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());
        verify(mockWorktreeManager, times(1)).applyPatches(tempDir, List.of(createdFilePatch));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> effectiveScopeCaptor = ArgumentCaptor.forClass(List.class);
        verify(realScopeEnforcer, times(1)).enforce(eq(tempDir), eq(task), effectiveScopeCaptor.capture());

        List<String> feedbacks = feedbackCaptor.getAllValues();
        assertNull(feedbacks.get(0), "Attempt #1 must have null reflection feedback");
        assertNotNull(feedbacks.get(1), "Attempt #2 must carry explicit greenfield reflectionFeedback");
        assertTrue(feedbacks.get(1).contains(newJavaFile));
        assertTrue(feedbacks.get(1).contains("SUFFICIENT"));
        assertFalse(feedbacks.get(1).contains("../outside.java"), "Unsafe traversal path must be excluded from feedback");
        assertFalse(feedbacks.get(1).contains("/etc/passwd"), "Leading slash path must be excluded from feedback");
        assertFalse(feedbacks.get(1).contains(".git/config"), ".git path must be excluded from feedback");

        // Gate 24-2 (D010): TaskEntity.fileScope MUST remain unmutated while effective scope passed to FileScopeEnforcer is expanded
        assertEquals("[\"src/main/java/com/eneik/v2/App.java\"]", task.getFileScope(),
                "Greenfield retry must NOT mutate TaskEntity.fileScope in-place");
        List<String> effectiveScope = effectiveScopeCaptor.getValue();
        assertTrue(effectiveScope.contains("src/main/java/com/eneik/v2/App.java"));
        assertTrue(effectiveScope.contains(newJavaFile));
        assertFalse(effectiveScope.contains("../outside.java"));
        assertFalse(effectiveScope.contains("/etc/passwd"));
        assertFalse(effectiveScope.contains(".git/config"));
    }

    @Test
    @DisplayName("Gate 24-2 (D003/D010): filterSafeGreenfieldPaths blocks /abs, dir/, ../escape, .git/config, drives, wildcards while admitting safe relative paths")
    void gate24_2_filterSafeGreenfieldPathsRejectsUnsafeAndAdmitsSafeRelativePaths() {
        List<String> filtered = DeepSeekWorktreeExecutionEngine.filterSafeGreenfieldPaths(List.of(
                "/abs/file.java",
                "dir/",
                "../escape.java",
                "src/../escape.java",
                ".git/config",
                "nested/.GIT/hooks/pre-commit",
                "C:\\Windows\\win.ini",
                "./C:/evil.java",
                "src//double.java",
                "src/*.java",
                "src/file?.java",
                "./",
                ".",
                "src/bad\nname.java",
                "./src/main/java/NewService.java",
                "docs/API.md",
                "src/main/java/NewService.java"
        ));

        assertEquals(List.of("src/main/java/NewService.java", "docs/API.md"), filtered);
    }

    @Test
    @DisplayName("Gate 22-2 (D008): Bounded 1-step greenfield retry terminates deterministically after 1 retry (2 calls total) when attempt #2 still returns SCOPE_INSUFFICIENT")
    void greenfieldRetryTerminatesDeterministicallyAfterOneRetry(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        List<JulesSessionEntity> savedStates = new ArrayList<>();
        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedStates.add(s);
            return s;
        });

        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of(
                "pom.xml",
                "src/main/java/com/eneik/v2/App.java"
        ));
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of());

        DeepSeekResponse repeatedScopeInsufficient = new DeepSeekResponse(
                "Still missing greenfield file", "refusal", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of("src/main/java/com/eneik/v2/NewEngineService.java"),
                List.of(), 100, 50, 20, "deepseek-chat", "{}"
        );
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(repeatedScopeInsufficient);

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Stubborn SCOPE_INSUFFICIENT greenfield task");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertTrue(result.errorMessage().startsWith("SCOPE_INSUFFICIENT (NON_EXISTENT_FILES)"),
                "Expected SCOPE_INSUFFICIENT (NON_EXISTENT_FILES), got: " + result.errorMessage());
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());
        verify(mockWorktreeManager, never()).applyPatches(any(), any());
        verify(mockVerifier, never()).runVerification(any(), any());

        JulesSessionEntity lastSaved = savedStates.get(savedStates.size() - 1);
        assertEquals("scope_insufficient", lastSaved.getStatus());
        assertEquals(BelnapStatus.NEITHER.name(), lastSaved.getBelnapStatus());
        assertTrue(lastSaved.getClosureReason().startsWith("SCOPE_INSUFFICIENT (NON_EXISTENT_FILES)"));
    }

    @Test
    @DisplayName("Gate 22-3 (4B invariant): Cross-stack poisoned SCOPE_INSUFFICIENT (app/main.py in pom.xml repo) fails fast on attempt #1 with 0 retries and Belnap FALSE")
    void crossStackPoisonedScopeFailsFastWithZeroRetriesAndBelnapFalse(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer realScopeEnforcer = new FileScopeEnforcer();
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        List<JulesSessionEntity> savedStates = new ArrayList<>();
        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedStates.add(s);
            return s;
        });

        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of(
                "pom.xml",
                "src/main/java/com/eneik/v2/App.java"
        ));

        DeepSeekResponse poisonedResponse = new DeepSeekResponse(
                "Missing Python entrypoint", "rat", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of("app/main.py"),
                List.of(), 80, 40, 15, "deepseek-chat", "{}"
        );
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(poisonedResponse);

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, realScopeEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Foreign Python scope task");
        task.setFileScope("[\"src/main/java/com/eneik/v2/App.java\"]");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertEquals(BelnapStatus.FALSE, result.belnapStatus());
        assertTrue(result.errorMessage().startsWith("POISONED_CROSS_STACK_SCOPE_INSUFFICIENT"),
                "Expected POISONED_CROSS_STACK_SCOPE_INSUFFICIENT, got: " + result.errorMessage());
        verify(mockClient, times(1)).generateSolution(any(), any(), any(), any());
        verify(mockWorktreeManager, never()).applyPatches(any(), any());
        assertEquals("[\"src/main/java/com/eneik/v2/App.java\"]", task.getFileScope(),
                "Poisoned cross-stack path must never be admitted into task fileScope");

        JulesSessionEntity lastSaved = savedStates.get(savedStates.size() - 1);
        assertEquals("scope_insufficient", lastSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), lastSaved.getBelnapStatus());
        assertTrue(lastSaved.getClosureReason().startsWith("POISONED_CROSS_STACK_SCOPE_INSUFFICIENT"));
    }

    @Test
    @DisplayName("Gate 27-3a (D003/D013): Retries with compact search_replace reflectionFeedback when draft #1 throws DeepSeekOutputTruncatedException and completes on valid draft #2")
    void gate27_3a_retriesWithCompactDirectiveOnDraft1TruncationAndSucceedsOnDraft2(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of("pom.xml", "src/main/java/App.java"));
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/java/App.java"));

        DeepSeekResponse validDraft2 = new DeepSeekResponse(
                "Compact patch", "BARCAN-02", ScopeStatus.SUFFICIENT, List.of(),
                List.of(new PatchOperation("src/main/java/App.java", "MODIFY", "PATCH_BLOCKS", null, List.of())),
                100, 50, 120, "deepseek-chat", "{}"
        );
        ArgumentCaptor<String> feedbackCaptor = ArgumentCaptor.forClass(String.class);
        when(mockClient.generateSolution(any(), any(), any(), feedbackCaptor.capture()))
                .thenThrow(new DeepSeekOutputTruncatedException(
                        "DeepSeek output truncated (finish_reason=length)", "deepseek-chat", "length", 8192))
                .thenReturn(validDraft2);

        when(mockVerifier.runVerification(any(), any())).thenReturn(VerificationResult.success("BUILD SUCCESS"));
        when(mockPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.of(
                new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/eneik-factory-v2/pull/27", 27, "feat", "worker/t", "bot", false, "main", false, null)));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Compact retry on truncation");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertTrue(result.success(), "Draft #2 must recover after draft #1 truncation; got: " + result.errorMessage());
        assertEquals("https://github.com/eneikdru/eneik-factory-v2/pull/27", result.prUrl());
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());

        List<String> feedbacks = feedbackCaptor.getAllValues();
        assertNull(feedbacks.get(0), "Draft #1 must have null reflectionFeedback");
        assertNotNull(feedbacks.get(1), "Draft #2 must carry compact reflectionFeedback");
        assertTrue(feedbacks.get(1).contains("search_replace"), "Feedback must advise compact search_replace");
        assertTrue(feedbacks.get(1).contains("rationale"), "Feedback must advise concise rationale");
    }

    @Test
    @DisplayName("Gate 27-3b (D008): Propagates DeepSeekOutputTruncatedException failure on final draft without expanding maxAttempts")
    void gate27_3b_propagatesFailureWhenFinalDraftAlsoTruncates(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        List<JulesSessionEntity> savedStates = new ArrayList<>();
        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedStates.add(s);
            return s;
        });
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of("pom.xml"));

        when(mockClient.generateSolution(any(), any(), any(), any()))
                .thenThrow(new DeepSeekOutputTruncatedException(
                        "DeepSeek output truncated (finish_reason=length)", "deepseek-chat", "length", 8192));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Repeated truncation task");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertEquals(BelnapStatus.FALSE, result.belnapStatus());
        assertTrue(result.errorMessage().contains("truncated"));
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());
        verify(mockWorktreeManager, never()).applyPatches(any(), any());
        verify(mockPrService, never()).createPullRequest(any(), any(), any(), any(), any());

        JulesSessionEntity lastSaved = savedStates.get(savedStates.size() - 1);
        assertEquals("closed_no_code", lastSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), lastSaved.getBelnapStatus());
        assertTrue(lastSaved.getClosureReason().contains("truncated"));
    }

    @Test
    @DisplayName("Authorized polyglot declaredScope allows 1-step greenfield retry instead of POISONED_CROSS_STACK_SCOPE_INSUFFICIENT")
    void authorizedPolyglotDeclaredScopeTriggersGreenfieldRetryInsteadOfPoisoning(@TempDir Path tempDir) throws Exception {
        List<String> repoFiles = List.of("pom.xml", "src/main/java/App.java");

        assertFalse(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("scripts/benchmark.py"), repoFiles, List.of("scripts/benchmark.py")));
        assertFalse(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("./scripts\\benchmark.py"), repoFiles, List.of("scripts/benchmark.py")));
        assertFalse(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("scripts/benchmark.py"), repoFiles, List.of("scripts/")));
        assertFalse(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("scripts/benchmark.py"), repoFiles, List.of("scripts/*.py")));

        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer realScopeEnforcer = spy(new FileScopeEnforcer());
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(repoFiles);
        doReturn(List.of("scripts/benchmark.py")).when(realScopeEnforcer).readGitStatusPorcelain(tempDir);

        DeepSeekResponse attempt1ScopeInsufficient = new DeepSeekResponse(
                "Missing declared polyglot script", "file does not exist yet", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of("scripts/benchmark.py"),
                List.of(), 90, 40, 20, "deepseek-chat", "{}"
        );
        PatchOperation createdScript = new PatchOperation(
                "scripts/benchmark.py", "CREATE", "FULL_CONTENT", "print('ok')\n", List.of());
        DeepSeekResponse attempt2Sufficient = new DeepSeekResponse(
                "Created polyglot script", "created from scratch", ScopeStatus.SUFFICIENT,
                List.of(),
                List.of(createdScript), 110, 50, 30, "deepseek-chat", "{}"
        );

        when(mockClient.generateSolution(any(), any(), any(), any()))
                .thenReturn(attempt1ScopeInsufficient, attempt2Sufficient);
        when(mockVerifier.runVerification(any(), any())).thenReturn(VerificationResult.success("BUILD SUCCESS"));
        when(mockPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.of(
                new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/eneik-factory-v2/pull/29", 29, "feat", "worker/t", "bot", false, "main", false, null)));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, realScopeEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Create Python benchmark script in Maven repo");
        task.setFileScope("[\"scripts/benchmark.py\"]");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertTrue(result.success(), "Authorized polyglot greenfield task must succeed via 1-step retry; got: " + result.errorMessage());
        assertEquals("https://github.com/eneikdru/eneik-factory-v2/pull/29", result.prUrl());
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());
        verify(mockWorktreeManager, times(1)).applyPatches(tempDir, List.of(createdScript));
    }

    @Test
    @DisplayName("Unauthorized foreign-stack path not in declaredScope remains POISONED_CROSS_STACK_SCOPE_INSUFFICIENT")
    void unauthorizedForeignStackRemainsPoisonedWhenNotInDeclaredScope(@TempDir Path tempDir) throws Exception {
        List<String> repoFiles = List.of("pom.xml", "src/main/java/App.java");

        assertTrue(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("scripts/benchmark.py"), repoFiles, List.of("src/main/java/App.java")));
        assertTrue(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("scripts/benchmark.py"), repoFiles, List.of()));
        assertTrue(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("scripts/benchmark.py"), repoFiles));
        assertTrue(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("scripts/benchmark.py"), repoFiles, List.of("*", "**", "/", "..")));

        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer realScopeEnforcer = new FileScopeEnforcer();
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(repoFiles);

        DeepSeekResponse poisonedResponse = new DeepSeekResponse(
                "Missing unauthorized script", "rat", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of("scripts/benchmark.py"),
                List.of(), 80, 40, 15, "deepseek-chat", "{}"
        );
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(poisonedResponse);

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, realScopeEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Java-only task hallucinating Python");
        task.setFileScope("[\"src/main/java/App.java\"]");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertEquals(BelnapStatus.FALSE, result.belnapStatus());
        assertTrue(result.errorMessage().startsWith("POISONED_CROSS_STACK_SCOPE_INSUFFICIENT"),
                "Expected POISONED_CROSS_STACK_SCOPE_INSUFFICIENT, got: " + result.errorMessage());
        verify(mockClient, times(1)).generateSolution(any(), any(), any(), any());
        verify(mockWorktreeManager, never()).applyPatches(any(), any());
    }

    @Test
    @DisplayName("Mixed missing foreign-stack paths with one authorized and one hallucinated remain poisoned")
    void mixedScopeWithOneAuthorizedAndOneHallucinatedForeignFileIsPoisoned() {
        List<String> repoFiles = List.of("pom.xml", "src/main/java/App.java");

        assertTrue(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("scripts/benchmark.py", "hallucinated/other.py"),
                repoFiles,
                List.of("scripts/benchmark.py")));
        assertTrue(DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope(
                List.of("scripts/benchmark.py", "hallucinated/other.py"),
                repoFiles,
                List.of("scripts/")));
    }

    @Test
    @DisplayName("applyPatches search-block failure rolls back worktree, feeds reflection feedback, and recovers on next draft")
    void patchApplySearchBlockFailureRollsBackAndRecoversOnNextDraft(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of("pom.xml", "src/main/java/App.java"));
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of("pom.xml"));

        PatchOperation badPatch = new PatchOperation("pom.xml", "MODIFY", "PATCH_BLOCKS", null, List.of());
        PatchOperation goodPatch = new PatchOperation("pom.xml", "MODIFY", "FULL_CONTENT", "<project/>", List.of());
        DeepSeekResponse draft1 = new DeepSeekResponse(
                "Update pom", "draft 1", ScopeStatus.SUFFICIENT, List.of(),
                List.of(badPatch), 100, 50, 20, "deepseek-chat", "{\"draft\":1}");
        DeepSeekResponse draft2 = new DeepSeekResponse(
                "Update pom full", "draft 2", ScopeStatus.SUFFICIENT, List.of(),
                List.of(goodPatch), 120, 60, 30, "deepseek-chat", "{\"draft\":2}");

        ArgumentCaptor<String> feedbackCaptor = ArgumentCaptor.forClass(String.class);
        when(mockClient.generateSolution(any(), any(), any(), feedbackCaptor.capture()))
                .thenReturn(draft1, draft2);

        doThrow(new IllegalArgumentException("Search block not found in file 'pom.xml': [<version>0.0.1</version>]"))
                .doNothing()
                .when(mockWorktreeManager).applyPatches(eq(tempDir), any());

        when(mockVerifier.runVerification(any(), any())).thenReturn(VerificationResult.success("BUILD SUCCESS"));
        when(mockPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.of(
                new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/eneik-factory-v2/pull/30", 30, "feat", "worker/t", "bot", false, "main", false, null)));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Update pom.xml");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertTrue(result.success(), "Draft #2 must recover after draft #1 applyPatches failure; got: " + result.errorMessage());
        assertEquals("https://github.com/eneikdru/eneik-factory-v2/pull/30", result.prUrl());
        verify(mockEnforcer, times(1)).rollbackWorktree(tempDir);
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());
        verify(mockVerifier, times(1)).runVerification(tempDir, task);

        List<String> feedbacks = feedbackCaptor.getAllValues();
        assertNull(feedbacks.get(0));
        assertNotNull(feedbacks.get(1));
        assertTrue(feedbacks.get(1).contains("Search block not found in file 'pom.xml'"),
                "Draft #2 reflection feedback must carry patch failure details");
        assertTrue(feedbacks.get(1).contains("content"),
                "Draft #2 reflection feedback must instruct fallback to full content replacement");
    }

    @Test
    @DisplayName("Repeated identical applyPatches failure stops via Duhem-Quine anti-loop detector")
    void repeatedIdenticalPatchApplyFailureTriggersDuhemQuineLoopAndStops(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        List<JulesSessionEntity> savedStates = new ArrayList<>();
        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedStates.add(s);
            return s;
        });
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of("pom.xml"));
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of("pom.xml"));

        PatchOperation badPatch = new PatchOperation("pom.xml", "MODIFY", "PATCH_BLOCKS", null, List.of());
        DeepSeekResponse repeatedDraft = new DeepSeekResponse(
                "Update pom", "same draft", ScopeStatus.SUFFICIENT, List.of(),
                List.of(badPatch), 100, 50, 20, "deepseek-chat", "{\"same\":true}");
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(repeatedDraft);

        doThrow(new IllegalArgumentException("Search block not found in file 'pom.xml': [<missing/>]"))
                .when(mockWorktreeManager).applyPatches(eq(tempDir), any());

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Looping pom patch");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertEquals(BelnapStatus.FALSE, result.belnapStatus());
        assertNull(result.prUrl());
        assertTrue(result.errorMessage().startsWith("DUHEM_QUINE_LOOP_DETECTED"),
                "Expected DUHEM_QUINE_LOOP_DETECTED, got: " + result.errorMessage());
        assertTrue(result.errorMessage().contains("PATCH_APPLY_ERROR:"));
        verify(mockEnforcer, times(2)).rollbackWorktree(tempDir);
        verify(mockVerifier, never()).runVerification(any(), any());
        verify(mockPrService, never()).createPullRequest(any(), any(), any(), any(), any());

        JulesSessionEntity lastSaved = savedStates.get(savedStates.size() - 1);
        assertEquals("closed_no_code", lastSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), lastSaved.getBelnapStatus());
        assertTrue(lastSaved.getClosureReason().startsWith("DUHEM_QUINE_LOOP_DETECTED"));
    }

    @Test
    @DisplayName("Exhausting all draft attempts on distinct applyPatches failures returns honest failed result with rollback")
    void exhaustingAllDraftsOnPatchApplyFailuresReturnsHonestFailureWithRollback(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        List<JulesSessionEntity> savedStates = new ArrayList<>();
        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedStates.add(s);
            return s;
        });
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of("pom.xml", "src/main/java/App.java"));
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of("pom.xml", "src/main/java/App.java"));

        DeepSeekResponse draft1 = new DeepSeekResponse(
                "Attempt 1", "rat 1", ScopeStatus.SUFFICIENT, List.of(),
                List.of(new PatchOperation("pom.xml", "MODIFY", "PATCH_BLOCKS", null, List.of())),
                100, 50, 20, "deepseek-chat", "{\"attempt\":1}");
        DeepSeekResponse draft2 = new DeepSeekResponse(
                "Attempt 2", "rat 2", ScopeStatus.SUFFICIENT, List.of(),
                List.of(new PatchOperation("src/main/java/App.java", "MODIFY", "PATCH_BLOCKS", null, List.of())),
                110, 55, 25, "deepseek-chat", "{\"attempt\":2}");
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(draft1, draft2);

        doThrow(new IllegalArgumentException("Search block not found in file 'pom.xml': [<a/>]"))
                .doThrow(new IllegalArgumentException("Search block not found in file 'src/main/java/App.java': [void old()]"))
                .when(mockWorktreeManager).applyPatches(eq(tempDir), any());

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Exhausted patch attempts");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertEquals(BelnapStatus.FALSE, result.belnapStatus());
        assertNull(result.prUrl());
        assertTrue(result.errorMessage().startsWith("PATCH_APPLY_FAILED:"),
                "Expected PATCH_APPLY_FAILED, got: " + result.errorMessage());
        assertTrue(result.errorMessage().contains("Search block not found in file 'src/main/java/App.java'"));
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());
        verify(mockEnforcer, times(2)).rollbackWorktree(tempDir);
        verify(mockVerifier, never()).runVerification(any(), any());
        verify(mockPrService, never()).createPullRequest(any(), any(), any(), any(), any());

        JulesSessionEntity lastSaved = savedStates.get(savedStates.size() - 1);
        assertEquals("closed_no_code", lastSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), lastSaved.getBelnapStatus());
        assertTrue(lastSaved.getClosureReason().contains("Search block not found in file 'src/main/java/App.java'"));
    }

    @Test
    @DisplayName("Expands read-only context once for existing missing files with parenthetical notes without widening write scope")
    void expandsReadOnlyContextOnceForExistingMissingFilesWithoutWideningWriteScope(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });

        List<String> repoFiles = List.of(
                "pom.xml",
                "src/main/java/com/app/EffectiveWeightCalculator.java",
                "src/main/java/com/app/Tier.java",
                "src/main/java/com/app/TargetService.java"
        );
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(repoFiles);
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/java/com/app/TargetService.java"));
        when(mockWorktreeManager.readScopedFiles(tempDir, List.of("src/main/java/com/app/TargetService.java")))
                .thenReturn("FILE: src/main/java/com/app/TargetService.java\nclass TargetService {}");
        when(mockWorktreeManager.readScopedFiles(tempDir, List.of(
                "src/main/java/com/app/EffectiveWeightCalculator.java",
                "src/main/java/com/app/Tier.java")))
                .thenReturn("FILE: EffectiveWeightCalculator.java\npublic class EffectiveWeightCalculator {}\nFILE: Tier.java\npublic enum Tier { A, B }");

        DeepSeekResponse draft1 = new DeepSeekResponse(
                "Need existing APIs", "missing read-only context", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of(
                        "src/main/java/com/app/EffectiveWeightCalculator.java (readable in tree, but its exact public API is missing)",
                        "./src\\main\\java\\com\\app\\Tier.java (declared scope is null)",
                        "../etc/passwd",
                        ".git/config",
                        "src/main/java/com/app/DoesNotExist.java"
                ),
                List.of(), 100, 40, 15, "deepseek-chat", "{\"draft\":1}"
        );
        DeepSeekResponse draft2 = new DeepSeekResponse(
                "Implemented target service", "read-only context sufficient", ScopeStatus.SUFFICIENT,
                List.of(),
                List.of(new PatchOperation("src/main/java/com/app/TargetService.java", "MODIFY", "FULL_CONTENT",
                        "class TargetService { Tier t = Tier.A; }", List.of())),
                180, 70, 25, "deepseek-chat", "{\"draft\":2}"
        );

        ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> feedbackCaptor = ArgumentCaptor.forClass(String.class);
        when(mockClient.generateSolution(any(), contextCaptor.capture(), any(), feedbackCaptor.capture()))
                .thenReturn(draft1, draft2);
        when(mockVerifier.runVerification(any(), any())).thenReturn(VerificationResult.success("BUILD SUCCESS"));
        when(mockPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.of(
                new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/eneik-factory-v2/pull/38", 38, "feat", "worker/t", "bot", false, "main", false, null)));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Use EffectiveWeightCalculator and Tier");
        task.setFileScope("[\"src/main/java/com/app/TargetService.java\"]");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertTrue(result.success(), "Expected read-only context expansion retry to succeed; got: " + result.errorMessage());
        assertEquals("https://github.com/eneikdru/eneik-factory-v2/pull/38", result.prUrl());
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());
        verify(mockWorktreeManager, times(1)).readScopedFiles(tempDir, List.of(
                "src/main/java/com/app/EffectiveWeightCalculator.java",
                "src/main/java/com/app/Tier.java"));
        verify(mockEnforcer, times(1)).enforce(tempDir, task);
        verify(mockEnforcer, never()).enforce(eq(tempDir), eq(task), anyList());

        List<String> contexts = contextCaptor.getAllValues();
        assertFalse(contexts.get(0).contains("public enum Tier"));
        assertTrue(contexts.get(1).contains("public class EffectiveWeightCalculator"));
        assertTrue(contexts.get(1).contains("public enum Tier"));

        List<String> feedbacks = feedbackCaptor.getAllValues();
        assertNull(feedbacks.get(0));
        assertNotNull(feedbacks.get(1));
        assertTrue(feedbacks.get(1).contains("read-only"));
        assertTrue(feedbacks.get(1).contains("scope_status=\"SUFFICIENT\""));
    }

    @Test
    @DisplayName("Terminates deterministically after one read-only context expansion when second draft still returns SCOPE_INSUFFICIENT")
    void terminatesAfterSingleReadOnlyContextExpansionWhenSecondDraftStillInsufficient(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        List<JulesSessionEntity> savedStates = new ArrayList<>();
        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedStates.add(s);
            return s;
        });

        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(List.of("pom.xml", "src/main/java/com/app/Tier.java"));
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of());
        when(mockWorktreeManager.readScopedFiles(tempDir, List.of())).thenReturn("");
        when(mockWorktreeManager.readScopedFiles(tempDir, List.of("src/main/java/com/app/Tier.java")))
                .thenReturn("FILE: Tier.java\npublic enum Tier {}");

        DeepSeekResponse stubbornScopeInsufficient = new DeepSeekResponse(
                "Still need Tier", "still missing", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of("src/main/java/com/app/Tier.java (already in repo tree)"),
                List.of(), 90, 35, 10, "deepseek-chat", "{}"
        );
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(stubbornScopeInsufficient);

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Stubborn existing-file scope insufficient");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertEquals(BelnapStatus.FALSE, result.belnapStatus());
        assertTrue(result.errorMessage().startsWith("SCOPE_INSUFFICIENT: missing"),
                "Existing file with parenthetical note must not be misclassified as NON_EXISTENT_FILES; got: " + result.errorMessage());
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());
        verify(mockWorktreeManager, times(1)).readScopedFiles(tempDir, List.of("src/main/java/com/app/Tier.java"));
        verify(mockWorktreeManager, never()).applyPatches(any(), any());
        verify(mockVerifier, never()).runVerification(any(), any());

        JulesSessionEntity lastSaved = savedStates.get(savedStates.size() - 1);
        assertEquals("scope_insufficient", lastSaved.getStatus());
        assertEquals(BelnapStatus.NEITHER.name(), lastSaved.getBelnapStatus());
    }

    @Test
    @DisplayName("Normalizes parenthetical notes in missingFiles and caps existing read-only paths at twelve")
    void normalizesParentheticalNotesAndCapsExistingReadOnlyPathsAtTwelve() {
        List<String> repoFiles = new ArrayList<>();
        List<String> missingFiles = new ArrayList<>();
        for (int i = 1; i <= 15; i++) {
            String path = "src/main/java/com/app/File" + i + ".java";
            repoFiles.add(path);
            missingFiles.add("./" + path.replace('/', '\\') + " (readable in tree, content missing)");
        }
        missingFiles.add("../secret.txt");
        missingFiles.add("/etc/passwd");
        missingFiles.add(".git/HEAD");
        missingFiles.add("src/main/java/com/app/Absent.java (not created yet)");

        assertEquals("src/main/java/com/app/File1.java",
                DeepSeekWorktreeExecutionEngine.extractRequestedRepoPath("./src\\main\\java\\com\\app\\File1.java (note)"));
        assertFalse(DeepSeekWorktreeExecutionEngine.areAllMissingFilesAbsent(
                List.of("src/main/java/com/app/File1.java (readable in tree)"), repoFiles));

        List<String> resolved = DeepSeekWorktreeExecutionEngine.resolveExistingRepoPaths(missingFiles, repoFiles);
        assertEquals(12, resolved.size());
        assertEquals("src/main/java/com/app/File1.java", resolved.get(0));
        assertEquals("src/main/java/com/app/File12.java", resolved.get(11));
    }

    @Test
    @DisplayName("Gate WO-52-1 (D002/D008/D013): Mixed SCOPE_INSUFFICIENT (existing + same-stack greenfield) expands read-only context on draft #1, admits only non-existent greenfield paths on draft #2, and succeeds on draft #3")
    void mixedScopeInsufficientRecoversViaContextExpansionThenGreenfieldRetry(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });

        List<String> repoFiles = List.of(
                "pom.xml",
                "src/main/java/com/app/EffectiveWeightCalculator.java",
                "src/main/java/com/app/TargetService.java"
        );
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(repoFiles);
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/java/com/app/TargetService.java"));
        when(mockWorktreeManager.readScopedFiles(tempDir, List.of("src/main/java/com/app/TargetService.java")))
                .thenReturn("FILE: TargetService.java\nclass TargetService {}");
        when(mockWorktreeManager.readScopedFiles(tempDir, List.of("src/main/java/com/app/EffectiveWeightCalculator.java")))
                .thenReturn("FILE: EffectiveWeightCalculator.java\npublic class EffectiveWeightCalculator {}");

        DeepSeekResponse draft1 = new DeepSeekResponse(
                "Need existing API and helper", "mixed missing", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of(
                        "src/main/java/com/app/EffectiveWeightCalculator.java (readable in tree)",
                        "src/main/java/com/app/NewHelper.java (not created yet)"
                ),
                List.of(), 100, 40, 15, "deepseek-chat", "{\"draft\":1}"
        );
        DeepSeekResponse draft2 = new DeepSeekResponse(
                "Still need greenfield NewHelper.java", "mixed missing on retry", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of(
                        "src/main/java/com/app/EffectiveWeightCalculator.java",
                        "src/main/java/com/app/NewHelper.java",
                        "../escape/Evil.java"
                ),
                List.of(), 110, 45, 18, "deepseek-chat", "{\"draft\":2}"
        );
        DeepSeekResponse draft3 = new DeepSeekResponse(
                "Implemented TargetService and NewHelper", "sufficient after greenfield admit", ScopeStatus.SUFFICIENT,
                List.of(),
                List.of(
                        new PatchOperation("src/main/java/com/app/TargetService.java", "MODIFY", "FULL_CONTENT",
                                "class TargetService {}", List.of()),
                        new PatchOperation("src/main/java/com/app/NewHelper.java", "CREATE", "FULL_CONTENT",
                                "class NewHelper {}", List.of())
                ),
                180, 70, 25, "deepseek-chat", "{\"draft\":3}"
        );

        ArgumentCaptor<String> feedbackCaptor = ArgumentCaptor.forClass(String.class);
        when(mockClient.generateSolution(any(), any(), any(), feedbackCaptor.capture()))
                .thenReturn(draft1, draft2, draft3);
        when(mockVerifier.runVerification(any(), any())).thenReturn(VerificationResult.success("BUILD SUCCESS"));
        when(mockPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.of(
                new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/eneik-factory-v2/pull/52", 52, "feat", "worker/t", "bot", false, "main", false, null)));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Mixed existing and greenfield scope insufficient");
        task.setFileScope("[\"src/main/java/com/app/TargetService.java\"]");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertTrue(result.success(), "Mixed SCOPE_INSUFFICIENT should recover on draft #3; got: " + result.errorMessage());
        assertEquals("https://github.com/eneikdru/eneik-factory-v2/pull/52", result.prUrl());
        verify(mockClient, times(3)).generateSolution(any(), any(), any(), any());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> expandedScopeCaptor = ArgumentCaptor.forClass(List.class);
        verify(mockEnforcer, times(1)).enforce(eq(tempDir), eq(task), expandedScopeCaptor.capture());
        verify(mockEnforcer, never()).enforce(tempDir, task);
        assertEquals(
                List.of("src/main/java/com/app/TargetService.java", "src/main/java/com/app/NewHelper.java"),
                expandedScopeCaptor.getValue());

        List<String> feedbacks = feedbackCaptor.getAllValues();
        assertNull(feedbacks.get(0));
        assertTrue(feedbacks.get(1).contains("Read-only context expansion"));
        assertTrue(feedbacks.get(2).contains("Greenfield creation retry"));
        assertTrue(feedbacks.get(2).contains("src/main/java/com/app/NewHelper.java"));
        assertFalse(feedbacks.get(2).contains("../escape/Evil.java"));
    }

    @Test
    @DisplayName("Gate WO-52-2 (4B invariant): Mixed SCOPE_INSUFFICIENT containing unauthorized foreign-stack path is still blocked as POISONED_CROSS_STACK_SCOPE_INSUFFICIENT with Belnap FALSE")
    void mixedScopeInsufficientWithUnauthorizedForeignStackRemainsPoisoned(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        List<JulesSessionEntity> savedStates = new ArrayList<>();
        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedStates.add(s);
            return s;
        });

        List<String> repoFiles = List.of("pom.xml", "src/main/java/com/app/TargetService.java");
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(repoFiles);
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/java/com/app/TargetService.java"));
        when(mockWorktreeManager.readScopedFiles(tempDir, List.of("src/main/java/com/app/TargetService.java")))
                .thenReturn("FILE: TargetService.java\nclass TargetService {}");

        DeepSeekResponse mixedForeign = new DeepSeekResponse(
                "Need TargetService and python script", "missing foreign", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of("src/main/java/com/app/TargetService.java", "app/main.py"),
                List.of(), 90, 35, 10, "deepseek-chat", "{}"
        );
        when(mockClient.generateSolution(any(), any(), any(), any())).thenReturn(mixedForeign);

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Mixed existing and unauthorized python file");
        task.setFileScope("[\"src/main/java/com/app/TargetService.java\"]");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertEquals(BelnapStatus.FALSE, result.belnapStatus());
        assertTrue(result.errorMessage().startsWith("POISONED_CROSS_STACK_SCOPE_INSUFFICIENT"),
                "Expected POISONED_CROSS_STACK_SCOPE_INSUFFICIENT, got: " + result.errorMessage());
        verify(mockClient, times(2)).generateSolution(any(), any(), any(), any());
        verify(mockWorktreeManager, never()).applyPatches(any(), any());
        verify(mockVerifier, never()).runVerification(any(), any());

        JulesSessionEntity lastSaved = savedStates.get(savedStates.size() - 1);
        assertEquals("scope_insufficient", lastSaved.getStatus());
        assertEquals(BelnapStatus.FALSE.name(), lastSaved.getBelnapStatus());
    }

    @Test
    @DisplayName("Popper D008/WO #60-B: Context expansion allows 4 attempts and reflectionFeedback surfaces Surefire AssertionFailedError")
    void testContextExpansionAllowsFourAttemptsAndExtractsSurefireFeedback(@TempDir Path tempDir) throws Exception {
        DeepSeekApiClient mockClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager mockWorktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer mockEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner mockVerifier = mock(LocalVerificationRunner.class);
        JulesSessionRepository mockSessionRepo = mock(JulesSessionRepository.class);
        AccountRepository mockAccountRepo = mock(AccountRepository.class);
        GitHubPullRequestService mockPrService = mock(GitHubPullRequestService.class);

        when(mockSessionRepo.save(any())).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });

        List<String> repoFiles = List.of(
                "pom.xml",
                "src/main/resources/db/migration/V1__init.sql",
                "src/test/java/com/eneik/factory/MigrationTest.java"
        );
        when(mockWorktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(mockWorktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(mockWorktreeManager.listRepositoryFiles(any())).thenReturn(repoFiles);
        when(mockEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/resources/db/migration/V1__init.sql"));
        when(mockWorktreeManager.readScopedFiles(any(), any())).thenReturn("-- sql");

        DeepSeekResponse draft1Scope = new DeepSeekResponse(
                "Need test", "missing context", ScopeStatus.SCOPE_INSUFFICIENT,
                List.of("src/test/java/com/eneik/factory/MigrationTest.java"), List.of(), 10, 5, 2, "deepseek-chat", "{}"
        );
        DeepSeekResponse draft2Bad = new DeepSeekResponse("Patch 2", "ok", ScopeStatus.SUFFICIENT, List.of(), List.of(), 10, 5, 2, "deepseek-chat", "{2}");
        DeepSeekResponse draft3Bad = new DeepSeekResponse("Patch 3", "ok", ScopeStatus.SUFFICIENT, List.of(), List.of(), 10, 5, 2, "deepseek-chat", "{3}");
        DeepSeekResponse draft4Good = new DeepSeekResponse("Patch 4", "ok", ScopeStatus.SUFFICIENT, List.of(), List.of(), 10, 5, 2, "deepseek-chat", "{4}");

        when(mockClient.generateSolution(any(), any(), any(), any()))
                .thenReturn(draft1Scope, draft2Bad, draft3Bad, draft4Good);

        String verboseFailure = "[INFO] Scanning for projects...\n"
                + "[ERROR] Tests run: 1, Failures: 1, Errors: 0 <<< FAILURE!\n"
                + "org.opentest4j.AssertionFailedError: expected: <1> but was: <8>\n"
                + "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test: "
                + "x".repeat(700);
        when(mockVerifier.runVerification(any(), any()))
                .thenReturn(com.eneik.production.services.worker.verification.VerificationResult.failure(1, verboseFailure, "SUREFIRE_FAILURE_1"))
                .thenReturn(com.eneik.production.services.worker.verification.VerificationResult.failure(1, verboseFailure, "SUREFIRE_FAILURE_2"))
                .thenReturn(com.eneik.production.services.worker.verification.VerificationResult.success(0, "Tests run: 1, Failures: 0"));

        when(mockPrService.createPullRequest(any(), any(), any(), any(), any()))
                .thenReturn(Optional.of(new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/eneik-factory-v2/pull/100", 100, "Fix migration",
                        "worker/ds-branch", "agent", false, "main", false, java.time.Instant.now()
                )));

        DeepSeekWorktreeExecutionEngine engine = new DeepSeekWorktreeExecutionEngine(
                mockClient, mockWorktreeManager, mockEnforcer, mockVerifier,
                mockSessionRepo, mockAccountRepo, mockPrService);

        ProjectEntity project = new ProjectEntity();
        project.setName("eneik-factory-v2");
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Fix migration");
        task.setFileScope("[\"src/main/resources/db/migration/V1__init.sql\"]");
        task.setProject(project);

        WorkerDispatchResult result = engine.dispatch(task, null, "IMPLEMENTER");
        assertTrue(result.success(), "Task should succeed on draft #4 after context expansion; got: " + result.errorMessage());

        ArgumentCaptor<String> feedbackCaptor = ArgumentCaptor.forClass(String.class);
        verify(mockClient, times(4)).generateSolution(any(), any(), any(), feedbackCaptor.capture());
        String draft3Feedback = feedbackCaptor.getAllValues().get(2);
        assertNotNull(draft3Feedback);
        assertTrue(draft3Feedback.contains("AssertionFailedError"), "Feedback must contain AssertionFailedError, got: " + draft3Feedback);
        assertTrue(draft3Feedback.contains("<<< FAILURE!"), "Feedback must contain <<< FAILURE!, got: " + draft3Feedback);
    }
}
