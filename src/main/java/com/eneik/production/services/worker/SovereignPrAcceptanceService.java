package com.eneik.production.services.worker;

import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.ClaimService;
import com.eneik.production.services.monitor.SystemProgressTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Sovereign PR acceptance coordinator (zero dependency on legacy JulesApiClient).
 * Owns the bounded 5-minute idempotent lease for pr_opened handling and honest implementer PR acceptance
 * without synthetic /pull/mock- URLs.
 */
@Service
public class SovereignPrAcceptanceService {
    private static final Logger log = LoggerFactory.getLogger(SovereignPrAcceptanceService.class);
    static final long LEASE_DURATION_SECONDS = 300L;
    static final String MISSING_PR_URL_REASON =
            "Missing PR URL on pr_opened acceptance (D010: synthetic mock PR URL forbidden)";

    @FunctionalInterface
    public interface ChaoticReviewCallback {
        void review(TaskEntity task, JulesSessionEntity session, String prUrl);
    }

    private final JulesSessionRepository julesSessionRepository;
    private final TaskRepository taskRepository;
    private final ClaimService claimService;
    private final SystemProgressTracker systemProgressTracker;
    private final SovereignPrAcceptanceService self;

    @Autowired
    public SovereignPrAcceptanceService(
            JulesSessionRepository julesSessionRepository,
            TaskRepository taskRepository,
            ClaimService claimService,
            SystemProgressTracker systemProgressTracker,
            @Lazy SovereignPrAcceptanceService self) {
        this.julesSessionRepository = julesSessionRepository;
        this.taskRepository = taskRepository;
        this.claimService = claimService;
        this.systemProgressTracker = systemProgressTracker;
        this.self = self;
    }

    public SovereignPrAcceptanceService(
            JulesSessionRepository julesSessionRepository,
            TaskRepository taskRepository,
            ClaimService claimService,
            SystemProgressTracker systemProgressTracker) {
        this(julesSessionRepository, taskRepository, claimService, systemProgressTracker, null);
    }

    private SovereignPrAcceptanceService targetProxy() {
        return self != null ? self : this;
    }

    @Transactional
    public int claimPrOpenedWorkflow(UUID sessionId) {
        Instant now = Instant.now();
        Instant staleThreshold = now.minusSeconds(LEASE_DURATION_SECONDS);
        return julesSessionRepository.claimPrOpenedWorkflow(sessionId, now, staleThreshold);
    }

    @Transactional
    public void releasePrOpenedWorkflowClaim(UUID sessionId) {
        julesSessionRepository.releasePrOpenedWorkflowClaim(sessionId);
    }

    /**
     * Acquires the 5-minute bounded mutual-exclusion lease for a pr_opened session, executes {@code claimedAction},
     * releases the lease on {@link RuntimeException}, and releases the lease after normal exit if the task remained
     * {@link TaskStatus#claimed} while the session remained {@code pr_opened}.
     */
    public void executeWithLease(JulesSessionEntity session, Consumer<JulesSessionEntity> claimedAction) {
        if (session == null || session.getId() == null) {
            return;
        }
        if (targetProxy().claimPrOpenedWorkflow(session.getId()) == 0) {
            log.info("SovereignPrAcceptanceService: session {} pr_opened completion is already claimed by a concurrent "
                    + "invocation; skipping duplicate work", session.getId());
            return;
        }
        boolean normalExit = false;
        try {
            claimedAction.accept(session);
            normalExit = true;
        } catch (RuntimeException e) {
            targetProxy().releasePrOpenedWorkflowClaim(session.getId());
            throw e;
        } finally {
            if (normalExit && session.getTaskId() != null) {
                taskRepository.findById(session.getTaskId()).ifPresent(t -> {
                    if (t.getStatus() == TaskStatus.claimed) {
                        julesSessionRepository.findById(session.getId()).ifPresent(s -> {
                            if ("pr_opened".equals(s.getStatus())) {
                                targetProxy().releasePrOpenedWorkflowClaim(s.getId());
                            }
                        });
                    }
                });
            }
        }
    }

    /**
     * Standalone entry point for accepting a sovereign worker PR without going through legacy JulesDispatchService.
     */
    public void acceptPrOpened(
            JulesSessionEntity session,
            Consumer<UUID> requeueUnverifiedTaskCallback,
            ChaoticReviewCallback chaoticReviewCallback) {
        executeWithLease(session, claimedSession -> {
            UUID taskId = claimedSession.getTaskId();
            if (taskId == null) {
                return;
            }
            TaskEntity task = taskRepository.findById(taskId).orElse(null);
            if (task == null) {
                return;
            }
            if (task.getStatus() == TaskStatus.claimed) {
                acceptImplementerPr(claimedSession, task, requeueUnverifiedTaskCallback, chaoticReviewCallback);
            } else if (task.getStatus() == TaskStatus.review) {
                completeReviewerPhase(claimedSession, task);
            }
        });
    }

    /**
     * Accepts an implementer PR for a claimed task.
     * Refuses to fabricate /pull/mock-&lt;taskId&gt; URLs when {@code session.getPrUrl()} is null/blank:
     * transitions the session to {@code pr_creation_failed} and releases the claim back to queue.
     */
    public void acceptImplementerPr(
            JulesSessionEntity session,
            TaskEntity task,
            Consumer<UUID> requeueUnverifiedTaskCallback,
            ChaoticReviewCallback chaoticReviewCallback) {
        UUID taskId = task.getId();
        String prUrl = session.getPrUrl();
        if (prUrl == null || prUrl.isBlank()) {
            Instant now = Instant.now();
            log.warn("Sovereign PR acceptance rejected for session {} (task {}): prUrl is null/blank; "
                    + "marking pr_creation_failed and releasing claim to queue", session.getId(), taskId);
            session.setStatus("pr_creation_failed");
            session.setClosedAt(now);
            session.setUpdatedAt(now);
            session.setClosureReason(MISSING_PR_URL_REASON);
            julesSessionRepository.save(session);
            claimService.releaseClaimToQueue(taskId, MISSING_PR_URL_REASON);
            return;
        }

        log.info("Sovereign session {} transitioned to pr_opened. Completing implementer phase for task {}.",
                session.getId(), taskId);
        systemProgressTracker.recordProgress();
        if (claimService.hasActiveClaim(taskId)) {
            claimService.complete(taskId);
        } else {
            log.info("No active implementer claim for task {}; continuing PR review workflow", taskId);
        }

        TaskEntity refreshedTask = taskRepository.findById(taskId).orElse(task);
        if (!refreshedTask.isQualityGatePassed() && Boolean.TRUE.equals(session.getSevereTestPassed())) {
            log.info("Task {} (session {}) passed Popper Severe Test with real PR {}; promoting qualityGatePassed=true.",
                    refreshedTask.getId(), session.getId(), prUrl);
            refreshedTask.setQualityGatePassed(true);
            refreshedTask = taskRepository.save(refreshedTask);
        }
        if (!refreshedTask.isQualityGatePassed()) {
            if (!"failed".equals(session.getStatus())) {
                session.setStatus("failed");
                julesSessionRepository.save(session);
            }
            if (refreshedTask.getStatus() == TaskStatus.claimed) {
                if (requeueUnverifiedTaskCallback != null) {
                    requeueUnverifiedTaskCallback.accept(refreshedTask.getId());
                }
            } else {
                log.warn("Task {} did not pass the quality gate (status={}); skipping pending_review.",
                        refreshedTask.getId(), refreshedTask.getStatus());
            }
            return;
        }

        if ("chaotic".equalsIgnoreCase(refreshedTask.getCynefinDomain())) {
            if (chaoticReviewCallback != null) {
                chaoticReviewCallback.review(refreshedTask, session, prUrl);
            } else if (!refreshedTask.isTerminal()) {
                refreshedTask.setStatus(TaskStatus.pending_review);
                taskRepository.save(refreshedTask);
            }
        } else if (!refreshedTask.isTerminal()) {
            refreshedTask.setStatus(TaskStatus.pending_review);
            taskRepository.save(refreshedTask);
            log.info("Task {} implementer PR opened; deferred to batched review (next tick).", refreshedTask.getId());
        } else {
            log.warn("Task {} implementer PR opened but task is already terminal ({}); skipping pending_review",
                    refreshedTask.getId(), refreshedTask.getStatus());
        }
    }

    public void completeReviewerPhase(JulesSessionEntity session, TaskEntity task) {
        UUID taskId = task.getId();
        log.info("Reviewer session {} transitioned to pr_opened. Completing reviewer phase for task {}.",
                session.getId(), taskId);
        if (claimService.hasActiveClaim(taskId)) {
            claimService.complete(taskId);
            log.info("Task {} marked as review completed", taskId);
        } else {
            log.info("No active reviewer claim for task {}; leaving task status unchanged", taskId);
        }
    }
}
