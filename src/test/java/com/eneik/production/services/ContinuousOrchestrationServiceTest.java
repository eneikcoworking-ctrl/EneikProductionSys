package com.eneik.production.services;

import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.ProjectStatus;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.models.persistence.WishlistEntity;
import com.eneik.production.models.persistence.WishlistStatus;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.repositories.WishlistRepository;
import com.eneik.production.services.compiler.TechnicalLeadCompiler;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.monitor.SystemProgressTracker;
import com.eneik.production.services.operational.OperationalPolicyService;
import com.eneik.production.services.orchestration.BranchGarbageCollectorService;
import com.eneik.production.services.settings.SystemSettingsService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.AccountStatus;
import com.eneik.production.models.persistence.WishlistSource;
import com.eneik.production.dto.operational.FlowCoreDto;
import com.eneik.production.dto.operational.FlowSpineDto;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContinuousOrchestrationServiceTest {

    @Test
    void systemWorkSnapshotCountsOnlyActiveProjects() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        JulesSessionRepository julesSessionRepository = mock(JulesSessionRepository.class);

        ProjectEntity activeProject = project(UUID.fromString("00000000-0000-0000-0000-000000000001"),
                "active", ProjectStatus.active);
        ProjectEntity frozenProject = project(UUID.fromString("00000000-0000-0000-0000-000000000002"),
                "frozen", ProjectStatus.frozen);
        TaskEntity queued = task(activeProject, TaskStatus.queued);
        TaskEntity review = task(activeProject, TaskStatus.review);
        TaskEntity frozenQueued = task(frozenProject, TaskStatus.queued);
        WishlistEntity pending = wishlist(activeProject.getId(), WishlistStatus.pending);
        JulesSessionEntity reviewSession = new JulesSessionEntity();
        reviewSession.setTaskId(review.getId());
        reviewSession.setPrUrl("https://github.com/org/repo/pull/1");
        // Finished, so the review task is work this factory can still move (2026-08-30, plan §4.43).
        reviewSession.setStatus("closed_terminal_task");

        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active)).thenReturn(List.of(activeProject));
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(activeProject.getId())).thenReturn(List.of(queued, review));
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(frozenProject.getId())).thenReturn(List.of(frozenQueued));
        when(wishlistRepository.findByProjectId(activeProject.getId())).thenReturn(List.of(pending));
        when(julesSessionRepository.findByTaskId(review.getId())).thenReturn(List.of(reviewSession));

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                mock(ProjectFlowService.class),
                mock(AccountRepository.class),
                julesSessionRepository,
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        ContinuousOrchestrationService.SystemWorkSnapshot snapshot = service.systemWorkSnapshot();

        assertEquals(1, snapshot.queuedTasks());
        assertEquals(1, snapshot.pendingWishlists());
        assertEquals(1, snapshot.activeNonTerminalTasks());
        assertEquals(1, snapshot.reviewTasksWithPr());
        assertTrue(snapshot.hasActionableWork());
    }

    /**
     * Plan §4.43. `stalled` is a globally blocking state: it denies ORCHESTRATE and both dispatch actions.
     * The predicate behind it counted a task already handed to a live Jules session as work the factory was
     * failing to move. Measured overnight 29->30.08: 122 identical SYSTEM STALLED errors, each printing
     * queuedTasks=0, pendingOrCompilingWishlists=0, activeNonTerminalTasks=1 - one session running and
     * nothing else - and 241 ticks spent in that state, which is where the client requirements returned to
     * the queue at 00:29 stopped being compiled. Sessions here run from two minutes to twenty hours.
     */
    @Test
    void aTaskAliveInsideAJulesSessionIsNotWorkTheFactoryIsFailingToMove() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        JulesSessionRepository julesSessionRepository = mock(JulesSessionRepository.class);

        ProjectEntity activeProject = project(UUID.fromString("00000000-0000-0000-0000-000000000003"),
                "active", ProjectStatus.active);
        TaskEntity inFlight = task(activeProject, TaskStatus.claimed);
        JulesSessionEntity liveSession = new JulesSessionEntity();
        liveSession.setTaskId(inFlight.getId());
        liveSession.setStatus("running");

        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active)).thenReturn(List.of(activeProject));
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(activeProject.getId())).thenReturn(List.of(inFlight));
        when(wishlistRepository.findByProjectId(activeProject.getId())).thenReturn(List.of());
        when(julesSessionRepository.findByTaskId(inFlight.getId())).thenReturn(List.of(liveSession));

        ContinuousOrchestrationService service = serviceOver(projectRepository, taskRepository,
                wishlistRepository, julesSessionRepository);

        ContinuousOrchestrationService.SystemWorkSnapshot snapshot = service.systemWorkSnapshot();

        assertEquals(0, snapshot.activeNonTerminalTasks());
        org.junit.jupiter.api.Assertions.assertFalse(snapshot.hasActionableWork(),
                "a session is running; the factory is waiting on another system, not stalling");
    }

    /**
     * The other half, and it is not optional: the same task with no live session IS work the factory should
     * be moving, and a stall verdict on it is real. Without this the change would simply switch the
     * detector off.
     */
    @Test
    void theSameTaskWithNoLiveSessionIsStillActionable() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        JulesSessionRepository julesSessionRepository = mock(JulesSessionRepository.class);

        ProjectEntity activeProject = project(UUID.fromString("00000000-0000-0000-0000-000000000004"),
                "active", ProjectStatus.active);
        TaskEntity stranded = task(activeProject, TaskStatus.claimed);
        JulesSessionEntity finished = new JulesSessionEntity();
        finished.setTaskId(stranded.getId());
        finished.setStatus("closed_terminal_task");

        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active)).thenReturn(List.of(activeProject));
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(activeProject.getId())).thenReturn(List.of(stranded));
        when(wishlistRepository.findByProjectId(activeProject.getId())).thenReturn(List.of());
        when(julesSessionRepository.findByTaskId(stranded.getId())).thenReturn(List.of(finished));

        ContinuousOrchestrationService.SystemWorkSnapshot snapshot = serviceOver(projectRepository,
                taskRepository, wishlistRepository, julesSessionRepository).systemWorkSnapshot();

        assertEquals(1, snapshot.activeNonTerminalTasks());
        assertTrue(snapshot.hasActionableWork());
    }

    private ContinuousOrchestrationService serviceOver(ProjectRepository projectRepository,
            TaskRepository taskRepository, WishlistRepository wishlistRepository,
            JulesSessionRepository julesSessionRepository) {
        return new ContinuousOrchestrationService(
                projectRepository,
                mock(ProjectFlowService.class),
                mock(AccountRepository.class),
                julesSessionRepository,
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class));
    }

    /**
     * 2026-08-01: the recovery cooldown math itself moved entirely to AccountHealthService (see
     * AccountHealthServiceTest for the data-driven median+z*sigma backoff verification) - this class is
     * now only a scheduled trigger, so its own test only verifies delegation, not the math.
     */
    @Test
    void recoverStaleBlockedAccountsDelegatesToAccountHealthService() {
        var accountHealthService = mock(com.eneik.production.services.accounts.AccountHealthService.class);
        when(accountHealthService.recoverEligibleAccounts()).thenReturn(2);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                mock(ProjectRepository.class),
                mock(ProjectFlowService.class),
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class),
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                mock(TaskRepository.class),
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                accountHealthService,
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        service.recoverStaleBlockedAccounts();

        verify(accountHealthService, times(1)).recoverEligibleAccounts();
    }

    // --- checkForDuplicateTaskContent (2026-08-04, live incident: test-forty-first stuck for hours in
    // BLOCKED_BY_DUPLICATE_CONTENT, a hard-stop state with no recovery path, purely because 4 pairs of
    // long-since-`done` duplicate tasks sat in the last-30-tasks window) --------------------------------

    private TaskEntity taskWithSliceTitle(ProjectEntity project, TaskStatus status, String sliceTitle) {
        TaskEntity task = task(project, status);
        com.fasterxml.jackson.databind.node.ObjectNode payload = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        payload.put("slice_title", sliceTitle);
        task.setPayload(payload);
        return task;
    }

    @Test
    void duplicateContentAmongOnlyTerminalTasksDoesNotBlock() {
        ProjectEntity project = project(UUID.randomUUID(), "test-forty-first", ProjectStatus.active);
        TaskRepository taskRepository = mock(TaskRepository.class);
        List<TaskEntity> duplicates = List.of(
                taskWithSliceTitle(project, TaskStatus.done, "Internal work item 2 (BARCAN-TAG-06) from wishlist"),
                taskWithSliceTitle(project, TaskStatus.done, "Internal work item 2 (BARCAN-TAG-06) from wishlist"),
                taskWithSliceTitle(project, TaskStatus.done, "Internal work item 2 (BARCAN-TAG-06) from wishlist"),
                taskWithSliceTitle(project, TaskStatus.done, "Internal work item 2 (BARCAN-TAG-06) from wishlist"));
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(duplicates);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                mock(ProjectRepository.class), mock(ProjectFlowService.class), mock(AccountRepository.class),
                mock(JulesSessionRepository.class), mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class), mock(TechnicalLeadCompiler.class), mock(MLPredictionServiceClient.class),
                taskRepository, new SystemProgressTracker(), mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class), mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class), mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class));

        boolean duplicated = ReflectionTestUtils.invokeMethod(service, "checkForDuplicateTaskContent", project);

        assertEquals(false, duplicated);
    }

    @Test
    void duplicateContentAmongActiveTasksStillBlocks() {
        // Regression guard: the fix must only exempt already-resolved duplicates, not disable the
        // detector entirely - a real, currently-active generation fallback must still be caught.
        ProjectEntity project = project(UUID.randomUUID(), "test-forty-first", ProjectStatus.active);
        TaskRepository taskRepository = mock(TaskRepository.class);
        List<TaskEntity> duplicates = List.of(
                taskWithSliceTitle(project, TaskStatus.queued, "Coverage gap falsification"),
                taskWithSliceTitle(project, TaskStatus.queued, "Coverage gap falsification"),
                taskWithSliceTitle(project, TaskStatus.review, "Coverage gap falsification"));
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(duplicates);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                mock(ProjectRepository.class), mock(ProjectFlowService.class), mock(AccountRepository.class),
                mock(JulesSessionRepository.class), mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class), mock(TechnicalLeadCompiler.class), mock(MLPredictionServiceClient.class),
                taskRepository, new SystemProgressTracker(), mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class), mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class), mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class));

        boolean duplicated = ReflectionTestUtils.invokeMethod(service, "checkForDuplicateTaskContent", project);

        assertEquals(true, duplicated);
    }

    @Test
    void duplicateGenerationVelocityDetectsExcessiveCompilerSessionsWithoutBlockingSystem() {
        ProjectEntity project = project(UUID.randomUUID(), "test-forty-second", ProjectStatus.active);
        TaskRepository taskRepository = mock(TaskRepository.class);
        JulesSessionRepository julesSessionRepository = mock(JulesSessionRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        var defectJournalService = mock(com.eneik.production.kaizen.service.DefectJournalService.class);
        var defectJournalRepository = mock(com.eneik.production.kaizen.repository.DefectJournalRepository.class);

        String sharedContentKey = "compile:" + project.getId() + ":sha256abc";
        // V137: a single compiler task row exists in the database
        TaskEntity compilerTask = task(project, TaskStatus.done);
        compilerTask.setContentKey(sharedContentKey);
        compilerTask.setDescription("Compile into task graph: .eneik/records/task-plan-" + UUID.randomUUID() + ".json");

        // 4 Jules sessions dispatched in the 2-hour window (exceeding COMPILE_ATTEMPT_BUDGET = 3)
        Instant now = Instant.now();
        JulesSessionEntity s1 = new JulesSessionEntity(); s1.setTaskId(compilerTask.getId()); s1.setCreatedAt(now.minusSeconds(3000));
        JulesSessionEntity s2 = new JulesSessionEntity(); s2.setTaskId(compilerTask.getId()); s2.setCreatedAt(now.minusSeconds(2000));
        JulesSessionEntity s3 = new JulesSessionEntity(); s3.setTaskId(compilerTask.getId()); s3.setCreatedAt(now.minusSeconds(1000));
        JulesSessionEntity s4 = new JulesSessionEntity(); s4.setTaskId(compilerTask.getId()); s4.setCreatedAt(now.minusSeconds(200));
        List<JulesSessionEntity> sessions = List.of(s1, s2, s3, s4);

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(compilerTask));
        when(taskRepository.findByProjectIdAndContentKeyStartingWith(project.getId(), "compile:")).thenReturn(List.of(compilerTask));
        when(taskRepository.findByProjectIdAndCreatedAtAfter(org.mockito.ArgumentMatchers.eq(project.getId()), org.mockito.ArgumentMatchers.any(java.time.Instant.class)))
                .thenReturn(List.of());
        when(julesSessionRepository.findByTaskIdIn(List.of(compilerTask.getId()))).thenReturn(sessions);
        when(defectJournalRepository.findByProjectIdAndCreatedAtAfter(org.mockito.ArgumentMatchers.eq(project.getId()), org.mockito.ArgumentMatchers.any(java.time.Instant.class)))
                .thenReturn(List.of());

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                mock(ProjectRepository.class), mock(ProjectFlowService.class), mock(AccountRepository.class),
                julesSessionRepository, mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository, mock(TechnicalLeadCompiler.class), mock(MLPredictionServiceClient.class),
                taskRepository, new SystemProgressTracker(), mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class), mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class), mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class));

        service.setDefectJournalService(defectJournalService);
        service.setDefectJournalRepository(defectJournalRepository);

        // 1. In-flight stuck duplicate check does NOT trip because compiler task is terminal
        boolean duplicated = ReflectionTestUtils.invokeMethod(service, "checkForDuplicateTaskContent", project);
        assertEquals(false, duplicated);

        // 2. Velocity check detects 4 sessions > budget 3, and records defect with rootCausePatternId = null
        service.checkDuplicateGenerationVelocity(project);

        verify(defectJournalService, times(1)).recordDefect(
                org.mockito.ArgumentMatchers.eq(project.getId()),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(), // rootCausePatternId must be null
                org.mockito.ArgumentMatchers.eq("HIGH"),
                org.mockito.ArgumentMatchers.eq("WASTE_REDUCTION"),
                org.mockito.ArgumentMatchers.eq("ContinuousOrchestrationService"),
                org.mockito.ArgumentMatchers.eq("DUPLICATE_GENERATION_VELOCITY"),
                org.mockito.ArgumentMatchers.contains(sharedContentKey),
                org.mockito.ArgumentMatchers.eq(4.0)
        );

        // 3. Second call within the same window when defect is already present does NOT duplicate record
        var recordedDefect = new com.eneik.production.kaizen.model.DefectJournalEntity(
                project.getId(), null, null, "HIGH", "WASTE_REDUCTION", "ContinuousOrchestrationService",
                "DUPLICATE_GENERATION_VELOCITY", "Threshold exceeded for contentKey: '" + sharedContentKey + "'", 4.0);
        when(defectJournalRepository.findByProjectIdAndCreatedAtAfter(org.mockito.ArgumentMatchers.eq(project.getId()), org.mockito.ArgumentMatchers.any(java.time.Instant.class)))
                .thenReturn(List.of(recordedDefect));

        service.checkDuplicateGenerationVelocity(project);
        // still 1 invocation total
        verify(defectJournalService, times(1)).recordDefect(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()
        );
    }

    @Test
    void duplicateGenerationVelocityAllowsLawfulRecoveryDepthAndThrowsOnNullBeans() {
        ProjectEntity project = project(UUID.randomUUID(), "test-forty-third", ProjectStatus.active);
        TaskRepository taskRepository = mock(TaskRepository.class);
        var defectJournalService = mock(com.eneik.production.kaizen.service.DefectJournalService.class);
        var defectJournalRepository = mock(com.eneik.production.kaizen.repository.DefectJournalRepository.class);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                mock(ProjectRepository.class), mock(ProjectFlowService.class), mock(AccountRepository.class),
                mock(JulesSessionRepository.class), mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class), mock(TechnicalLeadCompiler.class), mock(MLPredictionServiceClient.class),
                taskRepository, new SystemProgressTracker(), mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class), mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class), mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class));

        // Fail-closed setters
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.setDefectJournalService(null));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.setDefectJournalRepository(null));

        service.setDefectJournalService(defectJournalService);
        service.setDefectJournalRepository(defectJournalRepository);

        // 1 base task + 2 recovery tasks = 3 tasks total with identical slice_title
        String sliceTitle = "Auth slice work";
        TaskEntity t1 = taskWithSliceTitle(project, TaskStatus.failed, sliceTitle);
        TaskEntity t2 = taskWithSliceTitle(project, TaskStatus.failed, sliceTitle);
        TaskEntity t3 = taskWithSliceTitle(project, TaskStatus.done, sliceTitle);
        List<TaskEntity> lawfulBatch = List.of(t1, t2, t3);

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(lawfulBatch);
        when(taskRepository.findByProjectIdAndCreatedAtAfter(org.mockito.ArgumentMatchers.eq(project.getId()), org.mockito.ArgumentMatchers.any(java.time.Instant.class)))
                .thenReturn(lawfulBatch);

        // Lawful budget (3 attempts) does NOT trigger defect
        service.checkDuplicateGenerationVelocity(project);
        verify(defectJournalService, never()).recordDefect(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()
        );
    }

    @Test
    void duplicateGenerationVelocityIgnoresLifetimeAttemptsAndOlderSessions() {
        ProjectEntity project = project(UUID.randomUUID(), "test-forty-fourth", ProjectStatus.active);
        TaskRepository taskRepository = mock(TaskRepository.class);
        var julesSessionRepository = mock(JulesSessionRepository.class);
        var defectJournalService = mock(com.eneik.production.kaizen.service.DefectJournalService.class);
        var defectJournalRepository = mock(com.eneik.production.kaizen.repository.DefectJournalRepository.class);
        var wishlistRepository = mock(WishlistRepository.class);

        String sharedContentKey = "compile:" + project.getId() + ":sha256xyz";
        TaskEntity compilerTask = task(project, TaskStatus.done);
        compilerTask.setContentKey(sharedContentKey);

        // 4 sessions in lifetime, but 3 occurred outside the 2-hour window (only 1 inside window)
        Instant now = Instant.now();
        JulesSessionEntity s1 = new JulesSessionEntity(); s1.setTaskId(compilerTask.getId()); s1.setCreatedAt(now.minusSeconds(15000));
        JulesSessionEntity s2 = new JulesSessionEntity(); s2.setTaskId(compilerTask.getId()); s2.setCreatedAt(now.minusSeconds(12000));
        JulesSessionEntity s3 = new JulesSessionEntity(); s3.setTaskId(compilerTask.getId()); s3.setCreatedAt(now.minusSeconds(9000));
        JulesSessionEntity s4 = new JulesSessionEntity(); s4.setTaskId(compilerTask.getId()); s4.setCreatedAt(now.minusSeconds(600)); // only 1 in window
        List<JulesSessionEntity> sessions = List.of(s1, s2, s3, s4);

        // Wishlist with 4 lifetime attempts on a raised ceiling of 5
        WishlistEntity wishlist = new WishlistEntity();
        wishlist.setCompileAttempts(4);
        wishlist.setCompileAttemptCeiling(5); // ceiling = 5

        when(taskRepository.findByProjectIdAndCreatedAtAfter(org.mockito.ArgumentMatchers.eq(project.getId()), org.mockito.ArgumentMatchers.any(java.time.Instant.class)))
                .thenReturn(List.of());
        when(taskRepository.findByProjectIdAndContentKeyStartingWith(project.getId(), "compile:"))
                .thenReturn(List.of(compilerTask));
        when(julesSessionRepository.findByTaskIdIn(List.of(compilerTask.getId()))).thenReturn(sessions);
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of(wishlist));

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                mock(ProjectRepository.class), mock(ProjectFlowService.class), mock(AccountRepository.class),
                julesSessionRepository, mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository, mock(TechnicalLeadCompiler.class), mock(MLPredictionServiceClient.class),
                taskRepository, new SystemProgressTracker(), mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class), mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class), mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class));

        service.setDefectJournalService(defectJournalService);
        service.setDefectJournalRepository(defectJournalRepository);

        service.checkDuplicateGenerationVelocity(project);

        // No defect recorded: 1 session in window <= budget 3, and lifetime attempts are not falsely reported as 2-hour rate
        verify(defectJournalService, never()).recordDefect(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()
        );
    }

    @Test
    void continuousOrchestrateDelegatesVerdictObservationForActiveProjects() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        ProjectEntity activeProject = project(UUID.randomUUID(), "active-test", ProjectStatus.active);
        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active))
                .thenReturn(List.of(activeProject));

        var verdictObserver = mock(com.eneik.production.services.verdict.AutonomousVerdictObservationService.class);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                mock(ProjectFlowService.class),
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class),
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                mock(TaskRepository.class),
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class),
                verdictObserver
        );

        service.continuousOrchestrate();

        verify(verdictObserver, times(1)).observe(activeProject.getId());
    }

    // ANTI_MIRROR_TELEMETRY (D013, LYUDVIG_VITGENSHTEYN_14) / Prescription 11:
    // Factory self-reports must rely on genuine external deliverables (dispatch, merge),
    // never on internal stories, polls, audits or boot timestamps.

    @Test
    void startupWithoutDeliverablesDoesNotReportOk() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        ProjectEntity activeProject = project(UUID.randomUUID(), "active-test", ProjectStatus.active);
        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active))
                .thenReturn(List.of(activeProject));

        TaskRepository taskRepository = mock(TaskRepository.class);
        TaskEntity queuedTask = task(activeProject, TaskStatus.queued);
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(activeProject.getId()))
                .thenReturn(List.of(queuedTask));

        AccountRepository accountRepository = mock(AccountRepository.class);
        AccountEntity idleAccount = new AccountEntity();
        idleAccount.setEnabled(true);
        idleAccount.setStatus(AccountStatus.idle);
        when(accountRepository.findAll()).thenReturn(List.of(idleAccount));
        when(accountRepository.existsByEnabledTrueAndStatus(AccountStatus.idle)).thenReturn(true);

        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        SystemProgressTracker freshTracker = new SystemProgressTracker(); // startedAt=now, lastProgressAt=null

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                mock(ProjectFlowService.class),
                accountRepository,
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class),
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                freshTracker,
                settingsService,
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class),
                mock(com.eneik.production.services.verdict.AutonomousVerdictObservationService.class)
        );

        ReflectionTestUtils.invokeMethod(service, "checkForSystemStall");

        verify(settingsService, times(1)).save("system_stall_status", "undetermined");
        verify(settingsService, never()).save("system_stall_status", "ok");
    }

    @Test
    void windowElapsedWithoutDeliverableReportsStalledEvenIfAuditsRan() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        ProjectEntity activeProject = project(UUID.randomUUID(), "active-test", ProjectStatus.active);
        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active))
                .thenReturn(List.of(activeProject));

        TaskRepository taskRepository = mock(TaskRepository.class);
        TaskEntity queuedTask = task(activeProject, TaskStatus.queued);
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(activeProject.getId()))
                .thenReturn(List.of(queuedTask));

        AccountRepository accountRepository = mock(AccountRepository.class);
        AccountEntity idleAccount = new AccountEntity();
        idleAccount.setEnabled(true);
        idleAccount.setStatus(AccountStatus.idle);
        when(accountRepository.findAll()).thenReturn(List.of(idleAccount));
        when(accountRepository.existsByEnabledTrueAndStatus(AccountStatus.idle)).thenReturn(true);

        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        // Tracker started 60 minutes ago, no external progress recorded (internal audits/compilations don't call recordProgress)
        SystemProgressTracker staleTracker = new SystemProgressTracker(java.time.Instant.now().minus(java.time.Duration.ofMinutes(60)));

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                mock(ProjectFlowService.class),
                accountRepository,
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class),
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                staleTracker,
                settingsService,
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class),
                mock(com.eneik.production.services.verdict.AutonomousVerdictObservationService.class)
        );

        ReflectionTestUtils.invokeMethod(service, "checkForSystemStall");

        verify(settingsService, times(1)).save("system_stall_status", "stalled");
        verify(settingsService, never()).save("system_stall_status", "ok");
        // NUEL_BELNAP_03_TRUTH_STATUS_TABLE (Prescription 57, D012):
        // Project transitions to first-class ProjectStatus.stalled, distinguished from active by 1 read
        verify(projectRepository, times(1)).save(activeProject);
        assertEquals(ProjectStatus.stalled, activeProject.getStatus());
        assertTrue(activeProject.isStalled());
    }

    @Test
    void stalledProjectRecoversToActiveWhenProgressRecordedWithinWindow() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        ProjectEntity stalledProject = project(UUID.randomUUID(), "stalled-test", ProjectStatus.stalled);
        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.stalled))
                .thenReturn(List.of(stalledProject));

        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        SystemProgressTracker tracker = new SystemProgressTracker();
        tracker.recordProgress(java.time.Instant.now().minus(java.time.Duration.ofMinutes(5)));

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                mock(ProjectFlowService.class),
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class),
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                mock(TaskRepository.class),
                tracker,
                settingsService,
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class),
                mock(com.eneik.production.services.verdict.AutonomousVerdictObservationService.class)
        );

        ReflectionTestUtils.invokeMethod(service, "checkForSystemStall");

        verify(settingsService, times(1)).save("system_stall_status", "ok");
        verify(projectRepository, times(1)).save(stalledProject);
        assertEquals(ProjectStatus.active, stalledProject.getStatus());
        assertTrue(stalledProject.isActive());
    }

    @Test
    void stalledProjectIsDistinguishableFromActiveBySingleStateRead() {
        // NUEL_BELNAP_03_TRUTH_STATUS_TABLE: verification & refutation test (Prescription 57)
        ProjectEntity running = project(UUID.randomUUID(), "running", ProjectStatus.active);
        ProjectEntity stalled = project(UUID.randomUUID(), "wedged", ProjectStatus.stalled);

        // Verification: standing project is distinguished from progressing project by a single read
        assertTrue(running.isActive());
        org.junit.jupiter.api.Assertions.assertFalse(running.isStalled());
        assertEquals(ProjectStatus.active, running.getStatus());

        assertTrue(stalled.isStalled());
        org.junit.jupiter.api.Assertions.assertFalse(stalled.isActive());
        assertEquals(ProjectStatus.stalled, stalled.getStatus());

        // Refutation: a reader checking status cannot conflate a stalled project with an active project
        org.junit.jupiter.api.Assertions.assertNotEquals(running.getStatus(), stalled.getStatus());
    }

    @Test
    void genuineDeliverableReportsOkWithinWindow() {
        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        SystemProgressTracker tracker = new SystemProgressTracker();
        tracker.recordProgress(java.time.Instant.now().minus(java.time.Duration.ofMinutes(5)));

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                mock(ProjectRepository.class),
                mock(ProjectFlowService.class),
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class),
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                mock(TaskRepository.class),
                tracker,
                settingsService,
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class),
                mock(com.eneik.production.services.verdict.AutonomousVerdictObservationService.class)
        );

        ReflectionTestUtils.invokeMethod(service, "checkForSystemStall");

        verify(settingsService, times(1)).save("system_stall_status", "ok");
    }

    @Test
    void resetDailyLimitedAccounts_resetsAccountsAndRequeuesUntestedTasks() {
        com.eneik.production.services.accounts.AccountHealthService accountHealthService =
                mock(com.eneik.production.services.accounts.AccountHealthService.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);
        AccountRepository accountRepository = mock(AccountRepository.class);

        when(accountHealthService.resetDailyLimitedAccounts()).thenReturn(2);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                mock(ProjectRepository.class),
                projectFlowService,
                accountRepository,
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class),
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                mock(TaskRepository.class),
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                accountHealthService,
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class),
                mock(com.eneik.production.services.verdict.AutonomousVerdictObservationService.class)
        );

        service.resetDailyLimitedAccounts();

        verify(accountHealthService).resetDailyLimitedAccounts();
        verify(accountRepository).resetDailySessionCounts();
        verify(projectFlowService).requeueUntestedTasksOnRestoredCapacity();
    }

    @Test
    void isDispatchableQueuedWorkRequiresValidTargetContextAndNonRejectedStatus() {
        ProjectEntity project = project(UUID.randomUUID(), "test-project", ProjectStatus.active);

        TaskEntity validTask = task(project, TaskStatus.queued);
        validTask.setTargetContext(com.eneik.production.models.persistence.TargetContext.PRODUCT_CODEBASE);
        assertTrue(ContinuousOrchestrationService.isDispatchableQueuedWorkForStallCheck(validTask));

        TaskEntity undeterminedTask = task(project, TaskStatus.queued);
        undeterminedTask.setTargetContext(com.eneik.production.models.persistence.TargetContext.UNDETERMINED);
        org.junit.jupiter.api.Assertions.assertFalse(ContinuousOrchestrationService.isDispatchableQueuedWorkForStallCheck(undeterminedTask));

        TaskEntity nullTargetTask = new TaskEntity();
        nullTargetTask.setStatus(TaskStatus.queued);
        nullTargetTask.setTargetContext(null);
        org.junit.jupiter.api.Assertions.assertFalse(ContinuousOrchestrationService.isDispatchableQueuedWorkForStallCheck(nullTargetTask));

        TaskEntity rejectedTask = task(project, TaskStatus.queued);
        rejectedTask.setTargetContext(com.eneik.production.models.persistence.TargetContext.PRODUCT_CODEBASE);
        rejectedTask.setJulesDispatchStatus("Dispatch rejected: target context is undetermined");
        org.junit.jupiter.api.Assertions.assertFalse(ContinuousOrchestrationService.isDispatchableQueuedWorkForStallCheck(rejectedTask));
    }

    @Test
    void systemWorkSnapshotQuarantinesUndispatchableQueuedTasksAndAvoidsFalseStall() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        JulesSessionRepository julesSessionRepository = mock(JulesSessionRepository.class);

        ProjectEntity activeProject = project(UUID.randomUUID(), "active", ProjectStatus.active);

        // Queued task with broken contract (undetermined targetContext and dispatch rejected)
        TaskEntity brokenTask = new TaskEntity();
        brokenTask.setId(UUID.randomUUID());
        brokenTask.setProject(activeProject);
        brokenTask.setStatus(TaskStatus.queued);
        brokenTask.setTargetContext(com.eneik.production.models.persistence.TargetContext.UNDETERMINED);
        brokenTask.setJulesDispatchStatus("Dispatch rejected: target context is undetermined");

        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active)).thenReturn(List.of(activeProject));
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(activeProject.getId())).thenReturn(List.of(brokenTask));
        when(wishlistRepository.findByProjectId(activeProject.getId())).thenReturn(List.of());

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                mock(ProjectFlowService.class),
                mock(AccountRepository.class),
                julesSessionRepository,
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        ContinuousOrchestrationService.SystemWorkSnapshot snapshot = service.systemWorkSnapshot();

        assertEquals(0, snapshot.queuedTasks());
        org.junit.jupiter.api.Assertions.assertFalse(snapshot.hasActionableWork());
        assertEquals(TaskStatus.blocked, brokenTask.getStatus());
        verify(taskRepository).save(brokenTask);
    }

    @Test
    void testKarlPopper01FalsificationHarnessRecoversBlockedByMainCi() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);
        AccountRepository accountRepository = mock(AccountRepository.class);
        JulesSessionRepository julesSessionRepository = mock(JulesSessionRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);

        ProjectEntity project = project(UUID.fromString("00000000-0000-0000-0000-000000000099"),
                "knowledge-base-crie", ProjectStatus.active);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                projectFlowService,
                accountRepository,
                julesSessionRepository,
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(com.eneik.production.services.MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        // Given: project is BLOCKED_BY_MAIN_CI with failing telemetry tests
        FlowCoreDto flowSnapshot = mock(FlowCoreDto.class);
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);

        when(flowSnapshot.snapshot()).thenReturn(spine);
        when(spine.currentState()).thenReturn("BLOCKED_BY_MAIN_CI");
        when(spine.counts()).thenReturn(counts);
        when(counts.mainCiStatus()).thenReturn("failure");
        when(spine.blockingReason()).thenReturn("TelemetryMetricsServiceTest=failure, InternalServiceTest=failure");

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of());
        when(taskRepository.countByProjectIdAndStatus(project.getId(), TaskStatus.queued)).thenReturn(1L);
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of());

        // When: Popper Falsification Harness runs
        assertTrue(ContinuousOrchestrationService.isMainCiRecoveryNeeded(flowSnapshot));
        ContinuousOrchestrationService.MainCiRecoveryResult result = service.recoverFailingMainCi(project, flowSnapshot);

        // Then: Targeted MAIN_CI_RECOVERY is triggered without deadlock
        assertTrue(result.recoveryActive());
        assertEquals("TRIGGERED", result.status());
        assertTrue(result.failingTests().contains("TelemetryMetricsServiceTest"));
        assertTrue(result.failingTests().contains("InternalServiceTest"));

        ArgumentCaptor<WishlistEntity> wishlistCaptor = ArgumentCaptor.forClass(WishlistEntity.class);
        verify(wishlistRepository).save(wishlistCaptor.capture());
        WishlistEntity saved = wishlistCaptor.getValue();
        assertEquals(WishlistSource.self_falsification, saved.getSource());
        assertEquals("MAIN_CI_RECOVERY", saved.getTocConstraintRef());
        assertEquals("BARCAN-TAG-06", saved.getSourceRoleTag());
        assertTrue(saved.getContent().contains("KARL_POPPER_01_FALSIFICATION_HARNESS"));
        assertTrue(saved.getDod().contains("KARL_POPPER_01_FALSIFICATION_HARNESS"));
        assertTrue(saved.getContent().contains("TelemetryMetricsServiceTest"));
        assertTrue(saved.getContent().contains("InternalServiceTest"));

        verify(projectFlowService).orchestrate(project.getId());
        verify(projectFlowService).dispatchQueuedTasks(project.getId());

        // Falsification check 2: Second run does NOT duplicate wishlist if task/wishlist is already in flight
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of(saved));
        ContinuousOrchestrationService.MainCiRecoveryResult secondRun = service.recoverFailingMainCi(project, flowSnapshot);
        assertTrue(secondRun.recoveryActive());
        assertEquals("IN_PROGRESS", secondRun.status());
        verify(wishlistRepository, times(1)).save(any());
    }

    @Test
    void mainCiRecoveryDoesNotDispatchWhenQueuedTasksCountIsZero() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);

        ProjectEntity project = project(UUID.randomUUID(), "eneik-factory-v2", ProjectStatus.active);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                projectFlowService,
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        FlowCoreDto flowSnapshot = mock(FlowCoreDto.class);
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);
        when(flowSnapshot.snapshot()).thenReturn(spine);
        when(spine.currentState()).thenReturn("BLOCKED_BY_MAIN_CI");
        when(spine.counts()).thenReturn(counts);
        when(counts.mainCiStatus()).thenReturn("failure");
        when(spine.blockingReason()).thenReturn("MainCiTest=failure");

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of());
        when(taskRepository.countByProjectIdAndStatus(project.getId(), TaskStatus.queued)).thenReturn(0L);
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of());

        ContinuousOrchestrationService.MainCiRecoveryResult firstRun = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("TRIGGERED", firstRun.status());
        verify(projectFlowService, times(1)).orchestrate(project.getId());
        verify(projectFlowService, never()).dispatchQueuedTasks(project.getId());

        WishlistEntity pendingRecovery = new WishlistEntity();
        pendingRecovery.setId(UUID.randomUUID());
        pendingRecovery.setSource(WishlistSource.self_falsification);
        pendingRecovery.setTocConstraintRef("MAIN_CI_RECOVERY");
        pendingRecovery.setStatus(WishlistStatus.pending);
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of(pendingRecovery));

        ContinuousOrchestrationService.MainCiRecoveryResult secondRun = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("IN_PROGRESS", secondRun.status());
        verify(projectFlowService, times(2)).orchestrate(project.getId());
        verify(projectFlowService, never()).dispatchQueuedTasks(project.getId());
    }

    @Test
    void mainCiRecoveryDoesNotInjectHardcodedForeignTestNames() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);

        ProjectEntity project = project(UUID.randomUUID(), "eneik-factory-v2", ProjectStatus.active);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                projectFlowService,
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        FlowCoreDto flowSnapshot = mock(FlowCoreDto.class);
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);
        when(flowSnapshot.snapshot()).thenReturn(spine);
        when(spine.currentState()).thenReturn("BLOCKED_BY_MAIN_CI");
        when(spine.counts()).thenReturn(counts);
        when(counts.mainCiStatus()).thenReturn("failure");

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of());
        when(taskRepository.countByProjectIdAndStatus(project.getId(), TaskStatus.queued)).thenReturn(0L);
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of());

        // Case 1: blockingReason has no *Test class names and workspacePath is null
        when(spine.blockingReason()).thenReturn("Main branch CI is failing");
        ContinuousOrchestrationService.MainCiRecoveryResult genericResult = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("TRIGGERED", genericResult.status());
        assertTrue(genericResult.failingTests().isEmpty());

        ArgumentCaptor<WishlistEntity> wishlistCaptor = ArgumentCaptor.forClass(WishlistEntity.class);
        verify(wishlistRepository).save(wishlistCaptor.capture());
        WishlistEntity genericSaved = wishlistCaptor.getValue();
        assertTrue(genericSaved.getContent().contains("Main branch CI is failing"));
        assertTrue(genericSaved.getContent().contains("mvn test"));
        assertFalse(genericSaved.getContent().contains("MainBranchTestSuite"));
        assertFalse(genericSaved.getJtbd().contains("MainBranchTestSuite"));
        assertFalse(genericSaved.getAcceptanceCriteria().contains("MainBranchTestSuite"));
        assertFalse(genericSaved.getDod().contains("MainBranchTestSuite"));
        assertFalse(genericSaved.getContent().contains("TelemetryMetricsService"));
        assertFalse(genericSaved.getContent().contains("InternalService"));

        // Case 1b: blockingReason is blank -> neutral mvn test fallback without MainBranchTestSuite
        when(spine.blockingReason()).thenReturn("   ");
        ContinuousOrchestrationService.MainCiRecoveryResult blankReasonResult = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("TRIGGERED", blankReasonResult.status());
        assertTrue(blankReasonResult.failingTests().isEmpty());
        verify(wishlistRepository, times(2)).save(wishlistCaptor.capture());
        WishlistEntity blankSaved = wishlistCaptor.getValue();
        assertTrue(blankSaved.getContent().contains("main branch CI verification (mvn test)"));
        assertFalse(blankSaved.getContent().contains("MainBranchTestSuite"));
        assertFalse(blankSaved.getAcceptanceCriteria().contains("MainBranchTestSuite"));
        assertFalse(blankSaved.getDod().contains("MainBranchTestSuite"));

        // Case 2: blockingReason names actual project tests
        when(spine.blockingReason()).thenReturn("WorkflowRunTest=failure, SecurityGateTest=failure");
        ContinuousOrchestrationService.MainCiRecoveryResult specificResult = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals(List.of("WorkflowRunTest", "SecurityGateTest"), specificResult.failingTests());
    }

    @Test
    void testNiklasLuhmann01PerpetualAutopoiesisEvolution() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);

        ProjectEntity project = project(UUID.randomUUID(), "knowledge-base-crie", ProjectStatus.active);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                projectFlowService,
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(com.eneik.production.services.MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        // Given: Empty queue / idle state (0 queued, 0 active, 0 review)
        FlowCoreDto flowSnapshot = mock(FlowCoreDto.class);
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);

        when(flowSnapshot.snapshot()).thenReturn(spine);
        when(spine.counts()).thenReturn(counts);
        when(counts.queuedTasks()).thenReturn(0L);
        when(counts.activeTasks()).thenReturn(0L);
        when(counts.reviewTasks()).thenReturn(0L);

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of());
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of());

        // Pass 1 Operator directive (2026-12-22): Perpetual Autopoiesis is DISABLED by default (strict Operator Pull)
        assertFalse(service.isPerpetualAutopoiesisEvolutionNeeded(project, flowSnapshot));
        ContinuousOrchestrationService.AutopoiesisEvolutionResult disabledResult =
                service.triggerPerpetualAutopoiesisEvolution(project, flowSnapshot);
        assertFalse(disabledResult.evolutionTriggered());
        assertEquals("NOT_NEEDED", disabledResult.status());
        verify(wishlistRepository, never()).save(any(WishlistEntity.class));

        // When explicitly enabled via configuration flag, evolution remains deduplicated
        org.springframework.test.util.ReflectionTestUtils.setField(service, "perpetualAutopoiesisEnabled", true);
        assertTrue(service.isPerpetualAutopoiesisEvolutionNeeded(project, flowSnapshot));
        ContinuousOrchestrationService.AutopoiesisEvolutionResult result = service.triggerPerpetualAutopoiesisEvolution(project, flowSnapshot);

        // Then: Evolution is triggered
        assertTrue(result.evolutionTriggered());
        assertEquals("TRIGGERED", result.status());
        assertEquals("PERPETUAL_AUTOPOIESIS", result.targetConstraint());

        ArgumentCaptor<WishlistEntity> wishlistCaptor = ArgumentCaptor.forClass(WishlistEntity.class);
        verify(wishlistRepository).save(wishlistCaptor.capture());
        WishlistEntity saved = wishlistCaptor.getValue();
        assertEquals(WishlistSource.self_falsification, saved.getSource());
        assertEquals("PERPETUAL_AUTOPOIESIS", saved.getTocConstraintRef());
        assertEquals("BARCAN-TAG-11", saved.getSourceRoleTag());
        assertTrue(saved.getContent().contains("Quality hardening check"));
        assertFalse(saved.getContent().contains("1713"), "Pass 2: zero client-specific CRIE hardcodes");

        // Second run does NOT duplicate wishlist if already in flight
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of(saved));
        ContinuousOrchestrationService.AutopoiesisEvolutionResult secondRun = service.triggerPerpetualAutopoiesisEvolution(project, flowSnapshot);
        assertTrue(secondRun.evolutionTriggered());
        assertEquals("IN_PROGRESS", secondRun.status());
    }

    @Test
    void continuousOrchestrateUsesFixedDelayInsteadOfFixedRate() throws Exception {
        var method = ContinuousOrchestrationService.class.getMethod("continuousOrchestrate");
        var scheduled = method.getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
        assertNotNull(scheduled, "continuousOrchestrate must remain @Scheduled");
        assertFalse(scheduled.fixedDelayString().isBlank(),
                "D013: continuousOrchestrate must use fixedDelayString to guarantee a pause between ticks");
        assertTrue(scheduled.fixedRateString().isBlank(),
                "D013: fixedRateString causes 0ms back-to-back tick overlap and >100% CPU thrashing");
    }

    @Test
    void unchangedFailedRequirementsRespectRecalculationCooldownAndPreventHotLoop() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);
        PlannedWorkRecoveryService plannedWorkRecoveryService = mock(PlannedWorkRecoveryService.class);
        OperationalPolicyService operationalPolicyService = mock(OperationalPolicyService.class);
        com.eneik.production.services.toc.TocSubordinationLever subordinationLever =
                mock(com.eneik.production.services.toc.TocSubordinationLever.class);

        ProjectEntity project = project(UUID.randomUUID(), "knowledge-base-crie", ProjectStatus.active);
        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active)).thenReturn(List.of(project));
        when(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.stalled)).thenReturn(List.of());
        when(subordinationLever.subordinate(any(), any(), eq(true))).thenReturn(true);

        FlowCoreDto snapshotWithUnchangedFailures = mock(FlowCoreDto.class);
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);
        when(snapshotWithUnchangedFailures.snapshot()).thenReturn(spine);
        when(spine.currentState()).thenReturn("IN_PROGRESS");
        when(spine.counts()).thenReturn(counts);
        when(counts.queuedTasks()).thenReturn(4L);
        when(counts.reviewTasks()).thenReturn(0L);
        when(counts.doneTasks()).thenReturn(10L);
        when(counts.failedTasksRecoveryCanResume()).thenReturn(1L);
        when(counts.failedTasksTotal()).thenReturn(99L);
        when(counts.blockedTasks()).thenReturn(0L);
        when(counts.completeFeatures()).thenReturn(2);
        when(counts.totalFeatures()).thenReturn(10);

        when(operationalPolicyService.snapshot(project.getId())).thenReturn(snapshotWithUnchangedFailures);
        OperationalPolicyService.OperationalDecision allowedDecision =
                mock(OperationalPolicyService.OperationalDecision.class);
        when(allowedDecision.allowed()).thenReturn(true);
        when(allowedDecision.state()).thenReturn("IN_PROGRESS");
        when(allowedDecision.reason()).thenReturn("allowed");
        when(operationalPolicyService.authorize(eq(snapshotWithUnchangedFailures), any()))
                .thenReturn(allowedDecision);

        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository, projectFlowService, mock(AccountRepository.class),
                mock(JulesSessionRepository.class), mock(com.eneik.production.services.jules.JulesDispatchService.class),
                mock(WishlistRepository.class), mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class), mock(TaskRepository.class),
                new SystemProgressTracker(), mock(SystemSettingsService.class), plannedWorkRecoveryService,
                mock(BranchGarbageCollectorService.class), mock(GitHubPullRequestService.class),
                operationalPolicyService, mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                subordinationLever
        );

        // Tick 1: first observation runs recovery sweeps
        service.executeContinuousOrchestrate();
        // Tick 2 immediately after with identical failed=1/exhausted=99 signature: skipped due to cooldown
        service.executeContinuousOrchestrate();

        verify(plannedWorkRecoveryService, times(1)).resumeNextFrontier(project);
        verify(projectFlowService, times(1)).recoverBlockedWork(project.getId());

        // When failure state actually changes, cooldown immediately lifts and recovery runs again
        when(counts.failedTasksRecoveryCanResume()).thenReturn(2L);
        service.executeContinuousOrchestrate();
        verify(plannedWorkRecoveryService, times(2)).resumeNextFrontier(project);
        verify(projectFlowService, times(2)).recoverBlockedWork(project.getId());
    }

    @Test
    void mainCiRecoveryIgnoresDecompositionRefusedAndTerminalConvertedToTaskWishlists() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);

        ProjectEntity project = project(UUID.randomUUID(), "eneik-factory-v2", ProjectStatus.active);
        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                projectFlowService,
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        FlowCoreDto flowSnapshot = mock(FlowCoreDto.class);
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);
        when(flowSnapshot.snapshot()).thenReturn(spine);
        when(spine.currentState()).thenReturn("BLOCKED_BY_MAIN_CI");
        when(spine.counts()).thenReturn(counts);
        when(counts.mainCiStatus()).thenReturn("failure");
        when(spine.blockingReason()).thenReturn("MainCiTest=failure");

        // Case A: pending MAIN_CI_RECOVERY wishlist with decompositionRefused() == true must NOT block recovery
        WishlistEntity refusedPending = wishlist(project.getId(), WishlistStatus.pending);
        refusedPending.setSource(WishlistSource.self_falsification);
        refusedPending.setTocConstraintRef("MAIN_CI_RECOVERY");
        refusedPending.setCompileAttemptCeiling(3);
        refusedPending.setCompileAttempts(3);
        refusedPending.setLastCompileReachedAt(java.time.Instant.now());
        assertTrue(refusedPending.decompositionRefused());

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of());
        when(taskRepository.countByProjectIdAndStatus(project.getId(), TaskStatus.queued)).thenReturn(0L);
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of(refusedPending));

        ContinuousOrchestrationService.MainCiRecoveryResult afterRefused = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("TRIGGERED", afterRefused.status());
        verify(wishlistRepository, times(1)).save(any(WishlistEntity.class));

        // Case B: converted_to_task MAIN_CI_RECOVERY wishlist with only terminal (failed) task must NOT block recovery
        WishlistEntity deadConverted = wishlist(project.getId(), WishlistStatus.converted_to_task);
        deadConverted.setSource(WishlistSource.self_falsification);
        deadConverted.setTocConstraintRef("MAIN_CI_RECOVERY");
        TaskEntity failedTask = task(project, TaskStatus.failed);
        failedTask.setSourceWishlistId(deadConverted.getId());

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(failedTask));
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of(deadConverted));

        ContinuousOrchestrationService.MainCiRecoveryResult afterDeadConverted = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("TRIGGERED", afterDeadConverted.status());
        verify(wishlistRepository, times(2)).save(any(WishlistEntity.class));

        // Case C: converted_to_task MAIN_CI_RECOVERY wishlist WITH a live non-terminal task MUST block duplicate creation
        TaskEntity liveTask = task(project, TaskStatus.in_progress);
        liveTask.setSourceWishlistId(deadConverted.getId());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(liveTask));

        ContinuousOrchestrationService.MainCiRecoveryResult withLiveTask = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("IN_PROGRESS", withLiveTask.status());
        verify(wishlistRepository, times(2)).save(any(WishlistEntity.class));
    }

    @Test
    void perpetualAutopoiesisIgnoresDecompositionRefusedAndTerminalConvertedToTaskWishlists() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);

        ProjectEntity project = project(UUID.randomUUID(), "knowledge-base-crie", ProjectStatus.active);
        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                projectFlowService,
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                mock(GitHubPullRequestService.class),
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        WishlistEntity refusedPending = wishlist(project.getId(), WishlistStatus.pending);
        refusedPending.setSource(WishlistSource.self_falsification);
        refusedPending.setTocConstraintRef("PERPETUAL_AUTOPOIESIS");
        refusedPending.setCompileAttemptCeiling(3);
        refusedPending.setCompileAttempts(3);
        refusedPending.setLastCompileReachedAt(java.time.Instant.now());

        WishlistEntity deadConverted = wishlist(project.getId(), WishlistStatus.converted_to_task);
        deadConverted.setSource(WishlistSource.self_falsification);
        deadConverted.setTocConstraintRef("PERPETUAL_AUTOPOIESIS");
        TaskEntity failedTask = task(project, TaskStatus.failed);
        failedTask.setSourceWishlistId(deadConverted.getId());

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(failedTask));
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of(refusedPending, deadConverted));

        org.springframework.test.util.ReflectionTestUtils.setField(service, "perpetualAutopoiesisEnabled", true);
        ContinuousOrchestrationService.AutopoiesisEvolutionResult triggered =
                service.triggerPerpetualAutopoiesisEvolution(project, mock(FlowCoreDto.class));
        assertEquals("TRIGGERED", triggered.status());
        verify(wishlistRepository, times(1)).save(any(WishlistEntity.class));

        // With a live non-terminal task for converted_to_task, duplicate evolution must NOT be created
        TaskEntity liveTask = task(project, TaskStatus.claimed);
        liveTask.setSourceWishlistId(deadConverted.getId());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(liveTask));

        ContinuousOrchestrationService.AutopoiesisEvolutionResult blocked =
                service.triggerPerpetualAutopoiesisEvolution(project, mock(FlowCoreDto.class));
        assertEquals("IN_PROGRESS", blocked.status());
        verify(wishlistRepository, times(1)).save(any(WishlistEntity.class));
    }

    @Test
    void mainCiRecoveryDeduplicatesClaimedAndPendingReviewTasksWithProductTitles() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);
        GitHubPullRequestService gitHubPullRequestService = mock(GitHubPullRequestService.class);

        ProjectEntity project = project(UUID.randomUUID(), "eneik-factory-v2", ProjectStatus.active);
        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                projectFlowService,
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                gitHubPullRequestService,
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        FlowCoreDto flowSnapshot = mock(FlowCoreDto.class);
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);
        when(flowSnapshot.snapshot()).thenReturn(spine);
        when(spine.currentState()).thenReturn("BLOCKED_BY_MAIN_CI");
        when(spine.counts()).thenReturn(counts);
        when(counts.mainCiStatus()).thenReturn("failure");
        when(spine.blockingReason()).thenReturn("MainCiTest=failure");

        // Case A: claimed task with a product title, linked via sourceWishlistId to a MAIN_CI_RECOVERY wishlist
        WishlistEntity recoveryWishlist = wishlist(project.getId(), WishlistStatus.converted_to_task);
        recoveryWishlist.setSource(WishlistSource.self_falsification);
        recoveryWishlist.setTocConstraintRef("MAIN_CI_RECOVERY");
        TaskEntity claimedTask = task(project, TaskStatus.claimed);
        claimedTask.setTitle("Repair existing unit tests in TelemetryService");
        claimedTask.setSourceWishlistId(recoveryWishlist.getId());

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(claimedTask));
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of(recoveryWishlist));

        ContinuousOrchestrationService.MainCiRecoveryResult claimedResult = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("IN_PROGRESS", claimedResult.status());
        assertEquals(claimedTask.getId(), claimedResult.recoveryTaskId());
        verify(wishlistRepository, never()).save(any(WishlistEntity.class));

        // Case B: pending_review task with a product title, linked via payload.toc_constraint_ref = MAIN_CI_RECOVERY
        TaskEntity pendingReviewTask = task(project, TaskStatus.pending_review);
        pendingReviewTask.setTitle("Fix failing Maven Surefire assertions");
        com.fasterxml.jackson.databind.node.ObjectNode payload = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        payload.put("toc_constraint_ref", "MAIN_CI_RECOVERY");
        pendingReviewTask.setPayload(payload);

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(pendingReviewTask));
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of());

        ContinuousOrchestrationService.MainCiRecoveryResult pendingReviewResult = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("IN_PROGRESS", pendingReviewResult.status());
        assertEquals(pendingReviewTask.getId(), pendingReviewResult.recoveryTaskId());
        verify(wishlistRepository, never()).save(any(WishlistEntity.class));
    }

    @Test
    void mainCiRecoveryDoesNotCreateDuplicateWhenRecoveryPrIsOpen() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);
        GitHubPullRequestService gitHubPullRequestService = mock(GitHubPullRequestService.class);

        ProjectEntity project = project(UUID.randomUUID(), "eneik-factory-v2", ProjectStatus.active);
        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                projectFlowService,
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                gitHubPullRequestService,
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        FlowCoreDto flowSnapshot = mock(FlowCoreDto.class);
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);
        when(flowSnapshot.snapshot()).thenReturn(spine);
        when(spine.currentState()).thenReturn("BLOCKED_BY_MAIN_CI");
        when(spine.counts()).thenReturn(counts);
        when(counts.mainCiStatus()).thenReturn("failure");
        when(spine.blockingReason()).thenReturn("MainCiTest=failure");

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of());
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of());
        when(gitHubPullRequestService.fetchOpenPullRequests(project)).thenReturn(List.of(
                new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/eneikdru/eneik-factory-v2/pull/1240",
                        1240,
                        "MAIN_CI_RECOVERY: fix failing tests",
                        "worker/1240",
                        "eneik-bot",
                        false,
                        "main",
                        false,
                        java.time.Instant.now()
                )
        ));

        ContinuousOrchestrationService.MainCiRecoveryResult result = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("IN_PROGRESS", result.status());
        verify(wishlistRepository, never()).save(any(WishlistEntity.class));
    }

    @Test
    void mainCiRecoveryIncludesDeterministicFlywayCollisionBriefWhenPresent() {
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        ProjectFlowService projectFlowService = mock(ProjectFlowService.class);
        GitHubPullRequestService gitHubPullRequestService = mock(GitHubPullRequestService.class);

        ProjectEntity project = project(UUID.randomUUID(), "eneik-factory-v2", ProjectStatus.active);
        ContinuousOrchestrationService service = new ContinuousOrchestrationService(
                projectRepository,
                projectFlowService,
                mock(AccountRepository.class),
                mock(JulesSessionRepository.class),
                mock(com.eneik.production.services.jules.JulesDispatchService.class),
                wishlistRepository,
                mock(TechnicalLeadCompiler.class),
                mock(MLPredictionServiceClient.class),
                taskRepository,
                new SystemProgressTracker(),
                mock(SystemSettingsService.class),
                mock(PlannedWorkRecoveryService.class),
                mock(BranchGarbageCollectorService.class),
                gitHubPullRequestService,
                mock(OperationalPolicyService.class),
                mock(com.eneik.production.services.accounts.AccountHealthService.class),
                mock(com.eneik.production.services.runtime.ProductLaunchabilityService.class),
                mock(com.eneik.production.services.runtime.ClientRuntimeObservabilityService.class),
                mock(com.eneik.production.services.judgment.DeliveredWorkJudgmentService.class),
                mock(com.eneik.production.services.toc.TocSubordinationLever.class)
        );

        FlowCoreDto flowSnapshot = mock(FlowCoreDto.class);
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);
        when(flowSnapshot.snapshot()).thenReturn(spine);
        when(spine.currentState()).thenReturn("BLOCKED_BY_MAIN_CI");
        when(spine.counts()).thenReturn(counts);
        when(counts.mainCiStatus()).thenReturn("failure");
        when(spine.blockingReason()).thenReturn("FlywayValidateException: Found more than one migration with version 20261129223435304");

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of());
        when(wishlistRepository.findByProjectIdAndSourceAndStatusIn(eq(project.getId()), eq(WishlistSource.self_falsification), any()))
                .thenReturn(List.of());
        when(gitHubPullRequestService.fetchOpenPullRequests(project)).thenReturn(List.of());
        when(gitHubPullRequestService.buildFlywayCollisionBrief(project, "main")).thenReturn(
                java.util.Optional.of(new GitHubPullRequestService.FlywayCollisionBrief(List.of(
                        new GitHubPullRequestService.FlywayCollisionGroup(
                                "V20261129223435304",
                                List.of(
                                        new GitHubPullRequestService.FlywayCollisionFile(
                                                "V20261129223435304__dispatch.sql",
                                                List.of("dispatch_attempt"),
                                                List.of("src/test/java/com/eneik/SchemaContractTest.java")
                                        ),
                                        new GitHubPullRequestService.FlywayCollisionFile(
                                                "V20261129223435304__ab_run.sql",
                                                List.of("ab_run"),
                                                List.of()
                                        )
                                )
                        )
                )))
        );

        ContinuousOrchestrationService.MainCiRecoveryResult result = service.recoverFailingMainCi(project, flowSnapshot);
        assertEquals("TRIGGERED", result.status());

        ArgumentCaptor<WishlistEntity> wishlistCaptor = ArgumentCaptor.forClass(WishlistEntity.class);
        verify(wishlistRepository).save(wishlistCaptor.capture());
        WishlistEntity saved = wishlistCaptor.getValue();
        assertTrue(saved.getContent().contains("DETERMINISTIC FLYWAY COLLISION BRIEF"));
        assertTrue(saved.getContent().contains("V20261129223435304__dispatch.sql"));
        assertTrue(saved.getContent().contains("dispatch_attempt"));
        assertTrue(saved.getContent().contains("src/test/java/com/eneik/SchemaContractTest.java"));
        assertTrue(saved.getContent().contains("STRICTLY FORBIDDEN"));
        assertTrue(saved.getAcceptanceCriteria().contains("without renaming to new versions"));
        assertTrue(saved.getDod().contains("duplicate tables removed"));
    }

    private ProjectEntity project(UUID id, String name, ProjectStatus status) {
        ProjectEntity project = new ProjectEntity();
        project.setId(id);
        project.setName(name);
        project.setStatus(status);
        return project;
    }

    private TaskEntity task(ProjectEntity project, TaskStatus status) {
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setProject(project);
        task.setStatus(status);
        task.setTargetContext(com.eneik.production.models.persistence.TargetContext.PRODUCT_CODEBASE);
        return task;
    }

    private WishlistEntity wishlist(UUID projectId, WishlistStatus status) {
        WishlistEntity wishlist = new WishlistEntity();
        wishlist.setId(UUID.randomUUID());
        wishlist.setProjectId(projectId);
        wishlist.setStatus(status);
        return wishlist;
    }
}
