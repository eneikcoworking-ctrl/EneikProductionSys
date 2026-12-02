package com.eneik.production.services.worker;

import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.ClaimService;
import com.eneik.production.services.monitor.SystemProgressTracker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Popperian falsification tests for {@link SovereignPrAcceptanceService}:
 * verifies honest PR acceptance, total elimination of /pull/mock- simulacra,
 * idempotent 5-minute lease concurrency guard, lease release on failure,
 * and zero dependency on legacy JulesApiClient.
 */
class SovereignPrAcceptanceServiceTest {

    private JulesSessionRepository sessionRepository;
    private TaskRepository taskRepository;
    private ClaimService claimService;
    private SystemProgressTracker progressTracker;
    private SovereignPrAcceptanceService acceptanceService;

    @BeforeEach
    void setUp() {
        sessionRepository = mock(JulesSessionRepository.class);
        taskRepository = mock(TaskRepository.class);
        claimService = mock(ClaimService.class);
        progressTracker = mock(SystemProgressTracker.class);

        when(sessionRepository.claimPrOpenedWorkflow(any(UUID.class), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(sessionRepository.save(any(JulesSessionEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(taskRepository.save(any(TaskEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        acceptanceService = new SovereignPrAcceptanceService(
                sessionRepository, taskRepository, claimService, progressTracker);
    }

    @Test
    @DisplayName("Valid prUrl + qualityGatePassed=true transitions task to pending_review without duplication")
    void validPrUrlAndQualityGatePassedTransitionsTaskToPendingReview() {
        TaskEntity task = createClaimedTask(true);
        JulesSessionEntity session = createSession(task.getId(), "https://github.com/owner/repo/pull/77");

        when(taskRepository.findById(task.getId())).thenReturn(Optional.of(task));
        when(claimService.hasActiveClaim(task.getId())).thenReturn(true);

        acceptanceService.acceptPrOpened(session, tid -> fail("requeue must not be called"),
                (t, s, url) -> fail("chaotic callback must not be called for non-chaotic task"));

        assertEquals(TaskStatus.pending_review, task.getStatus());
        verify(progressTracker, times(1)).recordProgress();
        verify(claimService, times(1)).complete(task.getId());
        verify(taskRepository, times(1)).save(task);
        verify(claimService, never()).releaseClaimToQueue(any(), any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t\n"})
    @DisplayName("Null or blank prUrl never fabricates /pull/mock-, marks pr_creation_failed and releases claim to queue")
    void missingOrBlankPrUrlMarksPrCreationFailedAndReleasesClaimWithoutMockUrl(String blankPrUrl) {
        TaskEntity task = createClaimedTask(true);
        task.setCynefinDomain("chaotic");
        JulesSessionEntity session = createSession(task.getId(), blankPrUrl);

        when(taskRepository.findById(task.getId())).thenReturn(Optional.of(task));
        AtomicBoolean chaoticCalled = new AtomicBoolean(false);

        acceptanceService.acceptPrOpened(
                session,
                tid -> fail("requeueUnverifiedTask must not be called for missing prUrl"),
                (t, s, url) -> chaoticCalled.set(true));

        assertEquals("pr_creation_failed", session.getStatus());
        assertNotNull(session.getClosedAt());
        assertNotNull(session.getUpdatedAt());
        assertNotNull(session.getClosureReason());
        assertTrue(session.getPrUrl() == null || !session.getPrUrl().contains("/pull/mock-"),
                "Must never synthesize /pull/mock- URL");
        assertEquals(TaskStatus.claimed, task.getStatus(), "Task must not advance to pending_review");
        assertFalse(chaoticCalled.get(), "Chaotic review callback must never be invoked without a real PR URL");
        verify(sessionRepository).save(session);
        verify(claimService).releaseClaimToQueue(eq(task.getId()), contains("D010"));
        verify(claimService, never()).complete(any());
        verify(progressTracker, never()).recordProgress();
        verify(taskRepository, never()).save(any());
    }

    @Test
    @DisplayName("Concurrent invocation when claimPrOpenedWorkflow returns 0 is a strict no-op")
    void concurrentInvocationIsStrictNoOpWhenLeaseAlreadyHeld() {
        UUID sessionId = UUID.randomUUID();
        JulesSessionEntity session = createSession(UUID.randomUUID(), "https://github.com/owner/repo/pull/88");
        session.setId(sessionId);

        when(sessionRepository.claimPrOpenedWorkflow(eq(sessionId), any(Instant.class), any(Instant.class)))
                .thenReturn(0);

        acceptanceService.acceptPrOpened(session, tid -> fail("must not run"), (t, s, u) -> fail("must not run"));

        verifyNoInteractions(taskRepository, claimService, progressTracker);
        verify(sessionRepository, never()).releasePrOpenedWorkflowClaim(any());
    }

    @Test
    @DisplayName("RuntimeException during claimed workflow releases the pr_opened lease")
    void runtimeExceptionReleasesPrOpenedWorkflowLease() {
        UUID sessionId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        JulesSessionEntity session = createSession(taskId, "https://github.com/owner/repo/pull/99");
        session.setId(sessionId);

        when(taskRepository.findById(taskId)).thenThrow(new IllegalStateException("simulated DB outage"));

        assertThrows(IllegalStateException.class,
                () -> acceptanceService.acceptPrOpened(session, null, null));

        verify(sessionRepository, times(1)).releasePrOpenedWorkflowClaim(sessionId);
    }

    @Test
    @DisplayName("Unverified task (qualityGatePassed=false) fails session and invokes requeue callback without pending_review")
    void unverifiedTaskFailsSessionAndRequeuesWithoutPendingReview() {
        TaskEntity task = createClaimedTask(false);
        JulesSessionEntity session = createSession(task.getId(), "https://github.com/owner/repo/pull/105");

        when(taskRepository.findById(task.getId())).thenReturn(Optional.of(task));
        when(claimService.hasActiveClaim(task.getId())).thenReturn(true);
        AtomicReference<UUID> requeuedTaskId = new AtomicReference<>();

        acceptanceService.acceptPrOpened(session, requeuedTaskId::set, (t, s, u) -> fail("must not review"));

        assertEquals("failed", session.getStatus());
        assertEquals(task.getId(), requeuedTaskId.get());
        assertEquals(TaskStatus.claimed, task.getStatus());
        verify(sessionRepository).save(session);
        verify(taskRepository, never()).save(any());
    }

    @Test
    @DisplayName("P0-A: pr_opened with severeTestPassed=true promotes qualityGatePassed=true and transitions queued/claimed task to pending_review without failing session")
    void severeTestPassedPromotesQualityGateAndTransitionsToPendingReview() {
        TaskEntity task = createClaimedTask(false);
        JulesSessionEntity session = createSession(task.getId(), "https://github.com/owner/repo/pull/1236");
        session.setSevereTestPassed(Boolean.TRUE);

        when(taskRepository.findById(task.getId())).thenReturn(Optional.of(task));
        when(claimService.hasActiveClaim(task.getId())).thenReturn(true);
        // Simulate ClaimService.complete -> GateOrchestrator failing metadata/QA gate and reverting task to queued
        doAnswer(inv -> {
            task.setQualityGatePassed(false);
            task.setStatus(TaskStatus.queued);
            return null;
        }).when(claimService).complete(task.getId());

        acceptanceService.acceptPrOpened(
                session,
                tid -> fail("requeueUnverifiedTask must not be called when severeTestPassed=true"),
                (t, s, u) -> fail("chaotic callback must not be called for non-chaotic task"));

        assertTrue(task.isQualityGatePassed(), "qualityGatePassed must be promoted to true after Popper Severe Test PASSED");
        assertEquals(TaskStatus.pending_review, task.getStatus(), "Task must advance to pending_review instead of staying queued");
        assertEquals("pr_opened", session.getStatus(), "Session must not be marked failed when severeTestPassed=true");
        verify(taskRepository, atLeastOnce()).save(task);
        verify(sessionRepository, never()).save(argThat(s -> "failed".equals(s.getStatus())));
    }

    @Test
    @DisplayName("Chaotic domain with valid prUrl invokes immediate review callback with real URL")
    void chaoticDomainInvokesImmediateReviewCallbackWithRealUrl() {
        TaskEntity task = createClaimedTask(true);
        task.setCynefinDomain("chaotic");
        String realUrl = "https://github.com/owner/repo/pull/112";
        JulesSessionEntity session = createSession(task.getId(), realUrl);

        when(taskRepository.findById(task.getId())).thenReturn(Optional.of(task));
        when(claimService.hasActiveClaim(task.getId())).thenReturn(true);
        AtomicReference<String> reviewedUrl = new AtomicReference<>();

        acceptanceService.acceptPrOpened(session, null, (t, s, url) -> reviewedUrl.set(url));

        assertEquals(realUrl, reviewedUrl.get());
        verify(taskRepository, never()).save(any());
    }

    @Test
    @DisplayName("SovereignPrAcceptanceService has zero architectural dependencies on JulesApiClient or JulesDispatchService")
    void hasZeroDependenciesOnLegacyJulesApiClientOrDispatchService() {
        for (Field field : SovereignPrAcceptanceService.class.getDeclaredFields()) {
            String typeName = field.getType().getName();
            assertFalse(typeName.contains("JulesApiClient"), "Must not depend on JulesApiClient: " + typeName);
            assertFalse(typeName.contains("JulesDispatchService"), "Must not depend on JulesDispatchService: " + typeName);
        }
        for (Constructor<?> ctor : SovereignPrAcceptanceService.class.getDeclaredConstructors()) {
            for (Class<?> paramType : ctor.getParameterTypes()) {
                String typeName = paramType.getName();
                assertFalse(typeName.contains("JulesApiClient"), "Constructor must not take JulesApiClient");
                assertFalse(typeName.contains("JulesDispatchService"), "Constructor must not take JulesDispatchService");
            }
        }
    }

    private TaskEntity createClaimedTask(boolean qualityGatePassed) {
        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setRepositoryName("owner/repo");

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setProject(project);
        task.setStatus(TaskStatus.claimed);
        task.setQualityGatePassed(qualityGatePassed);
        return task;
    }

    private JulesSessionEntity createSession(UUID taskId, String prUrl) {
        JulesSessionEntity session = new JulesSessionEntity();
        session.setId(UUID.randomUUID());
        session.setTaskId(taskId);
        session.setStatus("pr_opened");
        session.setPrUrl(prUrl);
        return session;
    }
}
