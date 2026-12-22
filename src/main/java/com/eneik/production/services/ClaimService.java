package com.eneik.production.services;

import com.eneik.production.dto.ClaimDto;
import com.eneik.production.models.persistence.*;
import com.eneik.production.kaizen.model.DefectJournalEntity;
import com.eneik.production.kaizen.repository.DefectJournalRepository;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.ClaimRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.PrReviewRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.gate.GateOrchestrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Service for managing task claims and enforcing business rules.
 */
@Service
public class ClaimService {
    private static final Logger log = LoggerFactory.getLogger(ClaimService.class);

    private static final Duration LEASE_TTL = Duration.ofHours(1);

    /**
     * Claims made outside JulesDispatchService (claim()/claimForProject()/claimSpecificTask()) never get a
     * JulesSessionEntity, so the self-healing pass below must not treat "no session yet" as "stuck" until a
     * claim has had a fair chance to either produce a session or be worked without one.
     */
    private static final Duration SELF_HEALING_GRACE_PERIOD = Duration.ofMinutes(5);

    private final ClaimRepository claimRepository;
    private final TaskRepository taskRepository;
    private final AccountRepository accountRepository;
    private final JulesSessionRepository julesSessionRepository;
    private final GateOrchestrator gateOrchestrator;
    private final com.eneik.production.services.ClientDeliverableReadinessService readinessService;
    private final PrReviewRepository prReviewRepository;
    private final DefectJournalRepository defectJournalRepository;
    private final String configuredApiKey;
    private final java.util.concurrent.atomic.AtomicLong pullClaimsCount = new java.util.concurrent.atomic.AtomicLong(0);
    private final java.util.concurrent.ConcurrentHashMap<UUID, Instant> taskBackoffUntil = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Instant runtimeBootInstant = Instant.now();

    public static final String PAYLOAD_DISPATCH_BACKOFF_UNTIL = "dispatch_backoff_until";
    public static final String PAYLOAD_DISPATCH_BACKOFF_CATEGORY = "dispatch_backoff_category";
    public static final String PAYLOAD_DISPATCH_BACKOFF_SET_AT = "dispatch_backoff_set_at";

    public enum DispatchFailureCategory {
        INFRASTRUCTURE_MIRROR_WORKTREE,
        QUOTA_RATE_LIMIT,
        WORKER_EXECUTION_FAILURE
    }

    public Instant getRuntimeBootInstant() {
        return runtimeBootInstant;
    }

    void setRuntimeBootInstantForTesting(Instant runtimeBootInstant) {
        this.runtimeBootInstant = runtimeBootInstant != null ? runtimeBootInstant : Instant.now();
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.eneik.production.services.accounts.AccountHealthService accountHealthService;

    public void setAccountHealthService(com.eneik.production.services.accounts.AccountHealthService accountHealthService) {
        this.accountHealthService = accountHealthService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService;

    public void setGitHubPullRequestService(com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService) {
        this.gitHubPullRequestService = gitHubPullRequestService;
    }

    private void closeTaskOpenPullRequests(TaskEntity task, String reason) {
        if (gitHubPullRequestService == null || task == null || task.getId() == null || task.getProject() == null) {
            return;
        }
        try {
            List<JulesSessionEntity> sessions = julesSessionRepository != null
                    ? julesSessionRepository.findByTaskId(task.getId())
                    : List.of();
            String msg = (reason != null && !reason.isBlank())
                    ? reason
                    : "Closed automatically: task " + task.getId() + " transitioned to " + task.getStatus();
            gitHubPullRequestService.closeOpenPullRequestsForTask(task.getProject(), task, sessions, msg);
        } catch (Exception e) {
            log.warn("ClaimService: failed to close open PRs for task {}: {}", task.getId(), e.getMessage());
        }
    }

    public enum ReviewAdmissionDecision {
        ADMIT("Review artifact present or role does not require code"),
        DEFER("Session is active but review artifact has not landed yet"),
        REJECT("Implementer session is terminal (or absent) without producing a review artifact");

        private final String reason;

        ReviewAdmissionDecision(String reason) {
            this.reason = reason;
        }

        public String getReason() {
            return reason;
        }
    }

    /**
     * Pure Belnap 4-valued review admission decision evaluator (NUEL_BELNAP_03_TRUTH_STATUS_TABLE,
     * NUEL_BELNAP_05_LAMBDA_CORE_REDUCTION).
     *
     * <p>Law 16: review(&tau;) &rArr; &exist; r: review artifact belonging to &tau;.
     */
    public static ReviewAdmissionDecision evaluateReviewAdmission(
            boolean requiresCode,
            boolean hasReviewArtifact,
            boolean hasLiveSession) {
        if (!requiresCode) {
            return ReviewAdmissionDecision.ADMIT;
        }
        if (hasReviewArtifact) {
            return ReviewAdmissionDecision.ADMIT;
        }
        if (hasLiveSession) {
            return ReviewAdmissionDecision.DEFER;
        }
        return ReviewAdmissionDecision.REJECT;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ClaimService(ClaimRepository claimRepository,
                        TaskRepository taskRepository,
                        AccountRepository accountRepository,
                        JulesSessionRepository julesSessionRepository,
                        GateOrchestrator gateOrchestrator,
                        com.eneik.production.services.ClientDeliverableReadinessService readinessService,
                        @org.springframework.beans.factory.annotation.Autowired(required = false) PrReviewRepository prReviewRepository,
                        @org.springframework.beans.factory.annotation.Autowired(required = false) DefectJournalRepository defectJournalRepository,
                        @org.springframework.beans.factory.annotation.Value("${eneik.security.api-key:}") String configuredApiKey) {
        this.claimRepository = claimRepository;
        this.taskRepository = taskRepository;
        this.accountRepository = accountRepository;
        this.julesSessionRepository = julesSessionRepository;
        this.gateOrchestrator = gateOrchestrator;
        this.readinessService = readinessService;
        this.prReviewRepository = prReviewRepository;
        this.defectJournalRepository = defectJournalRepository;
        this.configuredApiKey = configuredApiKey != null ? configuredApiKey.trim() : "";
    }

    public ClaimService(ClaimRepository claimRepository,
                        TaskRepository taskRepository,
                        AccountRepository accountRepository,
                        JulesSessionRepository julesSessionRepository,
                        GateOrchestrator gateOrchestrator,
                        com.eneik.production.services.ClientDeliverableReadinessService readinessService,
                        PrReviewRepository prReviewRepository,
                        DefectJournalRepository defectJournalRepository) {
        this(claimRepository, taskRepository, accountRepository, julesSessionRepository,
                gateOrchestrator, readinessService, prReviewRepository, defectJournalRepository, "");
    }

    public ClaimService(ClaimRepository claimRepository,
                        TaskRepository taskRepository,
                        AccountRepository accountRepository,
                        JulesSessionRepository julesSessionRepository,
                        GateOrchestrator gateOrchestrator,
                        com.eneik.production.services.ClientDeliverableReadinessService readinessService,
                        PrReviewRepository prReviewRepository) {
        this(claimRepository, taskRepository, accountRepository, julesSessionRepository, gateOrchestrator, readinessService, prReviewRepository, null, "");
    }

    public ClaimService(ClaimRepository claimRepository,
                        TaskRepository taskRepository,
                        AccountRepository accountRepository,
                        JulesSessionRepository julesSessionRepository,
                        GateOrchestrator gateOrchestrator,
                        com.eneik.production.services.ClientDeliverableReadinessService readinessService) {
        this(claimRepository, taskRepository, accountRepository, julesSessionRepository, gateOrchestrator, readinessService, null, null, "");
    }

    public long getPullClaimsCount() {
        return pullClaimsCount.get();
    }

    public long getTakenClaimsCount() {
        return pullClaimsCount.get();
    }

    public void resetPullClaimsCountForTesting() {
        pullClaimsCount.set(0);
    }

    /**
     * Subject verification for task claim operations (RONALD_DVORKIN_02_RIGHTS_DUTIES_MATRIX / D006).
     * The claiming account must exist, be enabled, not decommissioned, and not blocked.
     */
    public void validateClaimSubject(AccountEntity account) {
        if (account.getStatus() == AccountStatus.decommissioned) {
            throw new IllegalStateException("Account " + account.getId() + " is decommissioned; cannot exercise claim right");
        }
        if (!account.isEnabled()) {
            throw new IllegalStateException("Account " + account.getId() + " is disabled; cannot exercise claim right");
        }
        if (account.getStatus() == AccountStatus.api_blocked) {
            throw new IllegalStateException("Account " + account.getId() + " is api_blocked; cannot exercise claim right");
        }
        if (account.getStatus() == AccountStatus.daily_limited) {
            throw new IllegalStateException("Account " + account.getId() + " is daily_limited; cannot exercise claim right");
        }
    }

    /**
     * Deontic authorization validation for claim endpoints (RONALD_DVORKIN_02_RIGHTS_DUTIES_MATRIX / D006).
     * Validates that the request credentials match the claiming account's API key or the master factory API key.
     */
    public void validateClaimantAuthorization(UUID accountId, String accountKey, String apiKey, String authHeader) {
        AccountEntity account = accountRepository.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("Account not found: " + accountId));

        validateClaimSubject(account);

        String suppliedToken = null;
        if (accountKey != null && !accountKey.isBlank()) {
            suppliedToken = accountKey.trim();
        } else if (apiKey != null && !apiKey.isBlank()) {
            suppliedToken = apiKey.trim();
        } else if (authHeader != null && !authHeader.isBlank()) {
            String trimmed = authHeader.trim();
            if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
                suppliedToken = trimmed.substring(7).trim();
            } else {
                suppliedToken = trimmed;
            }
        }

        String accountApiKey = account.getApiKey();
        boolean accountHasKey = accountApiKey != null && !accountApiKey.isBlank();
        boolean masterKeyConfigured = !configuredApiKey.isBlank();

        // If neither account has a key nor master key is configured, allowed (e.g. unauthenticated test env)
        if (!accountHasKey && !masterKeyConfigured) {
            return;
        }

        if (suppliedToken == null || suppliedToken.isBlank()) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.UNAUTHORIZED,
                    "Authentication required: missing credentials for account " + accountId
            );
        }

        boolean matchesAccountKey = accountHasKey && java.security.MessageDigest.isEqual(
                accountApiKey.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                suppliedToken.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        );

        boolean matchesMasterKey = masterKeyConfigured && java.security.MessageDigest.isEqual(
                configuredApiKey.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                suppliedToken.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        );

        if (!matchesAccountKey && !matchesMasterKey) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN,
                    "Access denied: caller credentials do not match account " + accountId
            );
        }
    }

    /**
     * Atomically claims the next available task for the given account and tags.
     */
    @Transactional
    public ClaimDto claim(UUID accountId, List<String> capableTags) {
        // 1. Find and validate account first (Rights/Duties Matrix: claimant must be eligible subject)
        AccountEntity account = accountRepository.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("Account not found: " + accountId));
        validateClaimSubject(account);

        // 2. Lock one suitable task, SKIP LOCKED
        TaskEntity task = taskRepository.lockNextQueuedTask(capableTags).orElse(null);

        if (task == null) return null;
        if (isTaskInDispatchBackoff(task, Instant.now())) {
            log.info("ClaimService.claim: task {} is in dispatch backoff cooldown until {}; skipping claim",
                    task.getId(), getTaskBackoffUntil(task).orElse(null));
            return null;
        }

        // 3. Create claim and update task status
        ClaimEntity claim = new ClaimEntity();
        claim.setTask(task);
        claim.setAccount(account);
        claim.setRole(task.getRole());
        claim.setClaimedAt(Instant.now());
        claim.setLeaseExpiresAt(Instant.now().plus(LEASE_TTL));

        claimRepository.save(claim);

        task.setStatus(TaskStatus.claimed);
        taskRepository.save(task);

        // 4. Update account status
        account.setStatus(AccountStatus.busy);
        accountRepository.save(account);

        pullClaimsCount.incrementAndGet();
        log.info("ClaimService.claim: account {} successfully claimed task {} (role={})",
                accountId, task.getId(), task.getRole().getTag());

        return new ClaimDto(
                claim.getId(),
                task.getId(),
                task.getRole().getTag(),
                task.getDescription(),
                task.getPayload(),
                claim.getLeaseExpiresAt()
        );
    }

    @Transactional
    public ClaimDto claimSpecificTask(UUID taskId, UUID accountId) {
        // Atomic SELECT ... FOR UPDATE SKIP LOCKED: only one concurrent caller can lock a still-queued
        // task by id, closing the read-then-write race that used to let two threads both claim it.
        TaskEntity task = taskRepository.lockTaskByIdForUpdate(taskId)
                .orElseThrow(() -> {
                    boolean exists = taskRepository.existsById(taskId);
                    return exists
                            ? new IllegalStateException("Task is not in queued status or is already locked: " + taskId)
                            : new IllegalArgumentException("Task not found: " + taskId);
                });
        AccountEntity account = accountRepository.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("Account not found: " + accountId));
        validateClaimSubject(account);

        if (isTaskInDispatchBackoff(task, Instant.now())) {
            throw new IllegalStateException("Task " + taskId + " is in dispatch backoff cooldown until "
                    + getTaskBackoffUntil(task).orElse(null));
        }

        String taskTag = task.getRole().getTag();
        boolean isCapable = "*".equals(account.getCapabilities()) ||
                java.util.Arrays.asList(account.getCapabilities().split(",")).contains(taskTag);
        if (!isCapable) {
            throw new IllegalArgumentException("Account " + accountId + " does not have capability for role " + taskTag);
        }

        ClaimEntity claim = new ClaimEntity();
        claim.setTask(task);
        claim.setAccount(account);
        claim.setRole(task.getRole());
        claim.setClaimedAt(Instant.now());
        claim.setLeaseExpiresAt(Instant.now().plus(LEASE_TTL));
        claimRepository.save(claim);

        task.setStatus(TaskStatus.claimed);
        taskRepository.save(task);

        account.setStatus(AccountStatus.busy);
        account.setLastHeartbeat(Instant.now());
        accountRepository.save(account);

        pullClaimsCount.incrementAndGet();
        log.info("ClaimService.claimSpecificTask: account {} claimed task {}", accountId, taskId);

        return new ClaimDto(
                claim.getId(),
                task.getId(),
                task.getRole().getTag(),
                task.getDescription(),
                task.getPayload(),
                claim.getLeaseExpiresAt()
        );
    }

    @Transactional
    public ClaimDto claimForProject(UUID projectId, UUID accountId) {
        TaskEntity task = taskRepository.lockNextQueuedTaskForProject(projectId).orElse(null);
        if (task == null) return null;
        if (isTaskInDispatchBackoff(task, Instant.now())) {
            log.info("ClaimService.claimForProject: task {} is in dispatch backoff cooldown until {}; skipping claim",
                    task.getId(), getTaskBackoffUntil(task).orElse(null));
            return null;
        }

        AccountEntity account = accountRepository.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("Account not found: " + accountId));
        validateClaimSubject(account);
        if (account.getProject() != null && !projectId.equals(account.getProject().getId())) {
            throw new IllegalArgumentException("Account is attached to another project: " + account.getProject().getId());
        }
        if (task.getProject() == null || !projectId.equals(task.getProject().getId())) {
            throw new IllegalStateException("Task is not attached to project: " + projectId);
        }

        ClaimEntity claim = new ClaimEntity();
        claim.setTask(task);
        claim.setAccount(account);
        claim.setRole(task.getRole());
        claim.setClaimedAt(Instant.now());
        claim.setLeaseExpiresAt(Instant.now().plus(LEASE_TTL));
        claimRepository.save(claim);

        task.setStatus(TaskStatus.claimed);
        taskRepository.save(task);

        account.setStatus(AccountStatus.busy);
        account.setLastHeartbeat(Instant.now());
        accountRepository.save(account);

        pullClaimsCount.incrementAndGet();
        log.info("ClaimService.claimForProject: account {} claimed task {} for project {}", accountId, task.getId(), projectId);

        return new ClaimDto(
                claim.getId(),
                task.getId(),
                task.getRole().getTag(),
                task.getDescription(),
                task.getPayload(),
                claim.getLeaseExpiresAt()
        );
    }

    @Transactional
    public void heartbeat(UUID taskId) {
        ClaimEntity claim = findActiveClaimByTaskId(taskId);
        claim.setLeaseExpiresAt(Instant.now().plus(LEASE_TTL));
        claimRepository.save(claim);
    }

    @Transactional
    public void complete(UUID taskId) {
        ClaimEntity claim = findActiveClaimByTaskId(taskId);

        TaskEntity task = claim.getTask();
        if (task.isTerminal()) {
            log.info("ClaimService.complete: task {} is already terminal ({}); skipping status mutation", taskId, task.getStatus());
            closeClaimForTerminalTask(claim, task, "complete called on terminal task");
            return;
        }
        // If it was already in review (AI Reviewer finished), then mark as done
        if (task.getStatus() == TaskStatus.review) {
            // 2026-08-23 (poka-yoke, not inspection). This is the only transition into done, and it is
            // reached from the GitHub merge webhook - so at this point the merge either happened or it did
            // not, and asking costs nothing. A role that must deliver code and has no merge on main has
            // not delivered, and recording done for it would make the row itself the only evidence that
            // the work exists. Measured: `Runtime Contract 9b58412d` held the client's own epic at 6 of 7
            // for fourteen hours in exactly that state.
            //
            // Scoped by role, deliberately: EmsFlowStage.requiresCodeForDelivery says which roles owe code,
            // and spec roles deliver documents. Refusing them would deadlock them for ever, which is the
            // repair that damages. The task stays in review and the flow's own recovery paths keep working
            // on it, rather than being closed on a status nothing backs.
            if (readinessService.requiresCodeForDelivery(task) && !readinessService.hasRequiredMergeEvidence(task)) {
                // Refusing `done` is right and stays (8.15): a row must not be the only evidence that work
                // exists. What was wrong is where the task was then left. `review` means "an artifact is
                // under review" (model rule 8.20), and such a task has none - measured on the live circuit
                // 2026-08-30: 3 of 3 review tasks carried no review artifact of their own. It could not
                // progress, the review dispatcher kept sending it to a reviewer with nothing to read, and
                // its claim was never released, so one of the seven live accounts stayed held for it.
                //
                // The attempt is over by construction: this method is reached from the merge webhook and
                // from a session's completion handler. An attempt that ended without delivering is `failed`
                // - a state that HAS exits: PlannedWorkRecoveryService gives it one bounded resume, and
                // when it cannot, DeliveryRealityProducerService orders the requirement again (8.12). That
                // is the recovery the old comment promised and `review` could not provide.
                claim.setReleasedAt(Instant.now());
                claim.setResultStatus(ClaimResultStatus.failed);
                claimRepository.save(claim);
                task.setStatus(TaskStatus.failed);
                task.setJulesDispatchStatus("left to complete it normally (periodic GitHub-truth "
                        + "reconciliation, testimony-vs-evidence Phase 2): the role must deliver code and "
                        + "nothing reached main for it");
                task.setUpdatedAt(Instant.now());
                taskRepository.save(task);
                refreshAccountStatusAfterClaimRelease(claim.getAccount());
                closeTaskOpenPullRequests(task, "Task " + task.getId() + " failed: no code reached main");
                log.warn("Task {} ({}) did not deliver: its role must deliver code and nothing reached main "
                        + "for it. Marked failed and its account released, so recovery can act on it.",
                        task.getId(), task.getRole() != null ? task.getRole().getTag() : "?");
                return;
            }
            claim.setReleasedAt(Instant.now());
            claim.setResultStatus(ClaimResultStatus.done);
            claimRepository.save(claim);

            task.setStatus(TaskStatus.done);
            taskRepository.save(task);
            refreshAccountStatusAfterClaimRelease(claim.getAccount());
        } else {
            // Implementer finished, evaluate admission to review stage (Law 16 / Belnap 4-valued review admission)
            boolean requiresCode = readinessService != null && readinessService.requiresCodeForDelivery(task);
            List<JulesSessionEntity> sessions = julesSessionRepository != null
                    ? julesSessionRepository.findByTaskId(task.getId())
                    : List.of();
            List<UUID> sessionIds = sessions.stream()
                    .map(JulesSessionEntity::getId)
                    .filter(java.util.Objects::nonNull)
                    .toList();
            boolean hasReviewArtifact = sessions.stream().anyMatch(s -> s.getPrUrl() != null && !s.getPrUrl().isBlank())
                    || (prReviewRepository != null && !sessionIds.isEmpty() && !prReviewRepository.findByJulesSessionIdIn(sessionIds).isEmpty());
            boolean hasLiveSession = sessions.stream().anyMatch(JulesSessionEntity::isActive);

            ReviewAdmissionDecision decision = evaluateReviewAdmission(requiresCode, hasReviewArtifact, hasLiveSession);

            switch (decision) {
                case REJECT -> {
                    // Law 16: review(τ) ⟹ ∃ r: review artifact belonging to τ.
                    // An attempt that ended without delivering is failed (model rule 8.20 / 8.12).
                    // Moving to review without an artifact would create a state without exits (black hole).
                    // Transitioning to failed provides a state that has exits: bounded resume via
                    // PlannedWorkRecoveryService or re-ordering via DeliveryRealityProducerService.
                    claim.setReleasedAt(Instant.now());
                    claim.setResultStatus(ClaimResultStatus.failed);
                    claimRepository.save(claim);

                    task.setStatus(TaskStatus.failed);
                    task.setJulesDispatchStatus("Implementer finished without review artifact (Law 16, Belnap told-false): "
                            + decision.getReason());
                    task.setUpdatedAt(Instant.now());
                    taskRepository.save(task);
                    refreshAccountStatusAfterClaimRelease(claim.getAccount());
                    closeTaskOpenPullRequests(task, "Task " + task.getId() + " failed review admission: " + decision.getReason());
                    log.warn("Task {} ({}) failed review admission: role requires code, but no review artifact was produced and no active session remains.",
                            task.getId(), task.getRole() != null ? task.getRole().getTag() : "?");
                    return;
                }
                case DEFER -> {
                    // Belnap told-neither / indeterminate: session is active, PR may still land.
                    // Defer decision to avoid killing live work on race (Law 11) or forcing into review (Law 16).
                    log.info("Task {} ({}) review admission deferred: session is active and review artifact has not landed yet.",
                            task.getId(), task.getRole() != null ? task.getRole().getTag() : "?");
                    return;
                }
                case ADMIT -> {
                    // Belnap told-true (review artifact verified, or spec/document role): admit to review stage.
                    task.setStatus(TaskStatus.review);
                    gateOrchestrator.runQualityGate(task);

                    if (!task.isQualityGatePassed()) {
                        // Task failed the quality gate. Increment retry count.
                        task.setRetryCount(task.getRetryCount() + 1);
                        if (task.getRetryCount() >= 3) {
                            task.setStatus(TaskStatus.blocked);
                        } else {
                            task.setStatus(TaskStatus.queued);
                        }
                        taskRepository.save(task);

                        // Re-use logic similar to fail() to properly clean up the failed claim
                        claim.setReleasedAt(Instant.now());
                        claim.setResultStatus(ClaimResultStatus.failed);
                        claimRepository.save(claim);
                        refreshAccountStatusAfterClaimRelease(claim.getAccount());
                    } else {
                        // Task passed the quality gate. Move to manual/AI review normally.
                        claim.setReleasedAt(Instant.now());
                        claim.setResultStatus(ClaimResultStatus.done);
                        claimRepository.save(claim);

                        taskRepository.save(task);
                        refreshAccountStatusAfterClaimRelease(claim.getAccount());
                    }
                }
            }
        }
    }

    @Transactional(readOnly = true)
    public boolean hasActiveClaim(UUID taskId) {
        return claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(taskId).isPresent();
    }

    @Transactional
    public ClaimDto claimReviewer(UUID taskId, UUID accountId) {
        TaskEntity task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("Task not found: " + taskId));
        AccountEntity account = accountRepository.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("Account not found: " + accountId));

        ClaimEntity claim = new ClaimEntity();
        claim.setTask(task);
        claim.setAccount(account);
        claim.setRole(task.getRole());
        claim.setClaimedAt(Instant.now());
        claim.setLeaseExpiresAt(Instant.now().plus(LEASE_TTL));
        claimRepository.save(claim);

        account.setStatus(AccountStatus.busy);
        accountRepository.save(account);

        return new ClaimDto(
                claim.getId(),
                task.getId(),
                task.getRole().getTag(),
                task.getDescription(),
                task.getPayload(),
                claim.getLeaseExpiresAt()
        );
    }

    @Transactional
    public void fail(UUID taskId) {
        TaskEntity currentTask = taskRepository.findById(taskId).orElse(null);
        if (currentTask != null && isTerminal(currentTask.getStatus())) {
            releaseTerminalClaim(taskId);
            log.info("Poka-yoke: ignored fail transition for terminal task {} ({})", taskId, currentTask.getStatus());
            return;
        }
        ClaimEntity claim = findActiveClaimByTaskId(taskId);
        claim.setReleasedAt(Instant.now());
        claim.setResultStatus(ClaimResultStatus.failed);
        claimRepository.save(claim);

        int revived = taskRepository.writeStatusUnlessTerminal(taskId, TaskStatus.queued);
        if (revived == 0) {
            log.info("ClaimService.fail: skipped requeue for task {} - it reached a terminal status concurrently", taskId);
        }

        refreshAccountStatusAfterClaimRelease(claim.getAccount());
    }

    @Transactional
    public void closeTaskAsBlocked(UUID taskId, String reason) {
        TaskEntity currentTask = taskRepository.findById(taskId).orElse(null);
        if (currentTask != null && isTerminal(currentTask.getStatus())) {
            releaseTerminalClaim(taskId);
            log.info("Poka-yoke: ignored blocked transition for terminal task {} ({})", taskId, currentTask.getStatus());
            return;
        }
        claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(taskId).ifPresent(claim -> {
            claim.setReleasedAt(Instant.now());
            claim.setResultStatus(ClaimResultStatus.failed);
            claimRepository.save(claim);
            refreshAccountStatusAfterClaimRelease(claim.getAccount());
        });

        int updated = taskRepository.writeStatusUnlessTerminal(taskId, TaskStatus.blocked);
        if (updated == 0) {
            log.info("ClaimService.closeTaskAsBlocked: skipped for task {} - it reached a terminal status concurrently", taskId);
        } else {
            taskRepository.findById(taskId).ifPresent(task -> {
                task.setJulesDispatchStatus(reason);
                taskRepository.save(task);
                closeTaskOpenPullRequests(task, "Task " + taskId + " marked failed: " + (reason != null ? reason : "retired"));
            });
        }
    }

    // Deliberately TaskStatus.failed, not .blocked: a blocked task is picked up by
    // ProjectFlowService.recoverBlockedWork and re-decomposed/re-dispatched, which is exactly what an
    // operator cancelling a stray/duplicate task wants to NOT happen. failed is inert - nothing revisits it.
    @Transactional
    public void closeTaskAsFailed(UUID taskId, String reason) {
        TaskEntity currentTask = taskRepository.findById(taskId).orElse(null);
        if (currentTask != null && isTerminal(currentTask.getStatus())) {
            releaseTerminalClaim(taskId);
            log.info("Poka-yoke: ignored failed transition for terminal task {} ({})", taskId, currentTask.getStatus());
            return;
        }
        claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(taskId).ifPresent(claim -> {
            claim.setReleasedAt(Instant.now());
            claim.setResultStatus(ClaimResultStatus.failed);
            claimRepository.save(claim);
            refreshAccountStatusAfterClaimRelease(claim.getAccount());
        });

        int updated = taskRepository.writeStatusUnlessTerminal(taskId, TaskStatus.failed);
        if (updated == 0) {
            log.info("ClaimService.closeTaskAsFailed: skipped for task {} - it reached a terminal status concurrently", taskId);
        } else {
            taskRepository.findById(taskId).ifPresent(task -> {
                task.setJulesDispatchStatus(reason);
                taskRepository.save(task);
                closeTaskOpenPullRequests(task, "Task " + taskId + " marked failed: " + (reason != null ? reason : "retired"));
            });
        }
    }

    /**
     * Releases any open claim for {@code taskId} without changing the task's status or recording a failure penalty.
     * Used during operator pauses and in-place retry/escalation transitions.
     */
    @Transactional
    public void releaseOpenClaimOnly(UUID taskId) {
        if (taskId == null) {
            return;
        }
        claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(taskId).ifPresent(claim -> {
            claim.setReleasedAt(Instant.now());
            claim.setResultStatus(ClaimResultStatus.expired);
            claimRepository.save(claim);
            refreshAccountStatusAfterClaimRelease(claim.getAccount());
        });
        taskBackoffUntil.remove(taskId);
    }

    /**
     * Returns a non-terminal task back to {@code queued} without marking it {@code failed} or imposing
     * exponential dispatch backoff. Used when an operator pauses/freezes a project so untouched or
     * interrupted work does not corrupt First-Pass Yield (FPY) or trigger a false SPC_LINE_STOP.
     */
    @Transactional
    public void returnTaskToQueueWithoutPenalty(UUID taskId, String reason) {
        if (taskId == null) {
            return;
        }
        TaskEntity currentTask = taskRepository.findById(taskId).orElse(null);
        if (currentTask != null && isTerminal(currentTask.getStatus())) {
            releaseTerminalClaim(taskId);
            return;
        }
        releaseOpenClaimOnly(taskId);
        int revived = taskRepository.writeStatusUnlessTerminal(taskId, TaskStatus.queued);
        if (revived > 0) {
            taskRepository.findById(taskId).ifPresent(task -> {
                task.setJulesDispatchStatus(reason);
                taskRepository.save(task);
            });
        }
    }

    @Transactional
    public void releaseClaimToQueue(UUID taskId, String reason) {
        TaskEntity currentTask = taskRepository.findById(taskId).orElse(null);
        if (currentTask != null && isTerminal(currentTask.getStatus())) {
            releaseTerminalClaim(taskId);
            log.info("Poka-yoke: ignored requeue transition for terminal task {} ({})", taskId, currentTask.getStatus());
            return;
        }
        AccountEntity releasedAccount = null;
        java.util.Optional<ClaimEntity> activeClaimOpt = claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(taskId);
        if (activeClaimOpt.isPresent()) {
            ClaimEntity claim = activeClaimOpt.get();
            releasedAccount = claim.getAccount();
            claim.setReleasedAt(Instant.now());
            claim.setResultStatus(ClaimResultStatus.failed);
            claimRepository.save(claim);

            refreshAccountStatusAfterClaimRelease(releasedAccount);
        }

        if (isQuotaFailureReason(reason) && accountHealthService != null && releasedAccount != null) {
            UUID projectId = currentTask != null && currentTask.getProject() != null ? currentTask.getProject().getId() : null;
            String roleTag = currentTask != null && currentTask.getRole() != null ? currentTask.getRole().getTag() : null;
            accountHealthService.reportDispatchOutcome(
                    releasedAccount.getId(),
                    projectId,
                    taskId,
                    com.eneik.production.services.accounts.AccountHealthService.DispatchOutcome.DAILY_LIMIT,
                    reason,
                    roleTag);
        }

        // Mechanism #13 (4B, D003/D002/D010): Immediately terminate poisoned cross-stack SCOPE_INSUFFICIENT
        // or repeated (>=2) SCOPE_INSUFFICIENT on non-existent files without requeuing into TaskStatus.queued.
        if (shouldTerminatePoisonedScopeInsufficient(taskId, reason)) {
            taskBackoffUntil.remove(taskId);
            retireForPoisonedScopeInsufficient(taskId, reason);
            return;
        }

        long refusals = refusedSessionCreations(taskId);
        long budget = dispatchAttemptBudget();
        if (refusals >= budget) {
            taskBackoffUntil.remove(taskId);
            retireForExhaustedDispatchBudget(taskId, refusals, budget, reason);
            return;
        }

        Duration backoff = computeExponentialBackoff(Math.max(1L, refusals));
        Instant setAt = Instant.now();
        Instant backoffUntil = setAt.plus(backoff);
        DispatchFailureCategory failureCategory = classifyDispatchFailureCategory(reason);
        taskBackoffUntil.put(taskId, backoffUntil);

        log.warn("ClaimService.releaseClaimToQueue: task {} dispatch refused (attempt {}/{} against budget {}, category={}, backoff={}m until {}): {}",
                taskId, refusals, budget, budget, failureCategory, backoff.toMinutes(), backoffUntil, reason);

        int revived = taskRepository.writeStatusUnlessTerminal(taskId, TaskStatus.queued);
        if (revived == 0) {
            log.info("ClaimService.releaseClaimToQueue: skipped requeue for task {} - it reached a terminal status concurrently", taskId);
        } else {
            taskRepository.findById(taskId).ifPresent(task -> {
                task.setJulesDispatchStatus(reason);
                writeTaskBackoffToPayload(task, backoffUntil, failureCategory, setAt);
                taskRepository.save(task);
            });
        }
    }

    // Same requeue mechanics as releaseClaimToQueue, but also rewrites the task's own brief. Used when a
    // Jules session honestly rejected the task over a concrete external fact (e.g. a Flyway version
    // collision) rather than looping or going silent: the task keeps its ID (so nothing depending on it
    // needs rewiring), but the next session starts already knowing the blocker instead of re-discovering
    // it from scratch. See JulesDispatchService.closeLoopAndCreateFollowUps's REASONED_BLOCKER branch.
    @Transactional
    public void reopenWithAmendedBrief(UUID taskId, String amendedDescription, String reason) {
        TaskEntity currentTask = taskRepository.findById(taskId).orElse(null);
        if (currentTask != null && isTerminal(currentTask.getStatus())) {
            releaseTerminalClaim(taskId);
            log.info("Poka-yoke: ignored amended-brief requeue for terminal task {} ({})", taskId, currentTask.getStatus());
            return;
        }
        claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(taskId).ifPresent(claim -> {
            claim.setReleasedAt(Instant.now());
            claim.setResultStatus(ClaimResultStatus.failed);
            claimRepository.save(claim);

            refreshAccountStatusAfterClaimRelease(claim.getAccount());
        });

        int revived = taskRepository.writeStatusUnlessTerminal(taskId, TaskStatus.queued);
        if (revived == 0) {
            log.info("ClaimService.reopenWithAmendedBrief: skipped requeue for task {} - it reached a terminal status concurrently", taskId);
        } else {
            taskRepository.findById(taskId).ifPresent(task -> {
                task.setDescription(amendedDescription);
                task.setJulesDispatchStatus(reason);
                taskRepository.save(task);
            });
        }
    }

    private ClaimEntity findActiveClaimByTaskId(UUID taskId) {
        return claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(taskId)
                .orElseThrow(() -> new IllegalStateException("No active claim for task " + taskId));
    }

    private void refreshAccountStatusAfterClaimRelease(AccountEntity account) {
        refreshAccountStatusAfterClaimRelease(account, AccountStatus.idle);
    }

    private void refreshAccountStatusAfterClaimRelease(AccountEntity account, AccountStatus noActiveClaimStatus) {
        claimRepository.flush();
        accountRepository.findById(account.getId()).ifPresent(current -> {
            if (current.getStatus() == AccountStatus.daily_limited || current.getStatus() == AccountStatus.api_blocked) {
                return;
            }
            AccountStatus next = claimRepository.existsByAccountIdAndReleasedAtIsNull(account.getId())
                    ? AccountStatus.busy
                    : noActiveClaimStatus;
            current.setStatus(next);
            current.setLastHeartbeat(Instant.now());
            accountRepository.save(current);
        });
    }

    @Transactional
    public void releaseTerminalClaim(UUID taskId) {
        taskRepository.findById(taskId).ifPresent(task -> {
            if (!isTerminal(task.getStatus())) {
                return;
            }
            claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(taskId)
                    .ifPresent(claim -> closeClaimForTerminalTask(claim, task, "task reached terminal status"));
        });
    }

    // 2026-08-29, action plan 4.1. This method is where every failed dispatch returns to the queue - four
    // call sites in ProjectFlowService and JulesDispatchService, all of them the "Jules would not take it"
    // path. Until now the return was unconditional, and that made the dispatch loop
    //
    //     queued -> claim an account -> Jules refuses to create the session -> requeue -> queued
    //
    // one along which nothing decreases. retryCount does not move here: it is incremented only after a
    // session existed (the quality-gate branch above, and the compiler's correction round), so a task whose
    // every attempt is refused before creation carries retryCount 0 forever. Measured on the live database
    // 2026-08-29: one review-fallback carrier held 67 refused sessions across 7 accounts over four and a
    // half days at retryCount 0, one compiler task held 123, and 375 of the 775 sessions ever recorded were
    // refusals that produced nothing.
    //
    // The bound below is a variant function, which is the only thing that makes the loop terminate.
    private static final int DISPATCH_ATTEMPTS_PER_LIVE_ACCOUNT = 2;

    // A(task): refusals already recorded. Monotone, and raised by exactly one per iteration - see the
    // JulesSessionRepository query's own note for why both hold.
    // D013/D005 (Mechanism #11): also counts failed sovereign sessions (local-agy-*, deepseek-*) that
    // carry a pre-assigned externalSessionId and ended without opening a PR, so sovereign dispatch loops
    // cannot freeze at attempt 0/N.
    // When a task is resumed after capacity restoration, refusals prior to its last budget reset do not count.
    long refusedSessionCreations(UUID taskId) {
        TaskEntity task = taskRepository.findById(taskId).orElse(null);
        Instant resetAt = (task != null) ? task.getLastBudgetResetAt() : null;
        long nullExternalRefusals = (resetAt != null)
                ? julesSessionRepository.countByTaskIdAndExternalSessionIdIsNullAndStatusAndCreatedAtAfter(
                        taskId, "failed", resetAt)
                : julesSessionRepository.countByTaskIdAndExternalSessionIdIsNullAndStatus(taskId, "failed");
        long sovereignRefusals = countFailedSovereignSessions(taskId, resetAt);
        return nullExternalRefusals + sovereignRefusals;
    }

    public static boolean isSovereignExternalSessionId(String externalSessionId) {
        if (externalSessionId == null || externalSessionId.isBlank()) {
            return false;
        }
        String lower = externalSessionId.toLowerCase(Locale.ROOT);
        return lower.startsWith("local-agy-") || lower.startsWith("deepseek-");
    }

    public static boolean isFailedSovereignStatus(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        return "failed".equalsIgnoreCase(status)
                || "closed_no_code".equalsIgnoreCase(status)
                || "scope_insufficient".equalsIgnoreCase(status)
                || "pr_creation_failed".equalsIgnoreCase(status);
    }

    public static boolean isCountedDispatchRefusalSession(JulesSessionEntity session) {
        if (session == null) {
            return false;
        }
        String extId = session.getExternalSessionId();
        if (extId == null) {
            return "failed".equalsIgnoreCase(session.getStatus());
        }
        if (!isSovereignExternalSessionId(extId)) {
            return false;
        }
        boolean hasPr = session.getPrUrl() != null && !session.getPrUrl().isBlank();
        return !hasPr && isFailedSovereignStatus(session.getStatus());
    }

    private long countFailedSovereignSessions(UUID taskId, Instant resetAt) {
        List<JulesSessionEntity> sessions = julesSessionRepository.findByTaskId(taskId);
        if (sessions == null || sessions.isEmpty()) {
            return 0L;
        }
        return sessions.stream()
                .filter(s -> s != null && isSovereignExternalSessionId(s.getExternalSessionId()))
                .filter(ClaimService::isCountedDispatchRefusalSession)
                .filter(s -> resetAt == null || (s.getCreatedAt() != null && s.getCreatedAt().isAfter(resetAt)))
                .count();
    }

    /**
     * D013/D005 (Mechanism #11): Exponential dispatch backoff schedule (2m -> 5m -> 15m -> 30m, cap 60m).
     */
    public static Duration computeExponentialBackoff(long attemptNumber) {
        if (attemptNumber <= 1) {
            return Duration.ofMinutes(2);
        }
        if (attemptNumber == 2) {
            return Duration.ofMinutes(5);
        }
        if (attemptNumber == 3) {
            return Duration.ofMinutes(15);
        }
        if (attemptNumber == 4) {
            return Duration.ofMinutes(30);
        }
        return Duration.ofMinutes(60);
    }

    public static boolean isQuotaFailureReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return false;
        }
        String lower = reason.toLowerCase(Locale.ROOT);
        return lower.contains("individual quota reached")
                || lower.contains("quota reached")
                || lower.contains("quota_exceeded")
                || lower.contains("429")
                || lower.contains("rate limit")
                || lower.contains("rate_limit")
                || lower.contains("daily limit")
                || lower.contains("jules_daily_limit");
    }

    /**
     * D007/D013 (Mechanism #20, WO #18): Causal classification of dispatch failures so stale
     * factory infrastructure cooldowns (broken bare mirror / git worktree exit 128) recorded
     * before the current runtime boot can be cleared after a backend fix/restart, while
     * quota/rate-limit (429) and current-runtime failures preserve 100% of exponential backoff.
     */
    public static DispatchFailureCategory classifyDispatchFailureCategory(String reason) {
        if (isQuotaFailureReason(reason)) {
            return DispatchFailureCategory.QUOTA_RATE_LIMIT;
        }
        if (reason == null || reason.isBlank()) {
            return DispatchFailureCategory.WORKER_EXECUTION_FAILURE;
        }
        String lower = reason.toLowerCase(Locale.ROOT);
        if (lower.contains("git worktree")
                || lower.contains("bare mirror")
                || lower.contains("remote.origin")
                || lower.contains("exited with code 128")
                || lower.contains("does not appear to be a git repository")
                || lower.contains("failed to create worktree")
                || lower.contains("mirror")
                || lower.contains("worktree")) {
            return DispatchFailureCategory.INFRASTRUCTURE_MIRROR_WORKTREE;
        }
        return DispatchFailureCategory.WORKER_EXECUTION_FAILURE;
    }

    public java.util.Optional<Instant> getTaskBackoffUntil(UUID taskId) {
        if (taskId == null) {
            return java.util.Optional.empty();
        }
        Instant mem = taskBackoffUntil.get(taskId);
        TaskEntity task = taskRepository.findById(taskId).orElse(null);
        Instant fromPayload = readTaskBackoffFromPayload(task);
        if (mem != null && fromPayload != null) {
            return java.util.Optional.of(mem.isAfter(fromPayload) ? mem : fromPayload);
        }
        return java.util.Optional.ofNullable(mem != null ? mem : fromPayload);
    }

    public java.util.Optional<Instant> getTaskBackoffUntil(TaskEntity task) {
        if (task == null) {
            return java.util.Optional.empty();
        }
        Instant mem = task.getId() != null ? taskBackoffUntil.get(task.getId()) : null;
        Instant fromPayload = readTaskBackoffFromPayload(task);
        if (mem != null && fromPayload != null) {
            return java.util.Optional.of(mem.isAfter(fromPayload) ? mem : fromPayload);
        }
        return java.util.Optional.ofNullable(mem != null ? mem : fromPayload);
    }

    public boolean isTaskInDispatchBackoff(UUID taskId) {
        return isTaskInDispatchBackoff(taskId, Instant.now());
    }

    public boolean isTaskInDispatchBackoff(UUID taskId, Instant now) {
        Instant current = now != null ? now : Instant.now();
        return getTaskBackoffUntil(taskId).map(current::isBefore).orElse(false);
    }

    public boolean isTaskInDispatchBackoff(TaskEntity task, Instant now) {
        Instant current = now != null ? now : Instant.now();
        return getTaskBackoffUntil(task).map(current::isBefore).orElse(false);
    }

    public void clearTaskBackoff(UUID taskId) {
        if (taskId != null) {
            taskBackoffUntil.remove(taskId);
        }
    }

    private Instant readTaskBackoffFromPayload(TaskEntity task) {
        if (task == null || task.getPayload() == null || !task.getPayload().has(PAYLOAD_DISPATCH_BACKOFF_UNTIL)) {
            return null;
        }
        String raw = task.getPayload().path(PAYLOAD_DISPATCH_BACKOFF_UNTIL).asText(null);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Instant until;
        try {
            until = Instant.parse(raw.trim());
        } catch (Exception ignored) {
            return null;
        }

        DispatchFailureCategory category = resolveStoredBackoffCategory(task);
        boolean setBeforeBoot = isBackoffSetBeforeBoot(task);
        if (category == DispatchFailureCategory.INFRASTRUCTURE_MIRROR_WORKTREE && setBeforeBoot) {
            return null;
        }
        return until;
    }

    private DispatchFailureCategory resolveStoredBackoffCategory(TaskEntity task) {
        String rawCategory = task.getPayload().path(PAYLOAD_DISPATCH_BACKOFF_CATEGORY).asText(null);
        if (rawCategory != null && !rawCategory.isBlank()) {
            try {
                return DispatchFailureCategory.valueOf(rawCategory.trim());
            } catch (IllegalArgumentException ignored) {
                // Fall back to julesDispatchStatus classification
            }
        }
        return classifyDispatchFailureCategory(task.getJulesDispatchStatus());
    }

    private boolean isBackoffSetBeforeBoot(TaskEntity task) {
        Instant boot = this.runtimeBootInstant;
        if (boot == null) {
            return false;
        }
        String rawSetAt = task.getPayload().path(PAYLOAD_DISPATCH_BACKOFF_SET_AT).asText(null);
        if (rawSetAt == null || rawSetAt.isBlank()) {
            // Legacy payload written before WO #18 (predates current runtime boot)
            return true;
        }
        try {
            return Instant.parse(rawSetAt.trim()).isBefore(boot);
        } catch (Exception ignored) {
            return false;
        }
    }

    private void writeTaskBackoffToPayload(TaskEntity task, Instant backoffUntil) {
        writeTaskBackoffToPayload(task, backoffUntil, null, null);
    }

    private void writeTaskBackoffToPayload(
            TaskEntity task,
            Instant backoffUntil,
            DispatchFailureCategory category,
            Instant setAt) {
        if (task == null) {
            return;
        }
        com.fasterxml.jackson.databind.node.ObjectNode node = (task.getPayload() instanceof com.fasterxml.jackson.databind.node.ObjectNode existing)
                ? existing
                : com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        if (backoffUntil == null) {
            node.remove(PAYLOAD_DISPATCH_BACKOFF_UNTIL);
            node.remove(PAYLOAD_DISPATCH_BACKOFF_CATEGORY);
            node.remove(PAYLOAD_DISPATCH_BACKOFF_SET_AT);
        } else {
            node.put(PAYLOAD_DISPATCH_BACKOFF_UNTIL, backoffUntil.toString());
            if (category != null) {
                node.put(PAYLOAD_DISPATCH_BACKOFF_CATEGORY, category.name());
            } else {
                node.remove(PAYLOAD_DISPATCH_BACKOFF_CATEGORY);
            }
            node.put(PAYLOAD_DISPATCH_BACKOFF_SET_AT, (setAt != null ? setAt : Instant.now()).toString());
        }
        task.setPayload(node);
    }

    // A_max = 2 * live accounts. Derived rather than picked. A refusal can be a property of the account
    // rather than of the request, so "no account will take this" is not established until every living
    // account has refused it - the independent-witness shape of invariant 12, testified by each account
    // instead of asserted once. Each gets a second attempt because an unnamed FAILED_PRECONDITION can be
    // transient. Past that, repetition carries no new information and is only cost. Measured against the
    // live data (7 live accounts, so 14): of the 78 tasks that ever saw a refusal, this bound would have
    // stopped exactly the two runaways, the next highest sitting at 13.
    long dispatchAttemptBudget() {
        return DISPATCH_ATTEMPTS_PER_LIVE_ACCOUNT * Math.max(1L, accountRepository.countLiveAccounts());
    }

    // The budget attributes no fault, deliberately. Which side's precondition failed is decided elsewhere
    // (AccountHealthService.reportDispatchOutcome) and is not consulted here: 52 of those 67 refusals were
    // unattributable, and a budget that spent only on attributable ones would not terminate - which is
    // precisely what was observed for four days. So the exit is `blocked` plus a needs-human-review row,
    // the same one the wishlist compiler already takes at its own retry cap, and not `failed`, which would
    // state a verdict nobody reached. `blocked` keeps the task recoverable by a human; what it does not do
    // is put the task back in front of the selector.
    //
    // Prescription 15 / INSTITUTIONAL_FACT_REGISTER (D007, Law 12):
    // Count of attempts is NOT modified (capacity was indeed spent, request was made).
    // The exhaustion record names the composition (external vs non-external refusals).
    // A task whose budget is consumed solely by external refusals transitions to the renewable
    // state UNTESTED_WITHIN_CAPACITY in status TaskStatus.blocked, and never receives an absorbing
    // terminal verdict (TaskStatus.failed).
    private void retireForExhaustedDispatchBudget(UUID taskId, long refusals, long budget, String reason) {
        int written = taskRepository.writeStatusUnlessTerminal(taskId, TaskStatus.blocked);
        if (written == 0) {
            log.info("ClaimService: task {} reached a terminal status concurrently; dispatch-budget retirement skipped", taskId);
            return;
        }

        List<JulesSessionEntity> failedSessions = julesSessionRepository.findByTaskId(taskId).stream()
                .filter(ClaimService::isCountedDispatchRefusalSession)
                .toList();

        long externalCount = 0;
        long nonExternalCount = 0;
        long unattributedCount = 0;
        for (JulesSessionEntity s : failedSessions) {
            com.eneik.production.models.persistence.DispatchRefusalCategory cat =
                    com.eneik.production.models.persistence.DispatchRefusalCategory.fromClosureReason(s.getClosureReason());
            if (cat == com.eneik.production.models.persistence.DispatchRefusalCategory.EXTERNAL_CAPACITY) {
                externalCount++;
            } else if (cat == com.eneik.production.models.persistence.DispatchRefusalCategory.NON_EXTERNAL_REJECTION) {
                nonExternalCount++;
            } else {
                unattributedCount++;
            }
        }

        long accounted = externalCount + nonExternalCount + unattributedCount;
        if (accounted < refusals) {
            long delta = refusals - accounted;
            com.eneik.production.models.persistence.DispatchRefusalCategory cat =
                    com.eneik.production.models.persistence.DispatchRefusalCategory.fromClosureReason(reason);
            if (cat == com.eneik.production.models.persistence.DispatchRefusalCategory.EXTERNAL_CAPACITY) {
                externalCount += delta;
            } else if (cat == com.eneik.production.models.persistence.DispatchRefusalCategory.NON_EXTERNAL_REJECTION) {
                nonExternalCount += delta;
            } else {
                unattributedCount += delta;
            }
        }

        final long finalExternalCount = externalCount;
        final long finalNonExternalCount = nonExternalCount;
        final long finalUnattributedCount = unattributedCount;

        // Law 12, NUEL_BELNAP_03 (D012) & INSTITUTIONAL_FACT_REGISTER (D007):
        // 1. When ALL refusals are demonstrably external capacity limits (0 non-external, 0 unattributed),
        //    the requirement is classified as UNTESTED_WITHIN_CAPACITY.
        // 2. When refusals are unattributed (or mixed with external capacity, but with 0 non-external rejections),
        //    the requirement is classified as UNATTRIBUTED_DISPATCH_REFUSAL ("external system refuses without cause").
        //    It is NOT an absorbing failure and is resumable on capacity/cooldown recovery.
        // 3. Only when refusals include proven non-external rejections (our request content rejected)
        //    is the requirement classified as DISPATCH_BUDGET_EXHAUSTED (terminal in blocked).
        boolean allExternalCapacity = finalExternalCount > 0 && finalNonExternalCount == 0 && finalUnattributedCount == 0;
        boolean pureOrMixedUnattributedWithoutNonExternal = finalNonExternalCount == 0 && finalUnattributedCount > 0;
        com.eneik.production.models.persistence.TaskDispatchVerdict verdict;
        String dispatchStatus;
        if (allExternalCapacity) {
            verdict = com.eneik.production.models.persistence.TaskDispatchVerdict.UNTESTED_WITHIN_CAPACITY;
            dispatchStatus = String.format("UNTESTED_WITHIN_CAPACITY: dispatch budget exhausted (%d/%d attempts); all refusals external capacity (%d external, %d non-external, %d unattributed); requirement not evaluated. Last reason: %s",
                    refusals, budget, finalExternalCount, finalNonExternalCount, finalUnattributedCount, reason != null ? reason : "<none>");
        } else if (pureOrMixedUnattributedWithoutNonExternal) {
            verdict = com.eneik.production.models.persistence.TaskDispatchVerdict.UNATTRIBUTED_DISPATCH_REFUSAL;
            dispatchStatus = String.format("UNATTRIBUTED_DISPATCH_REFUSAL: dispatch budget exhausted (%d/%d attempts); external system refuses without cause (%d external, 0 non-external, %d unattributed); requirement not evaluated. Last reason: %s",
                    refusals, budget, finalExternalCount, finalUnattributedCount, reason != null ? reason : "<none>");
        } else {
            verdict = com.eneik.production.models.persistence.TaskDispatchVerdict.DISPATCH_BUDGET_EXHAUSTED;
            dispatchStatus = String.format("DISPATCH_BUDGET_EXHAUSTED: dispatch budget exhausted (%d/%d attempts); composition: %d external, %d non-external, %d unattributed. Last reason: %s",
                    refusals, budget, finalExternalCount, finalNonExternalCount, finalUnattributedCount, reason != null ? reason : "<none>");
        }

        taskRepository.findById(taskId).ifPresent(task -> {
            task.setStatus(TaskStatus.blocked);
            task.setDispatchVerdict(verdict);
            task.setJulesDispatchStatus(dispatchStatus);
            taskRepository.save(task);
            if (verdict == com.eneik.production.models.persistence.TaskDispatchVerdict.DISPATCH_BUDGET_EXHAUSTED) {
                closeTaskOpenPullRequests(task, "Task " + taskId + " retired (DISPATCH_BUDGET_EXHAUSTED): " + dispatchStatus);
            }

            if (defectJournalRepository != null) {
                UUID projectId = task.getProject() != null ? task.getProject().getId() : null;
                boolean isCarrier = task.isCarrier();
                String sourceComponent = isCarrier ? "carrier" : "task";
                String auditDesc = String.format("Task %s (carrier=%b) dispatch budget exhausted (%d/%d). Composition: %d external, %d non-external, %d unattributed. Status: %s",
                        taskId, isCarrier, refusals, budget, finalExternalCount, finalNonExternalCount, finalUnattributedCount,
                        verdict);
                defectJournalRepository.save(new DefectJournalEntity(
                        projectId, taskId, null, "INFO", "INSTITUTIONAL_AUDIT", sourceComponent,
                        "DISPATCH_BUDGET_EXHAUSTION_COMPOSITION", auditDesc, (double) finalExternalCount));
            }
        });

        log.warn("Task {} left the dispatch queue: {} refused session creations against a budget of {}. Status: {}",
                taskId, refusals, budget, dispatchStatus);
    }

    public static boolean isPoisonedCrossStackScopeReason(String reason) {
        return reason != null && reason.toUpperCase(Locale.ROOT).contains("POISONED_CROSS_STACK_SCOPE_INSUFFICIENT");
    }

    private boolean shouldTerminatePoisonedScopeInsufficient(UUID taskId, String reason) {
        if (isPoisonedCrossStackScopeReason(reason)) {
            return true;
        }
        if (reason == null || !reason.toUpperCase(Locale.ROOT).contains("SCOPE_INSUFFICIENT")) {
            return false;
        }
        TaskEntity task = taskRepository.findById(taskId).orElse(null);
        Instant resetAt = (task != null) ? task.getLastBudgetResetAt() : null;
        List<JulesSessionEntity> sessions = julesSessionRepository.findByTaskId(taskId);
        if (sessions == null || sessions.isEmpty()) {
            return false;
        }
        long scopeInsufficientCount = sessions.stream()
                .filter(s -> s != null && "scope_insufficient".equalsIgnoreCase(s.getStatus()))
                .filter(s -> resetAt == null || (s.getCreatedAt() != null && s.getCreatedAt().isAfter(resetAt)))
                .count();
        return scopeInsufficientCount >= 2;
    }

    private void retireForPoisonedScopeInsufficient(UUID taskId, String reason) {
        int written = taskRepository.writeStatusUnlessTerminal(taskId, TaskStatus.blocked);
        if (written == 0) {
            log.info("ClaimService: task {} reached terminal status concurrently; poisoned SCOPE_INSUFFICIENT retirement skipped", taskId);
            return;
        }
        String dispatchStatus = "NEEDS_RECOMPILATION: " + (reason != null ? reason : "POISONED_SCOPE_INSUFFICIENT");
        taskRepository.findById(taskId).ifPresent(task -> {
            task.setStatus(TaskStatus.blocked);
            task.setDispatchVerdict(com.eneik.production.models.persistence.TaskDispatchVerdict.DISPATCH_BUDGET_EXHAUSTED);
            task.setJulesDispatchStatus(dispatchStatus);
            writeTaskBackoffToPayload(task, null);
            taskRepository.save(task);
            closeTaskOpenPullRequests(task, "Task " + taskId + " retired (POISONED_SCOPE_INSUFFICIENT): " + dispatchStatus);

            if (defectJournalRepository != null) {
                UUID projectId = task.getProject() != null ? task.getProject().getId() : null;
                String sourceComponent = task.isCarrier() ? "carrier" : "task";
                defectJournalRepository.save(new DefectJournalEntity(
                        projectId, taskId, null, "HIGH", "SCOPE_INSUFFICIENT", sourceComponent,
                        "POISONED_SCOPE_INSUFFICIENT", dispatchStatus, 1.0));
            }
        });
        log.warn("Mechanism #13 (4B): Task {} terminated from queue into blocked (NEEDS_RECOMPILATION): {}",
                taskId, dispatchStatus);
    }

    public static boolean isExternalDispatchRefusal(String closureReason) {
        return com.eneik.production.models.persistence.DispatchRefusalCategory.fromClosureReason(closureReason).isExternal();
    }

    public static boolean isExternalDispatchRefusal(JulesSessionEntity session) {
        if (session == null) {
            return false;
        }
        return isExternalDispatchRefusal(session.getClosureReason());
    }

    public static boolean isUntestedWithinCapacity(TaskEntity task) {
        if (task == null || task.getStatus() != TaskStatus.blocked) {
            return false;
        }
        return task.isUntestedWithinCapacity();
    }

    public static boolean isUnattributedDispatchRefusal(TaskEntity task) {
        if (task == null || task.getStatus() != TaskStatus.blocked) {
            return false;
        }
        return task.isUnattributedDispatchRefusal();
    }

    public static boolean isResumableDispatchRefusal(TaskEntity task) {
        if (task == null || task.getStatus() != TaskStatus.blocked) {
            return false;
        }
        return task.isResumableDispatchRefusal();
    }

    /**
     * Prescription 15 & 30 / NUEL_BELNAP_03_TRUTH_STATUS_TABLE (D012) & INSTITUTIONAL_FACT_REGISTER (D007):
     * Resolution path for tasks in UNTESTED_WITHIN_CAPACITY or UNATTRIBUTED_DISPATCH_REFUSAL.
     * When capacity has returned (e.g. accounts recovered), return such blocked tasks back to TaskStatus.queued
     * with a fresh dispatch attempt budget and record an institutional audit fact.
     */
    @org.springframework.transaction.annotation.Transactional
    public int requeueUntestedTasksOnRestoredCapacity() {
        return requeueUntestedTasksOnRestoredCapacity(Instant.now());
    }

    @org.springframework.transaction.annotation.Transactional
    public int requeueUntestedTasksOnRestoredCapacity(Instant now) {
        Instant current = now != null ? now : Instant.now();
        long liveAccounts = accountRepository.countLiveAccounts();
        if (liveAccounts <= 0) {
            return 0;
        }

        List<TaskEntity> blockedTasks = taskRepository.findByStatus(TaskStatus.blocked);
        int resumed = 0;
        for (TaskEntity task : blockedTasks) {
            if (isResumableDispatchRefusal(task)) {
                TaskDispatchVerdict priorVerdict = task.getDispatchVerdict();
                task.setStatus(TaskStatus.queued);
                task.setLastBudgetResetAt(current);
                task.setDispatchVerdict(com.eneik.production.models.persistence.TaskDispatchVerdict.NONE);
                taskBackoffUntil.remove(task.getId());
                writeTaskBackoffToPayload(task, null);
                long newBudget = dispatchAttemptBudget();
                task.setJulesDispatchStatus(String.format("REQUEUED_ON_CAPACITY_RECOVERY: returned to queue on account capacity restoration at %s (budget reset to 0/%d, prior verdict: %s)",
                        current, newBudget, priorVerdict));
                taskRepository.save(task);
                resumed++;

                if (defectJournalRepository != null) {
                    UUID projectId = task.getProject() != null ? task.getProject().getId() : null;
                    String auditDesc = String.format("Task %s returned to dispatch queue from %s on account capacity restoration. Budget reset at %s.",
                            task.getId(), priorVerdict, current);
                    defectJournalRepository.save(new DefectJournalEntity(
                            projectId, task.getId(), null, "INFO", "INSTITUTIONAL_AUDIT", "ClaimService",
                            "TASK_CAPACITY_RECOVERY_RESUMED", auditDesc, 0.0));
                }
                log.info("ClaimService: task {} resumed to queue from {} with restored capacity", task.getId(), priorVerdict);
            }
        }
        return resumed;
    }

    /**
     * Prescription 30 / INUS_FACTOR_CHECK (D007):
     * Default backoff duration and threshold for consecutive identical unattributed refusals.
     * Enforces strictly one attempt per backoff window when external provider refuses without cause.
     */
    public static final Duration DEFAULT_IDENTICAL_UNATTRIBUTED_BACKOFF = Duration.ofMinutes(15);
    public static final int DEFAULT_IDENTICAL_UNATTRIBUTED_THRESHOLD = 2;

    public static String normalizeClosureReasonKey(String reason) {
        if (reason == null || reason.isBlank()) {
            return "<unspecified>";
        }
        String trimmed = reason.trim().toLowerCase(Locale.ROOT);
        int colon = trimmed.indexOf(':');
        if (colon > 0) {
            return trimmed.substring(0, colon).trim();
        }
        return trimmed;
    }

    public int consecutiveIdenticalUnattributedRefusals(UUID taskId) {
        List<JulesSessionEntity> failedSessions = julesSessionRepository.findByTaskId(taskId).stream()
                .filter(ClaimService::isCountedDispatchRefusalSession)
                .sorted(Comparator.comparing(JulesSessionEntity::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .toList();
        if (failedSessions.isEmpty()) {
            return 0;
        }
        JulesSessionEntity newest = failedSessions.get(0);
        com.eneik.production.models.persistence.DispatchRefusalCategory newestCat =
                com.eneik.production.models.persistence.DispatchRefusalCategory.fromClosureReason(newest.getClosureReason());
        if (!newestCat.isUnattributed()) {
            return 0;
        }
        String targetKey = normalizeClosureReasonKey(newest.getClosureReason());
        int streak = 0;
        for (JulesSessionEntity session : failedSessions) {
            com.eneik.production.models.persistence.DispatchRefusalCategory cat =
                    com.eneik.production.models.persistence.DispatchRefusalCategory.fromClosureReason(session.getClosureReason());
            if (cat.isUnattributed() && targetKey.equals(normalizeClosureReasonKey(session.getClosureReason()))) {
                streak++;
            } else {
                break;
            }
        }
        return streak;
    }

    public boolean isIdenticalUnattributedRefusalThrottled(UUID taskId) {
        return isIdenticalUnattributedRefusalThrottled(taskId, Instant.now());
    }

    public boolean isIdenticalUnattributedRefusalThrottled(UUID taskId, Instant now) {
        Instant current = now != null ? now : Instant.now();
        Instant boot = this.runtimeBootInstant;
        List<JulesSessionEntity> failedSessions = julesSessionRepository.findByTaskId(taskId).stream()
                .filter(ClaimService::isCountedDispatchRefusalSession)
                .filter(session -> !isStalePreBootInfrastructureRefusal(session, boot))
                .sorted(Comparator.comparing(JulesSessionEntity::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .toList();
        if (failedSessions.isEmpty()) {
            return false;
        }
        JulesSessionEntity newest = failedSessions.get(0);
        com.eneik.production.models.persistence.DispatchRefusalCategory newestCat =
                com.eneik.production.models.persistence.DispatchRefusalCategory.fromClosureReason(newest.getClosureReason());
        if (!newestCat.isUnattributed()) {
            return false;
        }
        String targetKey = normalizeClosureReasonKey(newest.getClosureReason());
        int streak = 0;
        for (JulesSessionEntity session : failedSessions) {
            com.eneik.production.models.persistence.DispatchRefusalCategory cat =
                    com.eneik.production.models.persistence.DispatchRefusalCategory.fromClosureReason(session.getClosureReason());
            if (cat.isUnattributed() && targetKey.equals(normalizeClosureReasonKey(session.getClosureReason()))) {
                streak++;
            } else {
                break;
            }
        }
        if (streak < DEFAULT_IDENTICAL_UNATTRIBUTED_THRESHOLD) {
            return false;
        }
        Instant lastAttemptAt = newest.getCreatedAt() != null ? newest.getCreatedAt() : current;
        Instant nextAllowed = lastAttemptAt.plus(DEFAULT_IDENTICAL_UNATTRIBUTED_BACKOFF);
        return current.isBefore(nextAllowed);
    }

    private static boolean isStalePreBootInfrastructureRefusal(JulesSessionEntity session, Instant boot) {
        if (session == null || boot == null) {
            return false;
        }
        if (classifyDispatchFailureCategory(session.getClosureReason()) != DispatchFailureCategory.INFRASTRUCTURE_MIRROR_WORKTREE) {
            return false;
        }
        Instant createdAt = session.getCreatedAt();
        return createdAt != null && createdAt.isBefore(boot);
    }

    /**
     * Prescription 30 / INSTITUTIONAL_FACT_REGISTER (D007):
     * Counts carrier task deaths (dispatch budget exhaustions) for telemetry and observability.
     */
    public long countCarrierDeaths(UUID projectId, Instant since) {
        if (defectJournalRepository == null) {
            return 0L;
        }
        Instant from = since != null ? since : Instant.now().minus(Duration.ofHours(24));
        List<DefectJournalEntity> entries = projectId != null
                ? defectJournalRepository.findByProjectIdAndCreatedAtAfter(projectId, from)
                : defectJournalRepository.findByCreatedAtAfter(from);
        return entries.stream()
                .filter(e -> "DISPATCH_BUDGET_EXHAUSTION_COMPOSITION".equals(e.getDefectType())
                        || "CARRIER_DISPATCH_BUDGET_EXHAUSTED".equals(e.getDefectType()))
                .filter(e -> "carrier".equalsIgnoreCase(e.getSourceComponent())
                        || (e.getDescription() != null && e.getDescription().contains("carrier=true")))
                .count();
    }

    public long countCarrierDeathsPast24Hours(UUID projectId) {
        return countCarrierDeaths(projectId, Instant.now().minus(Duration.ofHours(24)));
    }

    private boolean isTerminal(TaskStatus status) {
        return status != null && status.isTerminal();
    }

    private void closeClaimForTerminalTask(ClaimEntity claim, TaskEntity task, String trigger) {
        claim.setReleasedAt(Instant.now());
        claim.setResultStatus(task.getStatus() == TaskStatus.failed
                ? ClaimResultStatus.failed
                : ClaimResultStatus.done);
        claimRepository.save(claim);
        refreshAccountStatusAfterClaimRelease(claim.getAccount());
        log.info("Maintenance: Released claim for terminal task {} ({}) without changing task status {}",
                task.getId(), trigger, task.getStatus());
    }

    /**
     * Enforces the business rule that a task cannot have more than one active claim.
     * This compensates for the lack of a partial unique index in the H2 test environment.
     */
    public void validateTaskAvailability(UUID taskId) {
        boolean hasActiveClaim = claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(taskId).isPresent();

        if (hasActiveClaim) {
            throw new IllegalStateException("Task " + taskId + " already has an active claim.");
        }
    }

    /**
     * Maintenance: Periodically checks for expired claims and returns tasks to the queue.
     */
    @Transactional
    public void reapExpiredLeases() {
        List<ClaimEntity> expired = claimRepository.findByReleasedAtIsNullAndLeaseExpiresAtBefore(Instant.now());

        for (ClaimEntity claim : expired) {
            TaskEntity task = claim.getTask();
            if (isTerminal(task.getStatus())) {
                closeClaimForTerminalTask(claim, task, "lease expired");
                continue;
            }
            if (hasActiveExternalJulesSession(claim.getTask().getId())) {
                claim.setLeaseExpiresAt(Instant.now().plus(LEASE_TTL));
                claimRepository.save(claim);
                log.info("Maintenance: Extended lease for task {} because Jules session is still active",
                        claim.getTask().getId());
                continue;
            }

            log.warn("Maintenance: Lease expired for task {} held by account {}",
                claim.getTask().getId(), claim.getAccount().getId());

            // 1. Release the claim as expired
            claim.setReleasedAt(Instant.now());
            claim.setResultStatus(ClaimResultStatus.expired);
            claimRepository.save(claim);

            // 2. Return task to the queue - atomic CAS (see compareAndSetStatus javadoc), not
            // task.setStatus()+save(): the isTerminal() check above is a stale read by the time this
            // write executes if a concurrent transaction terminal-izes the task in between.
            int revived = taskRepository.compareAndSetStatus(task.getId(), TaskStatus.claimed, TaskStatus.queued);
            if (revived == 0) {
                log.info("Maintenance: skipped requeue for task {} on lease expiry - it left 'claimed' concurrently (already terminal or reclaimed elsewhere)", task.getId());
            }

            // 3. Mark the account offline only if no other concurrent claim is still active.
            refreshAccountStatusAfterClaimRelease(claim.getAccount(), AccountStatus.offline);
        }

        // Self-healing: If a task has status 'claimed' but the session is 'skipped' or failed or missing,
        // requeue the task and release the claim so it can be re-dispatched.
        List<ClaimEntity> activeClaims = claimRepository.findByReleasedAtIsNull();
        for (ClaimEntity claim : activeClaims) {
            if (claim.getClaimedAt() != null
                    && claim.getClaimedAt().isAfter(Instant.now().minus(SELF_HEALING_GRACE_PERIOD))) {
                continue;
            }

            TaskEntity task = claim.getTask();
            if (isTerminal(task.getStatus())) {
                closeClaimForTerminalTask(claim, task, "session closed, failed, or missing");
                continue;
            }
            List<JulesSessionEntity> sessions = julesSessionRepository.findByTaskId(task.getId());
            boolean isAlive = false;
            for (JulesSessionEntity s : sessions) {
                if (isActiveExternalJulesSession(s)) {
                    isAlive = true;
                }
            }
            if (!isAlive) {
                log.warn("Self-healing: releasing claim for task {} - it holds no session that still occupies it "
                        + "({} session row(s) examined)", task.getId(), sessions.size());
                claim.setReleasedAt(Instant.now());
                claim.setResultStatus(ClaimResultStatus.failed);
                claimRepository.save(claim);

                // Atomic CAS, not task.setStatus()+save(): the isTerminal() check above only proves the
                // task was non-terminal at that read - a concurrent transaction (e.g. the task's own
                // completion callback) can still terminal-ize it before this write lands. The requeue must
                // only apply if the row is still exactly 'claimed' at this instant, or a terminal task can
                // be silently resurrected and redispatched as a duplicate (live incident, 2026-07-24).
                int revived = taskRepository.compareAndSetStatus(task.getId(), TaskStatus.claimed, TaskStatus.queued);
                if (revived == 0) {
                    log.info("Self-healing: skipped requeue for task {} - it left 'claimed' concurrently (already terminal or reclaimed elsewhere)", task.getId());
                }

                refreshAccountStatusAfterClaimRelease(claim.getAccount());
            }
        }

        if (!expired.isEmpty()) {
            log.warn("Maintenance: {} lease(s) expired and requeued", expired.size());
        }
    }

    /**
     * Maintenance: Detects and marks Jules sessions that are stuck.
     *
     * Covers "revising" as well as "running": a session sent back for fixes after a review rejection
     * (see JulesDispatchService's REVIEW REJECTED handling) has no other liveness check pointed at it -
     * forceUnblockOverflowedSessions only acts once blindCycleCount has climbed via the oversized-activity-
     * log path, which a quietly-stalled revising session with a normal-sized log never triggers. Without
     * "revising" here, such a session (and its task) can sit claimed/revising forever with zero automatic
     * recovery. Confirmed live in test-twenty-sixth: two tasks stuck >40 minutes with no path back.
     */
    @Transactional
    public void detectStuckSessions(int stuckThresholdMinutes) {
        Instant threshold = Instant.now().minus(stuckThresholdMinutes, ChronoUnit.MINUTES);
        List<JulesSessionEntity> activeSessions = julesSessionRepository.findByStatusIn(List.of("running", "revising", "queued"));

        for (JulesSessionEntity session : activeSessions) {
            // lastProgressAt (real forward progress) rather than updatedAt, which Hibernate refreshes on
            // every save regardless of whether anything actually changed - updatedAt alone can never go
            // stale while polling keeps succeeding, even for a session that is silently blocked.
            Instant reference = session.getLastProgressAt() != null ? session.getLastProgressAt() : session.getUpdatedAt();
            if (reference.isBefore(threshold)) {
                log.warn("Maintenance: Session {} is stuck (no real progress for {} minutes)", session.getId(), stuckThresholdMinutes);
                session.setStatus("stuck");
                julesSessionRepository.save(session);
            }
        }
    }

    private boolean hasActiveExternalJulesSession(UUID taskId) {
        return julesSessionRepository.findByTaskId(taskId).stream()
                .anyMatch(this::isActiveExternalJulesSession);
    }

    /**
     * Whether this session still occupies its task.
     *
     * <p>Reads JulesDispatchService.ACTIVE_SESSION_STATUSES rather than listing the statuses again. It
     * listed them itself until 2026-08-29 and the two lists differed by exactly one value, `stuck` - and
     * that one value is what a live loop turned on. Measured that day: tasks 549a333a and 88d40685 each
     * held a real Jules session in `stuck`, external id present, updated minutes earlier; this method
     * therefore reported no live session, the self-healing sweep released the claim and requeued the task,
     * the next dispatch found the same session active and answered "already dispatched, skipping
     * duplicate", the claim was taken again - and five minutes later released again, three times each.
     *
     * <p>`stuck` does not mean the session is gone. It is a status the factory writes onto a session that
     * is alive, and it has its own recovery path (shouldSendStuckRecovery, forceUnblockOverflowedSessions).
     * Two lists answering one question is the shape Charter invariant 10 exists to prevent, and this plan
     * already recorded it once for STUCK_CANDIDATE_STATUSES.
     */
    private boolean isActiveExternalJulesSession(JulesSessionEntity session) {
        if (session.getExternalSessionId() == null || "skipped".equals(session.getExternalSessionId())) {
            return false;
        }
        return com.eneik.production.services.jules.JulesDispatchService.ACTIVE_SESSION_STATUSES
                .contains(session.getStatus());
    }

    // Was a flat overwrite to highPriority-or-defaultPriority for every queued task on every 5-minute
    // tick, regardless of current value. That silently destroyed the Kano/Cynefin-informed criticality
    // score TechnicalLeadCompiler computes once at task-creation time (task.priority can start well above
    // 100, e.g. a client Must-Be item) - a non-bottleneck task got flattened to 0 right alongside genuine
    // low-value cosmetic work, erasing the very signal this method exists to act on. This is now purely
    // additive: bottleneck status can only ever boost a task's priority (never below what it already had),
    // never silently lower it. There is no reliable "original" value to revert to once overwritten, so
    // the safe default is to leave a task's priority alone unless there's a concrete reason to raise it.
    @Transactional
    public void refreshQueuedTasksPriority(Set<String> bottleneckRefs, int highPriority) {
        log.info("Refreshing priority for queued tasks based on current bottlenecks...");
        List<TaskEntity> queuedTasks = taskRepository.findByStatus(TaskStatus.queued);

        int updatedCount = 0;
        for (TaskEntity task : queuedTasks) {
            String tocRef = null;
            if (task.getPayload() != null && task.getPayload().has("toc_constraint_ref")) {
                tocRef = task.getPayload().get("toc_constraint_ref").asText();
            }
            boolean isBottleneck = tocRef != null && bottleneckRefs.contains(tocRef);
            if (!isBottleneck) {
                continue;
            }
            int newPriority = Math.max(task.getPriority(), highPriority);
            if (task.getPriority() != newPriority) {
                task.setPriority(newPriority);
                updatedCount++;
            }
        }

        if (updatedCount > 0) {
            log.info("Updated priority for {} tasks", updatedCount);
        }
    }
}
