package com.eneik.production.services;

import com.eneik.production.kaizen.model.KaizenPolicyAdjustmentEntity;
import com.eneik.production.kaizen.model.KaizenProposal;
import com.eneik.production.kaizen.model.KaizenProposalEntity;
import com.eneik.production.kaizen.repository.KaizenPolicyAdjustmentRepository;
import com.eneik.production.kaizen.repository.KaizenProposalRepository;
import com.eneik.production.kaizen.service.DefectJournalService;
import com.eneik.production.kaizen.service.KaizenService;
import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.*;
import com.eneik.production.services.audit.SixSigmaAuditService;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.jules.JulesDispatchService;
import com.eneik.production.services.settings.SystemSettingsService;
import com.eneik.production.services.worker.agy.LocalAgyCliClient;
import com.eneik.production.services.worker.agy.LocalAgyWorktreeExecutionEngine;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.deepseek.ScopeStatus;
import com.eneik.production.services.worker.verification.LocalVerificationRunner;
import com.eneik.production.services.worker.verification.VerificationResult;
import com.eneik.production.services.worker.worktree.FileScopeEnforcer;
import com.eneik.production.services.worker.worktree.GitWorktreeExecutionManager;
import com.eneik.production.toc.service.TocSentinelService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Pass 5.1 Falsification Test Suite (Popper D008):
 * Verifies every defect uncovered by the Carbon (High) architectural audit is closed.
 */
class Pass51FixesFalsificationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("Pass 5.1 Defect #2: ProjectFlowService removes unconditional MEASUREMENT FLOOR (GQM)")
    void defect2_unconditionalMeasurementFloorRemoved() throws Exception {
        Path source = Path.of("src/main/java/com/eneik/production/services/ProjectFlowService.java");
        String content = Files.readString(source);
        assertFalse(content.contains("MEASUREMENT FLOOR (unconditional"),
                "Unconditional GQM MEASUREMENT FLOOR must not be injected into every product brief");
        assertTrue(content.contains("MEASUREMENT SCOPE (strictly brief-driven)"),
                "Brief-driven measurement scope instruction must be present");
    }

    @Test
    @DisplayName("Pass 5.1 Defect #3: Blind Judge REFUTED closes PR, retries attempt #2 in-place, then escalates to blocked_escalation")
    void defect3_blindJudgeRefutedClosesPrRetriesThenEscalates() {
        PrReviewRepository prReviewRepository = mock(PrReviewRepository.class);
        JulesSessionRepository julesSessionRepository = mock(JulesSessionRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        GitHubPullRequestService gitHubPrService = mock(GitHubPullRequestService.class);
        ClaimService claimService = mock(ClaimService.class);

        AutoMergeService autoMergeService = new AutoMergeService(
                prReviewRepository, julesSessionRepository, taskRepository, settingsService, objectMapper,
                null, null, null, null, null, null, gitHubPrService, null, null, null, null, null, null,
                claimService, null, null, null, null, null, null
        );
        AtomicInteger escalationsSent = new AtomicInteger(0);
        autoMergeService.setBlindJudgeEscalationNotifier((proj, t, attempts, reason) -> escalationsSent.incrementAndGet());

        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setName("cal-pass51");

        RoleEntity role = new RoleEntity();
        role.setTag("BARCAN-TAG-02");

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setProject(project);
        task.setRole(role);
        task.setTitle("Implement /health endpoint");
        task.setDescription("Build FastAPI health endpoint");
        task.initializeStatus(TaskStatus.review);

        JulesSessionEntity session1 = new JulesSessionEntity();
        session1.setId(UUID.randomUUID());
        session1.setTaskId(task.getId());
        session1.setStatus("pr_opened");

        PrReviewEntity review1 = new PrReviewEntity();
        review1.setId(UUID.randomUUID());
        review1.setJulesSessionId(session1.getId());
        review1.setPrUrl("https://github.com/eneikdru/cal-pass51/pull/10");
        review1.setDiffSummary(PrReviewEntity.APPROVAL_TOKEN);

        GitHubPullRequestService.GitHubPullRequest ghPr1 = new GitHubPullRequestService.GitHubPullRequest(
                review1.getPrUrl(), 10, "PR 10", "worker/t1", "bot", false, "main", false, Instant.now()
        );

        // Attempt #1 REFUTED -> close PR, re-queue same task for attempt #2 with feedback
        autoMergeService.handleBlindJudgeRefutation(review1, session1, task, ghPr1, "Added unrequested GQM module");

        assertEquals("judge_refuted", review1.getCiStatus());
        assertFalse(review1.isApproved());
        assertTrue(review1.isRejected());
        assertEquals("closed_no_code", session1.getStatus());
        assertEquals(TaskStatus.queued, task.getStatus());
        assertEquals(2, LocalAgyCliClient.resolveTaskAttempt(task));
        assertTrue(task.getDescription().contains("Added unrequested GQM module"));
        assertEquals(0, escalationsSent.get());
        verify(gitHubPrService).closeSinglePullRequest(eq(project), eq(ghPr1), contains("REFUTED"));
        verify(claimService).releaseOpenClaimOnly(task.getId());

        // Attempt #2 REFUTED -> close PR, transition to TaskStatus.blocked + blocked_escalation + notify Ops
        PrReviewEntity review2 = new PrReviewEntity();
        review2.setId(UUID.randomUUID());
        review2.setJulesSessionId(session1.getId());
        review2.setPrUrl("https://github.com/eneikdru/cal-pass51/pull/11");
        review2.setDiffSummary(PrReviewEntity.APPROVAL_TOKEN);

        GitHubPullRequestService.GitHubPullRequest ghPr2 = new GitHubPullRequestService.GitHubPullRequest(
                review2.getPrUrl(), 11, "PR 11", "worker/t2", "bot", false, "main", false, Instant.now()
        );

        autoMergeService.handleBlindJudgeRefutation(review2, session1, task, ghPr2, "Still missing /health route");

        assertEquals(TaskStatus.blocked, task.getStatus());
        assertEquals("blocked_escalation", task.getPayload().path("escalation_state").asText());
        assertEquals(1, escalationsSent.get());
        verify(gitHubPrService).closeSinglePullRequest(eq(project), eq(ghPr2), contains("Still missing /health route"));
    }

    @Test
    @DisplayName("Pass 5.1 Defect #4: pauseProject preserves queued tasks without marking them failed or triggering SPC_LINE_STOP")
    void defect4_pauseProjectDoesNotFailQueuedTasks() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        JulesSessionRepository julesSessionRepository = mock(JulesSessionRepository.class);
        JulesDispatchService julesDispatchService = mock(JulesDispatchService.class);
        ClaimService claimService = mock(ClaimService.class);
        GitHubPullRequestService gitHubPrService = mock(GitHubPullRequestService.class);

        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setName("pause-safe");
        project.setStatus(ProjectStatus.active);

        TaskEntity queuedTask = new TaskEntity();
        queuedTask.setId(UUID.randomUUID());
        queuedTask.setProject(project);
        queuedTask.initializeStatus(TaskStatus.queued);

        TaskEntity runningTask = new TaskEntity();
        runningTask.setId(UUID.randomUUID());
        runningTask.setProject(project);
        runningTask.initializeStatus(TaskStatus.in_progress);

        JulesSessionEntity activeSession = new JulesSessionEntity();
        activeSession.setId(UUID.randomUUID());
        activeSession.setTaskId(runningTask.getId());
        activeSession.setExternalSessionId("local-agy-123");
        activeSession.setStatus("running");

        when(projectRepository.findById(project.getId())).thenReturn(Optional.of(project));
        when(projectRepository.save(any(ProjectEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(queuedTask, runningTask));
        when(julesSessionRepository.findByTaskId(queuedTask.getId())).thenReturn(List.of());
        when(julesSessionRepository.findByTaskId(runningTask.getId())).thenReturn(List.of(activeSession));

        AccountRepository accountRepository = mock(AccountRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        when(accountRepository.findByEnabledTrueAndProjectIsNullAndGithubUsernameIsNotNullOrderByNameAsc()).thenReturn(List.of());
        when(accountRepository.findByProjectIdOrderByNameAsc(any())).thenReturn(List.of());

        ProjectFlowService flowService = new ProjectFlowService(
                projectRepository, wishlistRepository, accountRepository, taskRepository, null, null,
                claimService, julesDispatchService, null, null, null, null, null,
                null, null, null, julesSessionRepository, null, null, objectMapper,
                "eneikdru", null, null, null, null, gitHubPrService, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null
        );

        flowService.pauseProject(project.getId());

        assertEquals(ProjectStatus.frozen, project.getStatus());
        assertEquals(TaskStatus.queued, queuedTask.getStatus(), "Untouched queued task must remain queued on pause");
        verify(claimService, never()).closeTaskAsFailed(any(), any());
        verify(claimService).releaseOpenClaimOnly(queuedTask.getId());
        verify(julesDispatchService).cancelSession(activeSession.getId(), "Project paused by operator", false);
    }

    @Test
    @DisplayName("Pass 5.1 Defect #5: LocalAgyWorktreeExecutionEngine writes bridge tokens to JulesSessionEntity and PhysicalKpis measures them")
    void defect5_localAgyTokensRecordedAndMeasuredInPhysicalKpis(@TempDir Path tempDir) throws Exception {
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
        project.setId(UUID.randomUUID());
        project.setName("tok-proj");

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setProject(project);
        task.setTitle("Create app.py");
        task.setFileScope("[\"app/main.py\"]");
        task.initializeStatus(TaskStatus.done);

        AccountEntity account = new AccountEntity();
        account.setName("remotecli3");

        JulesSessionEntity[] savedSessionHolder = new JulesSessionEntity[1];
        when(sessionRepository.save(any(JulesSessionEntity.class))).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            savedSessionHolder[0] = s;
            return s;
        });
        when(worktreeManager.resolveBaseRepository(any())).thenReturn(tempDir);
        when(worktreeManager.createWorktree(any(), any(), any())).thenReturn(tempDir);
        when(worktreeManager.listRepositoryFiles(any())).thenReturn(List.of("README.md"));
        when(fileScopeEnforcer.parseDeclaredScope(any())).thenReturn(List.of("app/main.py"));
        when(worktreeManager.readScopedFiles(any(), any())).thenReturn("");
        when(verificationRunner.runVerification(any(), any())).thenReturn(VerificationResult.success(2, "2 passed"));
        when(githubPrService.createPullRequest(any(), any(), any(), any(), any())).thenReturn(Optional.of(
                new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/tok-proj/pull/1", 1, "PR", "worker/x", "bot", false, "main", false, Instant.now()
                )
        ));

        DeepSeekResponse agyResp = new DeepSeekResponse(
                "Created app", "Matches brief", ScopeStatus.SUFFICIENT, List.of(), List.of(),
                8000, 21000, 4400, "Gemini 4 Neon (Medium)", "{}"
        );
        when(agyClient.generateSolution(any(), any(), any(), any())).thenReturn(agyResp);

        engine.dispatch(task, account, "NORMAL");

        JulesSessionEntity recorded = savedSessionHolder[0];
        assertNotNull(recorded);
        assertEquals(21000, recorded.getPromptTokens());
        assertEquals(4400, recorded.getCompletionTokens());
        assertEquals(8000, recorded.getCachedTokens());
        assertEquals(25400L, account.getTokensUsedToday());

        PrReviewEntity mergedReview = new PrReviewEntity();
        mergedReview.setJulesSessionId(recorded.getId());
        mergedReview.setMerged(true);

        SixSigmaAuditService.PhysicalKpis kpis = SixSigmaAuditService.computePhysicalKpisFromData(
                project.getId(), List.of(task), List.of(recorded), List.of(mergedReview), 0L);
        assertTrue(kpis.tokensMeasured(), "tokensMeasured must be true once LOCAL_AGY records tokens");
        assertEquals(25400L, kpis.totalBillableTokens());
        assertEquals(25400.0, kpis.tokensPerMergedTask());
    }

    @Test
    @DisplayName("Pass 5.1 Minor: KaizenService DEFECT_ELIMINATION DO step is idempotent when rule already hardened")
    void minor_kaizenDefectEliminationDoIsIdempotent() {
        TocSentinelService tocSentinel = mock(TocSentinelService.class);
        SixSigmaAuditService sixSigmaAuditService = mock(SixSigmaAuditService.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        DefectJournalService defectJournalService = mock(DefectJournalService.class);
        KaizenProposalRepository proposalRepo = mock(KaizenProposalRepository.class);
        KaizenPolicyAdjustmentRepository policyRepo = mock(KaizenPolicyAdjustmentRepository.class);

        UUID projectId = UUID.randomUUID();
        KaizenPolicyAdjustmentEntity existing = new KaizenPolicyAdjustmentEntity();
        existing.setAppliedValue("STRICT_BLOCK_AND_POPPER_REQUIRED");
        existing.setStatus(KaizenPolicyAdjustmentEntity.STATUS_ACTIVE);

        when(policyRepo.findFirstByProjectIdAndRuleKeyAndStatusInOrderByAppliedAtDesc(
                eq(projectId), eq("gate.strict_enforcement.delivery"), anyList()))
                .thenReturn(Optional.of(existing));

        KaizenProposalEntity storedProposal = new KaizenProposalEntity();
        storedProposal.setId("kp-idemp-1");
        storedProposal.setTitle("Harden delivery gate");
        storedProposal.setCategory(KaizenProposal.KaizenCategory.DEFECT_ELIMINATION.name());
        storedProposal.setTargetComponent("delivery");
        storedProposal.setActionDescription("Harden gate");
        storedProposal.setExpectedGainPercent(15.0);
        storedProposal.setProjectId(projectId);
        storedProposal.setProjectName("cal-pass51");
        storedProposal.setStatus(KaizenProposal.ProposalStatus.PROPOSED.name());

        when(proposalRepo.findById("kp-idemp-1")).thenReturn(Optional.of(storedProposal));

        KaizenService kaizenService = new KaizenService(
                tocSentinel, sixSigmaAuditService, taskRepository, defectJournalService,
                null, proposalRepo, null, null, null
        );
        kaizenService.setPolicyAdjustmentRepository(policyRepo);

        boolean applied = kaizenService.applyMicroStep("kp-idemp-1");
        assertFalse(applied, "Already-hardened STRICT_BLOCK_AND_POPPER_REQUIRED rule must not re-apply onto itself");
        verify(policyRepo, never()).save(any());
        verify(defectJournalService, never()).recordDefect(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }
}
