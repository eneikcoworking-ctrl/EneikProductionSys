package com.eneik.production.services;

import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.PrReviewEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.ProjectStatus;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.repositories.EvidenceNodeRepository;
import com.eneik.production.repositories.FeatureThreadRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.OperationalRealityFindingRepository;
import com.eneik.production.repositories.PrReviewRepository;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.repositories.TaskConflictRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.repositories.WishlistRepository;
import com.eneik.production.services.advice.RoleAdviceLoopService;
import com.eneik.production.services.dashboard.ProjectOperationalContextService;
import com.eneik.production.services.github.GitHubApiBudgetService;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.jules.JulesDispatchService;
import com.eneik.production.services.monitor.SystemProgressTracker;
import com.eneik.production.services.operational.OperationalAction;
import com.eneik.production.services.operational.OperationalPolicyService;
import com.eneik.production.services.settings.SystemSettingsService;
import com.eneik.production.services.video.VideoAssetService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Popperian Falsification Test Harness for AutoMergeService (Stage 4).
 *
 * <p>Philosopher Anchors:
 * 1. DZHOZEF_RAZ_01_PROHIBITION_AS_CODE [D006, Raz]:
 *    Deontic exclusionary reasons implemented as code: auto-merge requires authorization
 *    from OperationalPolicyService (MERGE_PR). When prohibited, execution terminates immediately,
 *    marks review as "policy_denied", and persists to repository with zero external merge calls.
 *    Crucially, "policy_denied" remains a poll candidate (isReviewPollCandidate = true) so that
 *    once the external blocker clears, merge recovers automatically without operator intervention.
 *
 * 2. LUDVIG_VITGENSHTEYN_01_ANTI_MIRROR_TELEMETRY [D013, Wittgenstein]:
 *    Anti-mirror telemetry: physical state of the world (GitHub telemetry) takes precedence over
 *    local internal beliefs. When GitHub PR is closed and unmerged, local state is marked
 *    "closed_unmerged" (terminal, isReviewPollCandidate = false), permanently halting futile retry loops.
 *    When GitHub PR is already merged externally, idempotent reconciliation records it as merged
 *    without issuing duplicate PUT /merge calls (which GitHub rejects with 405).
 *
 * 3. ELVIN_GOLDMAN_01_RELIABILITY_CHAIN [D010, Goldman]:
 *    Reliable causal lineage for reviews:
 *    Synthesis of Laws 11 and 13: ¬attributable(x) ⟹ x stays in decision set ∧ spend(x) = 0 ∧ x named unattributable once.
 *    belongsToActiveProject returns false when a review cannot be mapped to any known active project,
 *    withholding GitHub API budget (spend = 0) while preserving the review in the decision set
 *    without destructive truncation. When attributable to an active project, operations are permitted.
 */
class AutoMergeServiceFalsificationTest {

    private PrReviewRepository prReviews;
    private JulesSessionRepository julesSessions;
    private TaskRepository tasks;
    private SystemSettingsService settings;
    private GitHubPullRequestService gitHub;
    private ProjectRepository projects;
    private OperationalPolicyService operationalPolicyService;
    private SystemProgressTracker progressTracker;

    private AutoMergeService service;

    @BeforeEach
    void setUp() {
        prReviews = mock(PrReviewRepository.class);
        julesSessions = mock(JulesSessionRepository.class);
        tasks = mock(TaskRepository.class);
        settings = mock(SystemSettingsService.class);
        gitHub = mock(GitHubPullRequestService.class);
        projects = mock(ProjectRepository.class);
        operationalPolicyService = mock(OperationalPolicyService.class);
        progressTracker = mock(SystemProgressTracker.class);

        service = new AutoMergeService(
                prReviews,
                julesSessions,
                tasks,
                settings,
                new ObjectMapper(),
                mock(RoleAdviceLoopService.class),
                mock(TaskConflictRepository.class),
                mock(JulesDispatchService.class),
                mock(RoleCapabilityLoader.class),
                mock(WishlistRepository.class),
                mock(MLPredictionServiceClient.class),
                gitHub,
                new GitHubApiBudgetService(),
                mock(VideoAssetService.class),
                mock(ProjectOperationalContextService.class),
                progressTracker,
                mock(CodeChangeClassifier.class),
                mock(FeatureThreadRepository.class),
                mock(ClaimService.class),
                projects,
                mock(ClientDeliverableReadinessService.class),
                mock(GeminiContextService.class),
                mock(ProjectFlowService.class),
                mock(EvidenceNodeRepository.class),
                mock(OperationalRealityFindingRepository.class)
        );

        ReflectionTestUtils.setField(service, "operationalPolicyService", operationalPolicyService);
    }

    private PrReviewEntity reviewWithStatus(String status) {
        PrReviewEntity review = new PrReviewEntity();
        review.setId(UUID.randomUUID());
        review.setCiStatus(status);
        review.setMerged(false);
        return review;
    }

    // =========================================================================
    // 1. DZHOZEF_RAZ_01_PROHIBITION_AS_CODE [D006, Raz]
    // =========================================================================

    @Test
    @DisplayName("Raz D006: Operational policy denial halts merge immediately and sets review to policy_denied")
    void falsifyRazProhibition_policyDeniedProhibitsMergeAndMarksReviewPolicyDenied() {
        UUID projectId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setStatus(ProjectStatus.active);
        project.setRepositoryName("repo");

        TaskEntity task = new TaskEntity();
        task.setId(taskId);
        task.setProject(project);
        task.setStatus(TaskStatus.review);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setId(sessionId);
        session.setTaskId(taskId);
        session.setExternalSessionId("sessions/policy-check");

        PrReviewEntity review = reviewWithStatus("success");
        review.setJulesSessionId(sessionId);
        review.setPrUrl("https://github.com/org/repo/pull/101");

        when(julesSessions.findById(sessionId)).thenReturn(Optional.of(session));
        when(tasks.findById(taskId)).thenReturn(Optional.of(task));

        // Policy denies MERGE_PR
        var deniedDecision = new OperationalPolicyService.OperationalDecision(
                projectId,
                OperationalAction.MERGE_PR,
                false,
                "BLOCKED_BY_MAIN_CI",
                "DENIED",
                "Main branch CI is failing",
                List.of("ci_failure"),
                null
        );
        when(operationalPolicyService.authorize(eq(projectId), eq(OperationalAction.MERGE_PR)))
                .thenReturn(deniedDecision);

        service.executeMerge(review);

        assertEquals("policy_denied", review.getCiStatus(),
                "Falsification: policy denial must set ciStatus to policy_denied");
        assertFalse(review.getMerged(),
                "Falsification: prohibited PR must not be marked merged");
        verify(prReviews).save(review);
        verifyNoInteractions(gitHub);
    }

    @Test
    @DisplayName("Raz D006: policy_denied review remains a poll candidate so it can recover when blocker clears")
    void falsifyRazProhibition_policyDeniedRemainsPollCandidateSoItCanRecover() {
        PrReviewEntity policyDeniedReview = reviewWithStatus("policy_denied");
        assertTrue(AutoMergeService.isReviewPollCandidate(policyDeniedReview),
                "Falsification: policy_denied must remain poll candidate to allow recovery");

        // Contrast with genuinely terminal statuses
        assertFalse(AutoMergeService.isReviewPollCandidate(reviewWithStatus("closed_unmerged")),
                "Falsification: closed_unmerged must be terminal");
        assertFalse(AutoMergeService.isReviewPollCandidate(reviewWithStatus("escalated")),
                "Falsification: escalated must be terminal");
        assertFalse(AutoMergeService.isReviewPollCandidate(reviewWithStatus("invalid_pr")),
                "Falsification: invalid_pr must be terminal");
    }

    // =========================================================================
    // 2. LUDVIG_VITGENSHTEYN_01_ANTI_MIRROR_TELEMETRY [D013, Wittgenstein]
    // =========================================================================

    @Test
    @DisplayName("Wittgenstein D013: Real closed_unmerged state on GitHub marks review terminal and stops retry loop")
    void falsifyWittgensteinAntiMirror_closedUnmergedGitHubPrStopsRetryForever() {
        UUID projectId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setStatus(ProjectStatus.active);
        project.setRepositoryName("repo");

        TaskEntity task = new TaskEntity();
        task.setId(taskId);
        task.setProject(project);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setId(sessionId);
        session.setTaskId(taskId);
        session.setExternalSessionId("sessions/closed-pr");

        PrReviewEntity review = reviewWithStatus("success");
        review.setJulesSessionId(sessionId);
        review.setPrUrl("https://github.com/org/repo/pull/102");

        when(julesSessions.findById(sessionId)).thenReturn(Optional.of(session));
        when(tasks.findById(taskId)).thenReturn(Optional.of(task));
        when(settings.effectiveBoolean("github_enabled")).thenReturn(true);

        // Policy allows merge
        var allowedDecision = new OperationalPolicyService.OperationalDecision(
                projectId, OperationalAction.MERGE_PR, true, "OK", "ALLOWED", "Ready", List.of(), null);
        when(operationalPolicyService.authorize(eq(projectId), eq(OperationalAction.MERGE_PR)))
                .thenReturn(allowedDecision);

        // Physical telemetry: GitHub reports PR is closed and NOT merged
        var closedPr = new GitHubPullRequestService.GitHubPullRequest(
                "https://github.com/org/repo/pull/102",
                102,
                "Operator closed stale duplicate PR",
                "feature/102",
                "jules",
                false,
                "main",
                true,
                Instant.now()
        );
        when(gitHub.fetchPullRequestByNumber("org", "repo", 102)).thenReturn(Optional.of(closedPr));

        service.executeMerge(review);

        assertEquals("closed_unmerged", review.getCiStatus(),
                "Falsification: closed unmerged PR must be marked closed_unmerged");
        assertFalse(review.getMerged());
        assertFalse(AutoMergeService.isReviewPollCandidate(review),
                "Falsification: closed_unmerged review must not be polled again");
        verify(prReviews).save(review);
    }

    @Test
    @DisplayName("Wittgenstein D013: Externally merged PR reconciles idempotently without duplicate PUT merge call")
    void falsifyWittgensteinAntiMirror_alreadyMergedExternalPrReconcilesIdempotently() {
        UUID projectId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setStatus(ProjectStatus.active);
        project.setRepositoryName("repo");

        TaskEntity task = new TaskEntity();
        task.setId(taskId);
        task.setProject(project);
        task.setStatus(TaskStatus.review);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setId(sessionId);
        session.setTaskId(taskId);
        session.setExternalSessionId("sessions/already-merged");

        PrReviewEntity review = reviewWithStatus("success");
        review.setJulesSessionId(sessionId);
        review.setPrUrl("https://github.com/org/repo/pull/103");

        when(julesSessions.findById(sessionId)).thenReturn(Optional.of(session));
        when(tasks.findById(taskId)).thenReturn(Optional.of(task));
        when(settings.effectiveBoolean("github_enabled")).thenReturn(true);

        var allowedDecision = new OperationalPolicyService.OperationalDecision(
                projectId, OperationalAction.MERGE_PR, true, "OK", "ALLOWED", "Ready", List.of(), null);
        when(operationalPolicyService.authorize(eq(projectId), eq(OperationalAction.MERGE_PR)))
                .thenReturn(allowedDecision);

        // Physical telemetry: GitHub reports PR was already merged externally
        var alreadyMergedPr = new GitHubPullRequestService.GitHubPullRequest(
                "https://github.com/org/repo/pull/103",
                103,
                "Live Chat CRM feature",
                "feature/103",
                "jules",
                true,
                "main",
                true,
                Instant.now()
        );
        when(gitHub.fetchPullRequestByNumber("org", "repo", 103)).thenReturn(Optional.of(alreadyMergedPr));

        service.executeMerge(review);

        assertTrue(review.getMerged(),
                "Falsification: already merged PR must be recorded as merged");
        verify(prReviews).save(review);
        verify(progressTracker).recordProgress();
    }

    // =========================================================================
    // 3. ELVIN_GOLDMAN_01_RELIABILITY_CHAIN [D010, Goldman]
    // =========================================================================

    @Test
    @DisplayName("Goldman D010: Unattributable review withholds GitHub spend (spend=0) while preserving in decision set")
    void falsifyGoldmanReliabilityChain_unattributableReviewWithholdsSpendWhilePreservingInDecisionSet() {
        PrReviewEntity orphanReview = reviewWithStatus("pending");
        orphanReview.setJulesSessionId(null);
        orphanReview.setPrUrl("https://github.com/unknown-org/orphan-repo/pull/999");

        when(projects.findFirstByRepositoryNameIgnoreCase("orphan-repo")).thenReturn(Optional.empty());
        when(projects.findByStatusOrderByCreatedAtDesc(ProjectStatus.active)).thenReturn(List.of());
        when(projects.findAllByOrderByCreatedAtDesc()).thenReturn(List.of());

        boolean belongs = service.belongsToActiveProject(orphanReview);

        assertFalse(belongs,
                "Falsification: unattributable review must not be declared belonging to active project");
        // Synthesis of Laws 11 and 13: spend(x) = 0, stays in decision set
        verifyNoInteractions(gitHub);
        assertEquals("pending", orphanReview.getCiStatus(),
                "Falsification: unattributable review must not be falsely terminated or mutated");
        assertFalse(orphanReview.getMerged());
    }

    @Test
    @DisplayName("Goldman D010: Attributable review belonging to active project permits operation, inactive is blocked")
    void falsifyGoldmanReliabilityChain_attributableReviewToActiveProjectPermitsSpend() {
        UUID projectId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        ProjectEntity activeProject = new ProjectEntity();
        activeProject.setId(projectId);
        activeProject.setStatus(ProjectStatus.active);
        activeProject.setRepositoryName("active-repo");

        TaskEntity task = new TaskEntity();
        task.setId(taskId);
        task.setProject(activeProject);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setId(sessionId);
        session.setTaskId(taskId);

        PrReviewEntity activeReview = reviewWithStatus("success");
        activeReview.setJulesSessionId(sessionId);
        activeReview.setPrUrl("https://github.com/org/active-repo/pull/50");

        when(julesSessions.findById(sessionId)).thenReturn(Optional.of(session));
        when(tasks.findById(taskId)).thenReturn(Optional.of(task));

        // Case A: Project is active -> belongsToActiveProject is true
        assertTrue(service.belongsToActiveProject(activeReview),
                "Falsification: review mapped to active project must return true");

        // Case B: Project is completed/accepted -> belongsToActiveProject is false (protects GitHub budget)
        activeProject.setStatus(ProjectStatus.accepted);
        assertFalse(service.belongsToActiveProject(activeReview),
                "Falsification: review mapped to non-active project must return false to protect API budget");
    }

    // =========================================================================
    // 4. WO #25 (Mechanism #27, D003/D013/D008): SOVEREIGN OWNERSHIP GATE
    // =========================================================================

    @SuppressWarnings("rawtypes")
    private java.net.http.HttpResponse mockHttpResponse(int statusCode, String body) {
        java.net.http.HttpResponse response = mock(java.net.http.HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.body()).thenReturn(body != null ? body : "");
        when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(java.util.Map.of(), (a, b) -> true));
        return response;
    }

    @Test
    @DisplayName("Gate 25-1 (D003/D013): Sovereign worker/<taskId> PRs (deepseek & local-agy) pass ownership gate and merge")
    void falsifyGate25_1_sovereignWorkerPrsPassOwnershipGateAndExecuteMerge() throws Exception {
        for (String prefix : List.of("deepseek-", "local-agy-")) {
            UUID projectId = UUID.randomUUID();
            UUID taskId = UUID.randomUUID();
            UUID sessionId = UUID.randomUUID();
            int prNumber = prefix.startsWith("deepseek") ? 19 : 20;
            String prUrl = "https://github.com/eneikdru/eneik-factory-v2/pull/" + prNumber;

            ProjectEntity project = new ProjectEntity();
            project.setId(projectId);
            project.setStatus(ProjectStatus.active);
            project.setRepositoryName("eneik-factory-v2");

            TaskEntity task = new TaskEntity();
            task.setId(taskId);
            task.setProject(project);
            task.setStatus(TaskStatus.review);

            JulesSessionEntity session = new JulesSessionEntity();
            session.setId(sessionId);
            session.setTaskId(taskId);
            session.setExternalSessionId(prefix + UUID.randomUUID());
            session.setStatus("pr_opened");
            session.setPrUrl(prUrl);

            PrReviewEntity review = reviewWithStatus("success");
            review.setJulesSessionId(sessionId);
            review.setPrUrl(prUrl);

            when(julesSessions.findById(sessionId)).thenReturn(Optional.of(session));
            when(tasks.findById(taskId)).thenReturn(Optional.of(task));
            when(settings.effectiveBoolean("github_enabled")).thenReturn(true);
            when(settings.effectiveValue("github_token")).thenReturn("ghp_sovereign_token");

            var allowedDecision = new OperationalPolicyService.OperationalDecision(
                    projectId, OperationalAction.MERGE_PR, true, "OK", "ALLOWED", "Ready", List.of(), null);
            when(operationalPolicyService.authorize(eq(projectId), eq(OperationalAction.MERGE_PR)))
                    .thenReturn(allowedDecision);

            var sovereignPr = new GitHubPullRequestService.GitHubPullRequest(
                    prUrl, prNumber, "Implement sovereign task", "worker/" + taskId,
                    "eneik-bot", false, "main", false, Instant.now());
            when(gitHub.fetchPullRequestByNumber("eneikdru", "eneik-factory-v2", prNumber))
                    .thenReturn(Optional.of(sovereignPr));
            when(gitHub.mergeableState(project, prNumber))
                    .thenReturn(Optional.of(new GitHubPullRequestService.MergeableState(true, "clean")));
            when(gitHub.pullRequestChecks(project, prNumber))
                    .thenReturn(new GitHubPullRequestService.PullRequestChecks(true, true, "success", "All green"));

            java.net.http.HttpClient mockHttpClient = mock(java.net.http.HttpClient.class);
            when(mockHttpClient.send(any(java.net.http.HttpRequest.class), any()))
                    .thenAnswer(inv -> {
                        java.net.http.HttpRequest req = inv.getArgument(0);
                        if ("PUT".equals(req.method()) && req.uri().toString().endsWith("/pulls/" + prNumber + "/merge")) {
                            return mockHttpResponse(200, "{\"merged\":true}");
                        }
                        return mockHttpResponse(200, "[{\"filename\":\"src/main/java/App.java\"}]");
                    });
            ReflectionTestUtils.setField(service, "sharedHttpClient", mockHttpClient);

            service.executeMerge(review);

            assertEquals("success", review.getCiStatus(),
                    "Falsification (" + prefix + "): sovereign worker/<taskId> PR must NOT get owner_mismatch");
            assertTrue(review.getMerged(),
                    "Falsification (" + prefix + "): sovereign worker/<taskId> PR must complete merge");
            verify(mockHttpClient).send(
                    org.mockito.ArgumentMatchers.argThat(req ->
                            "PUT".equals(req.method()) && req.uri().toString().endsWith("/pulls/" + prNumber + "/merge")),
                    any());
        }
    }

    @Test
    @DisplayName("Gate 25-2 (D006/D003): Cross-task spoof worker/<otherTaskId> is rejected with owner_mismatch and never merged")
    void falsifyGate25_2_crossTaskSpoofIsRejectedWithOwnerMismatchAndNeverMerged() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID otherTaskId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        String prUrl = "https://github.com/eneikdru/eneik-factory-v2/pull/25";

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setStatus(ProjectStatus.active);
        project.setRepositoryName("eneik-factory-v2");

        TaskEntity task = new TaskEntity();
        task.setId(taskId);
        task.setProject(project);
        task.setStatus(TaskStatus.review);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setId(sessionId);
        session.setTaskId(taskId);
        session.setExternalSessionId("deepseek-" + UUID.randomUUID());
        session.setStatus("pr_opened");
        // Even if session.prUrl was corrupted/spoofed to point to PR #25, branch worker/<otherTaskId> MUST fail closed!
        session.setPrUrl(prUrl);

        PrReviewEntity review = reviewWithStatus("success");
        review.setJulesSessionId(sessionId);
        review.setPrUrl(prUrl);

        when(julesSessions.findById(sessionId)).thenReturn(Optional.of(session));
        when(tasks.findById(taskId)).thenReturn(Optional.of(task));
        when(settings.effectiveBoolean("github_enabled")).thenReturn(true);
        when(settings.effectiveValue("github_token")).thenReturn("ghp_sovereign_token");

        var allowedDecision = new OperationalPolicyService.OperationalDecision(
                projectId, OperationalAction.MERGE_PR, true, "OK", "ALLOWED", "Ready", List.of(), null);
        when(operationalPolicyService.authorize(eq(projectId), eq(OperationalAction.MERGE_PR)))
                .thenReturn(allowedDecision);

        var spoofedPr = new GitHubPullRequestService.GitHubPullRequest(
                prUrl, 25, "Spoofed cross-task PR", "worker/" + otherTaskId,
                "eneik-bot", false, "main", false, Instant.now());
        when(gitHub.fetchPullRequestByNumber("eneikdru", "eneik-factory-v2", 25))
                .thenReturn(Optional.of(spoofedPr));

        java.net.http.HttpClient mockHttpClient = mock(java.net.http.HttpClient.class);
        var filesResponse = mockHttpResponse(200, "[{\"filename\":\"src/main/java/App.java\"}]");
        when(mockHttpClient.send(any(java.net.http.HttpRequest.class), any()))
                .thenReturn(filesResponse);
        ReflectionTestUtils.setField(service, "sharedHttpClient", mockHttpClient);

        service.executeMerge(review);

        assertEquals("owner_mismatch", review.getCiStatus(),
                "Falsification: cross-task worker/<otherTaskId> spoof must be marked owner_mismatch");
        assertFalse(review.getMerged(),
                "Falsification: cross-task spoof must never be merged");
        verify(gitHub, never()).pullRequestChecks(any(), eq(25));
        verify(mockHttpClient, never()).send(
                org.mockito.ArgumentMatchers.argThat(req -> "PUT".equals(req.method())),
                any());
    }

    @Test
    @DisplayName("Gate 25-3 (D003/D008): Legacy Jules token merge, sovereign findMatchingSession, and merged reconciliation with closeout exclusion")
    void falsifyGate25_3_legacyJulesCompatibilitySovereignMatchingAndReconcileCloseoutExclusion() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID otherTaskId = UUID.randomUUID();

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setStatus(ProjectStatus.active);
        project.setRepositoryName("eneik-factory-v2");

        // Part A: findMatchingSession selects active/latest sovereign session for worker/<taskId> and rejects spoof
        JulesSessionEntity failedOld = new JulesSessionEntity();
        failedOld.setId(UUID.randomUUID());
        failedOld.setTaskId(taskId);
        failedOld.setExternalSessionId("deepseek-" + UUID.randomUUID());
        failedOld.setStatus("failed");
        failedOld.setCreatedAt(Instant.parse("2026-11-30T01:00:00Z"));

        JulesSessionEntity activeNew = new JulesSessionEntity();
        activeNew.setId(UUID.randomUUID());
        activeNew.setTaskId(taskId);
        activeNew.setExternalSessionId("deepseek-" + UUID.randomUUID());
        activeNew.setStatus("pr_opened");
        activeNew.setPrUrl("https://github.com/eneikdru/eneik-factory-v2/pull/18");
        activeNew.setCreatedAt(Instant.parse("2026-11-30T02:00:00Z"));

        var sovereignOpenPr = new GitHubPullRequestService.GitHubPullRequest(
                "https://github.com/eneikdru/eneik-factory-v2/pull/18", 18,
                "Implement feature", "worker/" + taskId, "eneik-bot",
                false, "main", false, Instant.now());
        var matched = service.findMatchingSession(List.of(failedOld, activeNew), sovereignOpenPr);
        assertEquals(activeNew.getId(), matched.getId(),
                "findMatchingSession must pick active/latest sovereign session for worker/<taskId>");

        var crossTaskOpenPr = new GitHubPullRequestService.GitHubPullRequest(
                "https://github.com/eneikdru/eneik-factory-v2/pull/18", 18,
                "Spoof", "worker/" + otherTaskId, "eneik-bot",
                false, "main", false, Instant.now());
        assertThat(service.findMatchingSession(List.of(failedOld, activeNew), crossTaskOpenPr))
                .as("findMatchingSession must reject cross-task worker/<otherTaskId> even when prUrl collides")
                .isNull();

        // Part B: reconcileMergedGitHubPullRequests reconciles merged sovereign worker/<taskId> PR
        // and still strictly excludes Closeout PRs
        TaskEntity task = new TaskEntity();
        task.setId(taskId);
        task.setProject(project);
        task.setStatus(TaskStatus.pending_review);

        JulesSessionEntity unrecordedSovereign = new JulesSessionEntity();
        unrecordedSovereign.setId(UUID.randomUUID());
        unrecordedSovereign.setTaskId(taskId);
        unrecordedSovereign.setExternalSessionId("deepseek-" + UUID.randomUUID());
        unrecordedSovereign.setStatus("running");
        unrecordedSovereign.setPrUrl(null);
        unrecordedSovereign.setCreatedAt(Instant.parse("2026-11-30T02:10:00Z"));

        var mergedCloseoutPr = new GitHubPullRequestService.GitHubPullRequest(
                "https://github.com/eneikdru/eneik-factory-v2/pull/30", 30,
                "Closeout: integrate feature " + taskId + " into main", "worker/" + taskId, "eneik-bot",
                true, "main", true, Instant.now());
        var mergedSovereignPr = new GitHubPullRequestService.GitHubPullRequest(
                "https://github.com/eneikdru/eneik-factory-v2/pull/31", 31,
                "Sovereign implementation", "worker/" + taskId, "eneik-bot",
                true, "main", true, Instant.now());

        when(settings.effectiveBoolean("github_enabled")).thenReturn(true);
        when(projects.findByStatusOrderByCreatedAtDesc(ProjectStatus.active)).thenReturn(List.of(project));
        when(projects.findByStatusOrderByCreatedAtDesc(ProjectStatus.stalled)).thenReturn(List.of());
        when(gitHub.pullRequestSnapshot(project)).thenReturn(new GitHubPullRequestService.PullRequestSnapshot(
                true, "eneikdru", "eneik-factory-v2", List.of(), List.of(mergedCloseoutPr, mergedSovereignPr), ""));
        when(julesSessions.findByPrUrlIn(any())).thenReturn(List.of());
        when(tasks.findByProjectIdOrderByCreatedAtDesc(projectId)).thenReturn(List.of(task));
        when(julesSessions.findByTaskId(taskId)).thenReturn(List.of(failedOld, unrecordedSovereign));
        when(prReviews.findByJulesSessionIdIsNotNull()).thenReturn(List.of());

        service.reconcileMergedGitHubPullRequests();

        // Must attribute mergedSovereignPr (#31), NOT mergedCloseoutPr (#30), to unrecordedSovereign via PrReviewEntity
        var reviewCaptor = org.mockito.ArgumentCaptor.forClass(PrReviewEntity.class);
        verify(prReviews).save(reviewCaptor.capture());
        PrReviewEntity reconciledReview = reviewCaptor.getValue();
        assertEquals(unrecordedSovereign.getId(), reconciledReview.getJulesSessionId(),
                "reconcileMergedGitHubPullRequests must attribute merged sovereign PR to active/latest session");
        assertEquals(mergedSovereignPr.url(), reconciledReview.getPrUrl(),
                "reconcileMergedGitHubPullRequests must match merged sovereign worker/<taskId> and skip Closeout PR");
        assertTrue(reconciledReview.getMerged());

        // Part C: Legacy Jules token PR continues to pass executeMerge ownership gate
        UUID legacyTaskId = UUID.randomUUID();
        UUID legacySessionId = UUID.randomUUID();
        TaskEntity legacyTask = new TaskEntity();
        legacyTask.setId(legacyTaskId);
        legacyTask.setProject(project);
        legacyTask.setStatus(TaskStatus.review);

        JulesSessionEntity legacySession = new JulesSessionEntity();
        legacySession.setId(legacySessionId);
        legacySession.setTaskId(legacyTaskId);
        legacySession.setExternalSessionId("sessions/12568286363758467645");
        legacySession.setStatus("pr_opened");

        PrReviewEntity legacyReview = reviewWithStatus("success");
        legacyReview.setJulesSessionId(legacySessionId);
        legacyReview.setPrUrl("https://github.com/eneikdru/eneik-factory-v2/pull/40");

        when(julesSessions.findById(legacySessionId)).thenReturn(Optional.of(legacySession));
        when(tasks.findById(legacyTaskId)).thenReturn(Optional.of(legacyTask));
        when(settings.effectiveValue("github_token")).thenReturn("ghp_legacy_token");
        var allowedDecision = new OperationalPolicyService.OperationalDecision(
                projectId, OperationalAction.MERGE_PR, true, "OK", "ALLOWED", "Ready", List.of(), null);
        when(operationalPolicyService.authorize(eq(projectId), eq(OperationalAction.MERGE_PR)))
                .thenReturn(allowedDecision);
        var legacyPr = new GitHubPullRequestService.GitHubPullRequest(
                "https://github.com/eneikdru/eneik-factory-v2/pull/40", 40,
                "Legacy Jules change", "jules/sessions-12568286363758467645-schema", "jules",
                false, "main", false, Instant.now());
        when(gitHub.fetchPullRequestByNumber("eneikdru", "eneik-factory-v2", 40))
                .thenReturn(Optional.of(legacyPr));
        when(gitHub.mergeableState(project, 40))
                .thenReturn(Optional.of(new GitHubPullRequestService.MergeableState(true, "clean")));
        when(gitHub.pullRequestChecks(project, 40))
                .thenReturn(new GitHubPullRequestService.PullRequestChecks(true, true, "success", "All green"));

        java.net.http.HttpClient legacyHttpClient = mock(java.net.http.HttpClient.class);
        when(legacyHttpClient.send(any(java.net.http.HttpRequest.class), any()))
                .thenAnswer(inv -> {
                    java.net.http.HttpRequest req = inv.getArgument(0);
                    if ("PUT".equals(req.method())) {
                        return mockHttpResponse(200, "{\"merged\":true}");
                    }
                    return mockHttpResponse(200, "[{\"filename\":\"src/main/java/Legacy.java\"}]");
                });
        ReflectionTestUtils.setField(service, "sharedHttpClient", legacyHttpClient);

        service.executeMerge(legacyReview);

        assertEquals("success", legacyReview.getCiStatus());
        assertTrue(legacyReview.getMerged(),
                "Falsification: legacy Jules session token branch must remain 100% compatible");
    }

    @Test
    @DisplayName("Gate 25-1/25-2 Self-Heal (D013): Stale owner_mismatch on valid worker/<taskId> recovers while cross-task spoof stays terminal")
    void falsifyStaleOwnerMismatchReconciliation_recoversSovereignPrAndKeepsCrossTaskSpoofTerminal() {
        UUID projectId = UUID.randomUUID();
        UUID validTaskId = UUID.randomUUID();
        UUID spoofedTaskId = UUID.randomUUID();
        UUID otherTaskId = UUID.randomUUID();

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setStatus(ProjectStatus.active);
        project.setRepositoryName("eneik-factory-v2");

        TaskEntity validTask = new TaskEntity();
        validTask.setId(validTaskId);
        validTask.setProject(project);
        validTask.setStatus(TaskStatus.review);

        TaskEntity spoofedTask = new TaskEntity();
        spoofedTask.setId(spoofedTaskId);
        spoofedTask.setProject(project);
        spoofedTask.setStatus(TaskStatus.review);

        JulesSessionEntity validSession = new JulesSessionEntity();
        validSession.setId(UUID.randomUUID());
        validSession.setTaskId(validTaskId);
        validSession.setExternalSessionId("deepseek-" + UUID.randomUUID());
        validSession.setStatus("pr_opened");
        validSession.setPrUrl("https://github.com/eneikdru/eneik-factory-v2/pull/19");

        JulesSessionEntity spoofedSession = new JulesSessionEntity();
        spoofedSession.setId(UUID.randomUUID());
        spoofedSession.setTaskId(spoofedTaskId);
        spoofedSession.setExternalSessionId("deepseek-" + UUID.randomUUID());
        spoofedSession.setStatus("pr_opened");
        spoofedSession.setPrUrl("https://github.com/eneikdru/eneik-factory-v2/pull/29");

        PrReviewEntity validReview = reviewWithStatus("owner_mismatch");
        validReview.setJulesSessionId(validSession.getId());
        validReview.setPrUrl(validSession.getPrUrl());

        PrReviewEntity spoofedReview = reviewWithStatus("owner_mismatch");
        spoofedReview.setJulesSessionId(spoofedSession.getId());
        spoofedReview.setPrUrl(spoofedSession.getPrUrl());

        var validOpenPr = new GitHubPullRequestService.GitHubPullRequest(
                validSession.getPrUrl(), 19, "Sovereign PR", "worker/" + validTaskId,
                "eneik-bot", false, "main", false, Instant.now());
        var spoofedOpenPr = new GitHubPullRequestService.GitHubPullRequest(
                spoofedSession.getPrUrl(), 29, "Spoof PR", "worker/" + otherTaskId,
                "eneik-bot", false, "main", false, Instant.now());

        when(settings.effectiveBoolean("github_enabled")).thenReturn(true);
        when(projects.findByStatusOrderByCreatedAtDesc(ProjectStatus.active)).thenReturn(List.of(project));
        when(projects.findByStatusOrderByCreatedAtDesc(ProjectStatus.stalled)).thenReturn(List.of());
        when(gitHub.pullRequestSnapshot(project)).thenReturn(new GitHubPullRequestService.PullRequestSnapshot(
                true, "eneikdru", "eneik-factory-v2", List.of(validOpenPr, spoofedOpenPr), List.of(), ""));
        when(julesSessions.findByPrUrlIn(any())).thenReturn(List.of(validSession, spoofedSession));
        when(tasks.findById(validTaskId)).thenReturn(Optional.of(validTask));
        when(tasks.findById(spoofedTaskId)).thenReturn(Optional.of(spoofedTask));
        when(prReviews.existsByJulesSessionId(validSession.getId())).thenReturn(true);
        when(prReviews.existsByJulesSessionId(spoofedSession.getId())).thenReturn(true);
        when(prReviews.findByJulesSessionId(validSession.getId())).thenReturn(List.of(validReview));
        when(prReviews.findByJulesSessionId(spoofedSession.getId())).thenReturn(List.of(spoofedReview));
        when(gitHub.pullRequestChecks(project, 19))
                .thenReturn(new GitHubPullRequestService.PullRequestChecks(true, true, "success", "All green"));

        service.reconcileOpenGitHubPullRequests();

        assertEquals("success", validReview.getCiStatus(),
                "Stale owner_mismatch on valid sovereign worker/<taskId> must self-heal to real CI status");
        assertEquals("owner_mismatch", spoofedReview.getCiStatus(),
                "Genuine cross-task spoof worker/<otherTaskId> must remain terminal owner_mismatch");
        verify(prReviews).save(validReview);
        verify(prReviews, never()).save(spoofedReview);
    }

    @Test
    @DisplayName("MainHealthCircuitBreaker: blocks PR with own failure when main is red, merges repair PR with inherited failure")
    @SuppressWarnings("unchecked")
    void allowsRepairPrWithInheritedFailureButBlocksPrWithOwnFailure() throws Exception {
        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setName("eneik-factory-v2");
        project.setStatus(ProjectStatus.active);
        UUID taskId = UUID.randomUUID();

        TaskEntity task = new TaskEntity();
        task.setId(taskId);
        task.setProject(project);
        task.setTitle("Recovery: main CI green");
        task.setStatus(TaskStatus.review);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setId(UUID.randomUUID());
        session.setTaskId(taskId);
        session.setExternalSessionId("deepseek-repair-1");
        session.setPrUrl("https://github.com/eneikdru/eneik-factory-v2/pull/99");

        PrReviewEntity review = new PrReviewEntity();
        review.setId(UUID.randomUUID());
        review.setJulesSessionId(session.getId());
        review.setPrUrl(session.getPrUrl());
        review.setPrNumber(99);
        review.setMerged(false);

        var breaker = new com.eneik.production.services.quality.MainHealthCircuitBreaker(gitHub);
        AutoMergeService spyService = org.mockito.Mockito.spy(service);
        spyService.setMainHealthCircuitBreaker(breaker);

        when(settings.effectiveBoolean("github_enabled")).thenReturn(true);
        when(settings.effectiveValue("github_token")).thenReturn("ghp_test");
        when(operationalPolicyService.authorize(project.getId(), OperationalAction.MERGE_PR))
                .thenReturn(new OperationalPolicyService.OperationalDecision(
                        project.getId(), OperationalAction.MERGE_PR, true, "ACTIVE", "PERMITTED", "ok", List.of(), null));
        when(julesSessions.findById(session.getId())).thenReturn(Optional.of(session));
        when(tasks.findById(taskId)).thenReturn(Optional.of(task));
        when(gitHub.mergeableState(project, 99)).thenReturn(Optional.empty());
        when(gitHub.branchChecks(project, "main")).thenReturn(
                new GitHubPullRequestService.PullRequestChecks(
                        true, false, "failure", "MeasurementStorageMigrationTest=failure"));

        java.net.http.HttpResponse<String> okResponse = mock(java.net.http.HttpResponse.class);
        when(okResponse.statusCode()).thenReturn(200);
        when(okResponse.body()).thenReturn("{\"merged\":true}");
        org.mockito.Mockito.doReturn(okResponse).when(spyService).sendGitHub(any(), any());

        // Case 1: PR introduces its own failure -> MUST NOT merge even though main is red and title is fix(main-ci)
        var repairPr = new GitHubPullRequestService.GitHubPullRequest(
                session.getPrUrl(), 99, "fix(main-ci): repair migration test", "worker/" + taskId,
                "eneik-bot", false, "main", false, Instant.now());
        when(gitHub.fetchPullRequestByNumber("eneikdru", "eneik-factory-v2", 99)).thenReturn(Optional.of(repairPr));
        when(gitHub.pullRequestChecks(project, 99)).thenReturn(
                new GitHubPullRequestService.PullRequestChecks(
                        true, false, "failure", "MeasurementStorageMigrationTest=failure, NewOwnTest=failure"));

        spyService.executeMerge(review);
        assertFalse(review.getMerged(), "PR with its own failure must never merge");
        verify(spyService, never()).sendGitHub(any(), org.mockito.ArgumentMatchers.argThat(req -> "PUT".equals(req.method())));

        // Case 2: PR fails ONLY on inherited main failure and is a repair PR -> MUST merge
        when(gitHub.pullRequestChecks(project, 99)).thenReturn(
                new GitHubPullRequestService.PullRequestChecks(
                        true, false, "failure", "MeasurementStorageMigrationTest=failure"));

        spyService.executeMerge(review);
        assertTrue(review.getMerged(), "Repair PR with purely inherited main failure must merge");
        verify(spyService).sendGitHub(any(), org.mockito.ArgumentMatchers.argThat(req -> "PUT".equals(req.method())));
    }
}
