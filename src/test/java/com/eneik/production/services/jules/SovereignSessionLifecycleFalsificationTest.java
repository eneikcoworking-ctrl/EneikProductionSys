package com.eneik.production.services.jules;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.AccountStatus;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.TargetContext;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.DesignShopCycleRepository;
import com.eneik.production.repositories.FeatureThreadRepository;
import com.eneik.production.repositories.JulesActivityResponseRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.PrReviewRepository;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.repositories.ReviewConcernRepository;
import com.eneik.production.repositories.RoleRepository;
import com.eneik.production.repositories.TaskConflictRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.repositories.WishlistRepository;
import com.eneik.production.services.ClaimService;
import com.eneik.production.services.ClientDeliverableReadinessService;
import com.eneik.production.services.FalsificationCycleService;
import com.eneik.production.services.GeminiContextService;
import com.eneik.production.services.MLPredictionServiceClient;
import com.eneik.production.services.PersistentWorkerSessionService;
import com.eneik.production.services.ProjectFlowService;
import com.eneik.production.services.RoleCapabilityLoader;
import com.eneik.production.services.WishlistContentSimilarityMatcher;
import com.eneik.production.services.accounts.AccountHealthService;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.monitor.PrReviewPipelineService;
import com.eneik.production.services.monitor.SystemProgressTracker;
import com.eneik.production.services.settings.SystemSettingsService;
import com.eneik.production.services.stitch.StitchClient;
import com.eneik.production.services.worker.DeepSeekWorktreeExecutionEngine;
import com.eneik.production.services.worker.JulesExecutionEngine;
import com.eneik.production.services.worker.WorkerExecutionRouter;
import com.eneik.production.services.worker.agy.LocalAgyCliClient;
import com.eneik.production.services.worker.agy.LocalAgyWorktreeExecutionEngine;
import com.eneik.production.services.worker.deepseek.DeepSeekApiClient;
import com.eneik.production.services.worker.deepseek.DeepSeekQuotaExhaustedException;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.deepseek.ScopeStatus;
import com.eneik.production.services.worker.verification.LocalVerificationRunner;
import com.eneik.production.services.worker.verification.VerificationResult;
import com.eneik.production.services.worker.worktree.FileScopeEnforcer;
import com.eneik.production.services.worker.worktree.GitWorktreeExecutionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Popperian falsification barriers for unified sovereign session lifecycle:
 * verifies single canonical session reuse across async dispatch and HYBRID failover,
 * zero superseded ghosts, and cleanup on executor rejection.
 */
class SovereignSessionLifecycleFalsificationTest {

    private Map<UUID, JulesSessionEntity> sessionStore;
    private List<String> observedStatuses;
    private JulesSessionRepository sessionRepository;
    private AccountRepository accountRepository;
    private TaskRepository taskRepository;
    private ClaimService claimService;
    private SystemSettingsService settingsService;
    private GitHubPullRequestService githubPrService;
    private JulesDispatchService dispatchService;

    @BeforeEach
    void setUp() {
        sessionStore = new ConcurrentHashMap<>();
        observedStatuses = new ArrayList<>();

        sessionRepository = mock(JulesSessionRepository.class);
        accountRepository = mock(AccountRepository.class);
        taskRepository = mock(TaskRepository.class);
        claimService = mock(ClaimService.class);
        settingsService = mock(SystemSettingsService.class);
        githubPrService = mock(GitHubPullRequestService.class);

        when(sessionRepository.save(any(JulesSessionEntity.class))).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) {
                s.setId(UUID.randomUUID());
            }
            if (s.getStatus() != null) {
                observedStatuses.add(s.getStatus());
            }
            sessionStore.put(s.getId(), s);
            return s;
        });
        when(sessionRepository.findById(any(UUID.class))).thenAnswer(inv ->
                Optional.ofNullable(sessionStore.get(inv.getArgument(0))));
        when(sessionRepository.findByTaskId(any(UUID.class))).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            return sessionStore.values().stream()
                    .filter(s -> tid.equals(s.getTaskId()))
                    .toList();
        });
        when(sessionRepository.claimPrOpenedWorkflow(any(UUID.class), any(Instant.class), any(Instant.class))).thenReturn(1);

        SessionLifecycleService lifecycleService = mock(SessionLifecycleService.class);

        dispatchService = new JulesDispatchService(
                mock(JulesApiClient.class),
                sessionRepository,
                mock(JulesActivityResponseRepository.class),
                mock(WishlistRepository.class),
                accountRepository,
                taskRepository,
                mock(TaskConflictRepository.class),
                claimService,
                mock(RoleCapabilityLoader.class),
                mock(PrReviewPipelineService.class),
                mock(MLPredictionServiceClient.class),
                mock(RoleRepository.class),
                githubPrService,
                mock(PrReviewRepository.class),
                mock(SystemProgressTracker.class),
                mock(ProjectFlowService.class),
                mock(FalsificationCycleService.class),
                mock(FeatureThreadRepository.class),
                mock(ClientDeliverableReadinessService.class),
                mock(PersistentWorkerSessionService.class),
                mock(ProjectRepository.class),
                mock(WishlistContentSimilarityMatcher.class),
                settingsService,
                mock(GeminiContextService.class),
                mock(ReviewConcernRepository.class),
                mock(AccountHealthService.class),
                lifecycleService,
                mock(DesignShopCycleRepository.class),
                mock(StitchClient.class),
                "prefix/",
                null
        );
        ReflectionTestUtils.setField(dispatchService, "self", dispatchService);
        dispatchService.setSovereignWorkerExecutor(new DirectExecutorService());
    }

    @Test
    @DisplayName("Async LOCAL_AGY dispatch reuses preSavedId with zero superseded ghosts and triggers handlePrOpenedWorkflow")
    void asyncLocalAgyDispatchReusesPreSavedSessionAndInvokesPrOpenedWorkflow(@TempDir Path tempDir) throws Exception {
        when(settingsService.effectiveValue("worker_engine_mode")).thenReturn("LOCAL_AGY");

        LocalAgyCliClient agyClient = mock(LocalAgyCliClient.class);
        GitWorktreeExecutionManager worktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer fileScopeEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner verificationRunner = mock(LocalVerificationRunner.class);

        when(worktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(worktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(worktreeManager.listRepositoryFiles(any())).thenReturn(List.of("src/main/java/App.java"));
        when(fileScopeEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/java/App.java"));
        when(worktreeManager.readScopedFiles(any(), any())).thenReturn("// app");
        when(agyClient.generateSolution(any(), any(), any(), any())).thenReturn(
                new DeepSeekResponse("Done", "ok", ScopeStatus.SUFFICIENT, List.of(), List.of(), 10, 10, 0, "gemini", "{}"));
        when(verificationRunner.runVerification(any(), any())).thenReturn(VerificationResult.success(0, "ok"));
        when(githubPrService.createPullRequest(any(), any(), any(), any(), any()))
                .thenReturn(Optional.of(new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/owner/repo/pull/101", 101, "title", "head", "author", false, "main", false, Instant.now())));

        LocalAgyWorktreeExecutionEngine localAgyEngine = new LocalAgyWorktreeExecutionEngine(
                agyClient, worktreeManager, fileScopeEnforcer, verificationRunner,
                sessionRepository, accountRepository, githubPrService);
        WorkerExecutionRouter router = new WorkerExecutionRouter(
                mock(DeepSeekWorktreeExecutionEngine.class),
                mock(JulesExecutionEngine.class),
                localAgyEngine,
                settingsService,
                accountRepository,
                sessionRepository);
        dispatchService.setWorkerExecutionRouter(router);

        TaskEntity task = createTask();
        AccountEntity localAccount = createAccount("remotecli3", "LOCAL_AGY");
        when(accountRepository.findById(localAccount.getId())).thenReturn(Optional.of(localAccount));
        when(taskRepository.findById(task.getId())).thenReturn(Optional.of(task));

        JulesDispatchResult dispatchResult = dispatchService.dispatch(task, localAccount.getId(), "IMPLEMENTER");

        assertNotNull(dispatchResult);
        assertTrue(dispatchResult.dispatched());
        assertEquals(1, sessionStore.size(), "Exactly one canonical session row must exist");
        assertFalse(observedStatuses.contains("superseded"), "No superseded ghost session may be created");
        JulesSessionEntity stored = sessionStore.values().iterator().next();
        assertNotNull(stored);
        assertEquals("pr_opened", stored.getStatus());
        assertEquals("LOCAL_AGY", stored.getWorkerEngine());
        assertEquals("https://github.com/owner/repo/pull/101", stored.getPrUrl());
        verify(sessionRepository).claimPrOpenedWorkflow(eq(stored.getId()), any(Instant.class), any(Instant.class));
        assertFalse(dispatchService.isSovereignSessionActive(stored), "Active tracking sets must be cleaned after completion");
    }

    @Test
    @DisplayName("Async DEEPSEEK_WORKTREE dispatch reuses preSavedId without superseded ghost and triggers handlePrOpenedWorkflow")
    void asyncDeepSeekDispatchReusesPreSavedSessionWithoutSupersededGhost(@TempDir Path tempDir) throws Exception {
        when(settingsService.effectiveValue("worker_engine_mode")).thenReturn("DEEPSEEK_WORKTREE");

        DeepSeekApiClient deepSeekClient = mock(DeepSeekApiClient.class);
        GitWorktreeExecutionManager worktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer fileScopeEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner verificationRunner = mock(LocalVerificationRunner.class);

        when(worktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(worktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(worktreeManager.listRepositoryFiles(any())).thenReturn(List.of("src/main/java/App.java"));
        when(fileScopeEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/java/App.java"));
        when(worktreeManager.readScopedFiles(any(), any())).thenReturn("// app");
        when(deepSeekClient.generateSolution(any(), any(), any(), any())).thenReturn(
                new DeepSeekResponse("Done", "ok", ScopeStatus.SUFFICIENT, List.of(), List.of(), 100, 50, 0, "deepseek-chat", "{}"));
        when(verificationRunner.runVerification(any(), any())).thenReturn(VerificationResult.success(0, "ok"));
        when(githubPrService.createPullRequest(any(), any(), any(), any(), any()))
                .thenReturn(Optional.of(new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/owner/repo/pull/102", 102, "title", "head", "author", false, "main", false, Instant.now())));

        DeepSeekWorktreeExecutionEngine deepSeekEngine = new DeepSeekWorktreeExecutionEngine(
                deepSeekClient, worktreeManager, fileScopeEnforcer, verificationRunner,
                sessionRepository, accountRepository, githubPrService);
        WorkerExecutionRouter router = new WorkerExecutionRouter(
                deepSeekEngine,
                mock(JulesExecutionEngine.class),
                mock(LocalAgyWorktreeExecutionEngine.class),
                settingsService,
                accountRepository,
                sessionRepository);
        dispatchService.setWorkerExecutionRouter(router);

        TaskEntity task = createTask();
        AccountEntity dsAccount = createAccount("deepseek-1", "DEEPSEEK");
        when(accountRepository.findById(dsAccount.getId())).thenReturn(Optional.of(dsAccount));
        when(taskRepository.findById(task.getId())).thenReturn(Optional.of(task));

        JulesDispatchResult dispatchResult = dispatchService.dispatch(task, dsAccount.getId(), "IMPLEMENTER");

        assertNotNull(dispatchResult);
        assertTrue(dispatchResult.dispatched());
        assertEquals(1, sessionStore.size(), "Exactly one canonical session row must exist for DEEPSEEK_WORKTREE");
        assertFalse(observedStatuses.contains("superseded"), "No superseded ghost session may be created");
        JulesSessionEntity stored = sessionStore.values().iterator().next();
        assertNotNull(stored);
        assertEquals("pr_opened", stored.getStatus());
        assertEquals("DEEPSEEK_WORKTREE", stored.getWorkerEngine());
        assertTrue(stored.getExternalSessionId().startsWith("deepseek-"));
        verify(sessionRepository).claimPrOpenedWorkflow(eq(stored.getId()), any(Instant.class), any(Instant.class));
        assertFalse(dispatchService.isSovereignSessionActive(stored));
    }

    @Test
    @DisplayName("HYBRID failover DeepSeek -> LOCAL_AGY reuses single canonical preSavedId with zero duplicate rows")
    void hybridFailoverFromDeepSeekToLocalAgyReusesSingleCanonicalSession(@TempDir Path tempDir) throws Exception {
        when(settingsService.effectiveValue("worker_engine_mode")).thenReturn("HYBRID");
        when(settingsService.effectiveValue("deepseek_api_key")).thenReturn("sk-test-key");

        DeepSeekApiClient deepSeekClient = mock(DeepSeekApiClient.class);
        LocalAgyCliClient agyClient = mock(LocalAgyCliClient.class);
        GitWorktreeExecutionManager worktreeManager = mock(GitWorktreeExecutionManager.class);
        FileScopeEnforcer fileScopeEnforcer = mock(FileScopeEnforcer.class);
        LocalVerificationRunner verificationRunner = mock(LocalVerificationRunner.class);

        when(worktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(worktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(worktreeManager.listRepositoryFiles(any())).thenReturn(List.of("src/main/java/App.java"));
        when(fileScopeEnforcer.parseDeclaredScope(any())).thenReturn(List.of("src/main/java/App.java"));
        when(worktreeManager.readScopedFiles(any(), any())).thenReturn("// app");

        when(deepSeekClient.generateSolution(any(), any(), any(), any()))
                .thenThrow(new DeepSeekQuotaExhaustedException("Insufficient Balance", 402));
        when(agyClient.generateSolution(any(), any(), any(), any())).thenReturn(
                new DeepSeekResponse("Recovered via LOCAL_AGY", "ok", ScopeStatus.SUFFICIENT, List.of(), List.of(), 0, 0, 0, "gemini", "{}"));
        when(verificationRunner.runVerification(any(), any())).thenReturn(VerificationResult.success(0, "ok"));
        when(githubPrService.createPullRequest(any(), any(), any(), any(), any()))
                .thenReturn(Optional.of(new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/owner/repo/pull/103", 103, "title", "head", "author", false, "main", false, Instant.now())));

        DeepSeekWorktreeExecutionEngine deepSeekEngine = new DeepSeekWorktreeExecutionEngine(
                deepSeekClient, worktreeManager, fileScopeEnforcer, verificationRunner,
                sessionRepository, accountRepository, githubPrService);
        LocalAgyWorktreeExecutionEngine localAgyEngine = new LocalAgyWorktreeExecutionEngine(
                agyClient, worktreeManager, fileScopeEnforcer, verificationRunner,
                sessionRepository, accountRepository, githubPrService);
        WorkerExecutionRouter router = new WorkerExecutionRouter(
                deepSeekEngine,
                mock(JulesExecutionEngine.class),
                localAgyEngine,
                settingsService,
                accountRepository,
                sessionRepository);
        dispatchService.setWorkerExecutionRouter(router);

        TaskEntity task = createTask();
        AccountEntity localAccount = createAccount("remotecli3", "LOCAL_AGY");
        when(accountRepository.findById(localAccount.getId())).thenReturn(Optional.of(localAccount));
        when(accountRepository.findAll()).thenReturn(List.of(localAccount));
        when(taskRepository.findById(task.getId())).thenReturn(Optional.of(task));

        JulesDispatchResult dispatchResult = dispatchService.dispatch(task, localAccount.getId(), "IMPLEMENTER");

        assertNotNull(dispatchResult);
        assertTrue(dispatchResult.dispatched());
        assertEquals(1, sessionStore.size(), "HYBRID failover must reuse the exact single canonical session");
        assertFalse(observedStatuses.contains("superseded"), "HYBRID failover must not create superseded ghosts");
        JulesSessionEntity stored = sessionStore.values().iterator().next();
        assertNotNull(stored);
        assertEquals("pr_opened", stored.getStatus());
        assertEquals("LOCAL_AGY", stored.getWorkerEngine());
        assertTrue(stored.getExternalSessionId().startsWith("local-agy-"));
        assertEquals("https://github.com/owner/repo/pull/103", stored.getPrUrl());
        verify(sessionRepository).claimPrOpenedWorkflow(eq(stored.getId()), any(Instant.class), any(Instant.class));
        assertFalse(dispatchService.isSovereignSessionActive(stored));
    }

    @Test
    @DisplayName("RejectedExecutionException on submit fails preSaved, releases claim, and clears active tracking sets")
    void rejectedExecutionOnSubmitFailsPreSavedReleasesClaimAndCleansActiveSets() {
        when(settingsService.effectiveValue("worker_engine_mode")).thenReturn("LOCAL_AGY");

        WorkerExecutionRouter router = new WorkerExecutionRouter(
                mock(DeepSeekWorktreeExecutionEngine.class),
                mock(JulesExecutionEngine.class),
                mock(LocalAgyWorktreeExecutionEngine.class),
                settingsService,
                accountRepository,
                sessionRepository);
        dispatchService.setWorkerExecutionRouter(router);

        ExecutorService rejectingExecutor = mock(ExecutorService.class);
        when(rejectingExecutor.submit(any(Runnable.class)))
                .thenThrow(new RejectedExecutionException("executor saturated"));
        dispatchService.setSovereignWorkerExecutor(rejectingExecutor);

        TaskEntity task = createTask();
        AccountEntity localAccount = createAccount("remotecli3", "LOCAL_AGY");
        when(accountRepository.findById(localAccount.getId())).thenReturn(Optional.of(localAccount));

        JulesDispatchResult dispatchResult = dispatchService.dispatch(task, localAccount.getId(), "IMPLEMENTER");

        assertNotNull(dispatchResult);
        assertEquals(1, sessionStore.size());
        JulesSessionEntity result = sessionStore.values().iterator().next();
        assertEquals("failed", result.getStatus());
        assertNotNull(result.getClosedAt());
        assertNotNull(result.getClosureReason());
        assertTrue(result.getClosureReason().contains("executor saturated"));
        verify(claimService).releaseClaimToQueue(eq(task.getId()), contains("executor saturated"));
        assertFalse(dispatchService.isSovereignSessionActive(result),
                "activeSovereignSessionIds and activeSovereignTaskIds must be cleared on submit rejection");
    }

    @Test
    @DisplayName("Mismatched asyncResult sessionId never writes superseded status to canonical preSaved session")
    void mismatchedAsyncSessionIdNeverWritesSupersededStatus() {
        when(settingsService.effectiveValue("worker_engine_mode")).thenReturn("LOCAL_AGY");
        LocalAgyWorktreeExecutionEngine mockLocalAgyEngine = mock(LocalAgyWorktreeExecutionEngine.class);
        UUID foreignSessionId = UUID.randomUUID();
        when(mockLocalAgyEngine.dispatch(any(), any(), any(), any())).thenReturn(
                com.eneik.production.services.worker.WorkerDispatchResult.failed(
                        foreignSessionId, "engine error", com.eneik.production.services.worker.WorkerEngineType.LOCAL_AGY));
        WorkerExecutionRouter router = new WorkerExecutionRouter(
                mock(DeepSeekWorktreeExecutionEngine.class),
                mock(JulesExecutionEngine.class),
                mockLocalAgyEngine,
                settingsService,
                accountRepository,
                sessionRepository);
        dispatchService.setWorkerExecutionRouter(router);

        TaskEntity task = createTask();
        AccountEntity localAccount = createAccount("remotecli3", "LOCAL_AGY");
        when(accountRepository.findById(localAccount.getId())).thenReturn(Optional.of(localAccount));
        when(taskRepository.findById(task.getId())).thenReturn(Optional.of(task));

        JulesDispatchResult dispatchResult = dispatchService.dispatch(task, localAccount.getId(), "IMPLEMENTER");

        assertNotNull(dispatchResult);
        assertEquals(1, sessionStore.size());
        assertFalse(observedStatuses.contains("superseded"),
                "Legacy superseded status must never be written even on mismatched sessionId");
        JulesSessionEntity canonical = sessionStore.values().iterator().next();
        assertEquals("failed", canonical.getStatus());
        verify(claimService).releaseClaimToQueue(eq(task.getId()), eq("engine error"));
        assertFalse(dispatchService.isSovereignSessionActive(canonical));
    }

    private TaskEntity createTask() {
        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setName("test-product");
        project.setRepositoryName("owner/repo");

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Unified Session Lifecycle Task");
        task.setTargetContext(TargetContext.PRODUCT_CODEBASE);
        task.setFileScope("[\"src/main/java/App.java\"]");
        task.setProject(project);
        return task;
    }

    private AccountEntity createAccount(String name, String provider) {
        AccountEntity account = new AccountEntity();
        account.setId(UUID.randomUUID());
        account.setName(name);
        account.setProvider(provider);
        account.setStatus(AccountStatus.idle);
        account.setEnabled(true);
        return account;
    }

    private static final class DirectExecutorService extends AbstractExecutorService {
        private volatile boolean shutdown;

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }
}
