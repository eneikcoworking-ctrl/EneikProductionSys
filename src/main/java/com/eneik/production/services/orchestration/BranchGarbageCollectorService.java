package com.eneik.production.services.orchestration;

import com.eneik.production.models.persistence.FeatureThreadEntity;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.TaskConflictEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.repositories.TaskConflictRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.github.GitHubPullRequestService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Deterministic Branch Garbage Collector Service.
 * Enforces the invariant: N_active_branches(taskId) <= 1.
 * When a branch/PR becomes dirty or stagnated beyond the dynamic 3-Sigma threshold,
 * this service closes the old PR, deletes the old branch from GitHub, supersedes
 * old review records, and re-queues the task off fresh main at Priority 100.
 */
@Service
public class BranchGarbageCollectorService {

    private static final Logger log = LoggerFactory.getLogger(BranchGarbageCollectorService.class);

    // Same trust-window concept JulesDispatchService's own stall detection uses (DAVIDSON_TRUST_WINDOW_MINUTES)
    // - reused here rather than inventing a second number for "how long is silence before we distrust it".
    private static final int STALENESS_TRUST_WINDOW_MINUTES = 60;
    private static final java.util.regex.Pattern UUID_PATTERN =
            java.util.regex.Pattern.compile("([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})");
    private static final java.util.Set<String> ACTIVE_SESSION_STATUSES =
            java.util.Set.of("running", "queued", "revising", "pr_opened", "stuck");
    private static final java.util.Set<TaskStatus> PROTECTED_SOVEREIGN_TASK_STATUSES =
            java.util.Set.of(TaskStatus.claimed, TaskStatus.pending_review, TaskStatus.review, TaskStatus.queued, TaskStatus.in_progress, TaskStatus.done);

    private final GitHubPullRequestService gitHubPullRequestService;
    private final TaskRepository taskRepository;
    private final TaskConflictRepository taskConflictRepository;
    private final com.eneik.production.repositories.JulesSessionRepository julesSessionRepository;
    private final com.eneik.production.services.jules.SessionLifecycleService sessionLifecycleService;
    private final com.eneik.production.services.ProjectFlowService projectFlowService;
    private final com.eneik.production.repositories.FeatureThreadRepository featureThreadRepository;

    public BranchGarbageCollectorService(GitHubPullRequestService gitHubPullRequestService,
                                         TaskRepository taskRepository,
                                         TaskConflictRepository taskConflictRepository,
                                         com.eneik.production.repositories.JulesSessionRepository julesSessionRepository,
                                         com.eneik.production.services.jules.SessionLifecycleService sessionLifecycleService,
                                         com.eneik.production.services.ProjectFlowService projectFlowService,
                                         com.eneik.production.repositories.FeatureThreadRepository featureThreadRepository) {
        this.gitHubPullRequestService = gitHubPullRequestService;
        this.taskRepository = taskRepository;
        this.taskConflictRepository = taskConflictRepository;
        this.julesSessionRepository = julesSessionRepository;
        this.sessionLifecycleService = sessionLifecycleService;
        this.projectFlowService = projectFlowService;
        this.featureThreadRepository = featureThreadRepository;
    }

    /**
     * Retires an abandoned or stagnated branch & PR for a task.
     * Deletes old branch, closes old PR, resets task status to queued with Priority 100.
     */
    @Transactional
    public boolean retireAbandonedBranchAndPR(ProjectEntity project,
                                             TaskEntity task,
                                             String branchName,
                                             Integer pullNumber,
                                             String reason) {
        if (project == null || task == null) {
            log.warn("[BRANCH-GC] Cannot retire branch: project or task is null");
            return false;
        }

        log.info("[BRANCH-GC][FSM-TRANSITION] Retiring abandoned/stagnated branch '{}' and PR #{} for task '{}' (ID: {}). Reason: {}",
                branchName, pullNumber, task.getTitle(), task.getId(), reason);

        // Step 1: Close PR on GitHub if pullNumber is provided
        if (pullNumber != null && pullNumber > 0) {
            try {
                Optional<GitHubPullRequestService.GitHubPullRequest> prOpt =
                        gitHubPullRequestService.fetchPullRequestByNumber(project, pullNumber);
                if (prOpt.isPresent()) {
                    gitHubPullRequestService.closeSinglePullRequest(
                            project, prOpt.get(), "Branch GC: " + reason);
                    log.info("[BRANCH-GC] Closed GitHub PR #{} for task {}", pullNumber, task.getId());
                }
            } catch (Exception e) {
                log.warn("[BRANCH-GC] Could not close PR #{}: {}", pullNumber, e.getMessage());
            }
        }

        // Step 2: Delete old branch from GitHub if branchName is provided
        if (branchName != null && !branchName.isBlank()) {
            try {
                boolean deleted = gitHubPullRequestService.deleteBranch(project, branchName);
                if (deleted) {
                    log.info("[BRANCH-GC] Successfully deleted branch '{}' from GitHub for task {}", branchName, task.getId());
                }
            } catch (Exception e) {
                log.warn("[BRANCH-GC] Could not delete branch '{}': {}", branchName, e.getMessage());
            }
        }

        // Step 3: Clear or mark TaskConflict records as resolved/superseded
        Optional<TaskConflictEntity> conflictOpt = taskConflictRepository.findFirstByTaskIdAndResolutionStatus(task.getId(), "pending");
        if (conflictOpt.isPresent()) {
            TaskConflictEntity c = conflictOpt.get();
            c.setResolutionAttempts(99);
            c.setResolutionStatus("superseded");
            taskConflictRepository.save(c);
        }

        // Step 3.5: Close any non-terminal JulesSessionEntity still pointing at the branch/PR just retired
        // above (2026-08-01, confirmed live on test-fortieth/d9f35f4b). Without this, the OLD session sits
        // in "pr_opened" - one of JulesDispatchService.ACTIVE_SESSION_STATUSES - which its own dispatch()
        // duplicate-guard reads as "this task already has an active session in flight" and refuses to
        // create a new one, even though the PR/branch that session referred to was just closed/deleted a
        // moment ago. Step 4 re-queues the TASK, but a stale ACTIVE session silently swallows every
        // redispatch attempt that follows - the task sits "queued" forever with no real session working it,
        // until GitHub-truth reconciliation eventually notices the closed PR and marks it failed, hours
        // later, with nothing left to retry it.
        //
        // 2026-08-01: routed through SessionLifecycleService.retireSessionOnly instead of a local-only copy
        // of JulesDispatchService.cancelSession's status-flip - a second real bug this exact duplication
        // caused (found live): the review-liveness filter in FlowSpineService/OperationalTruthService only
        // ever excluded a review whose TASK reached a terminal status, never one whose SESSION was
        // individually retired this way while the task lived on for a fresh attempt (test-fortieth/PR#119,
        // task 72ec0f54) - a dead review kept BLOCKED_BY_REVIEW stuck indefinitely. That gap is now fixed at
        // the filter itself, but the duplication that made "cancelled" mean two slightly different things in
        // two places was the same charter #10 violation as the account-status one - one call site now, not two.
        // 2026-08-03 (confirmed live on test-forty-first, task 074efcb3): the loop below used to cancel
        // EVERY active session on the task, not just the one tied to the branch/PR actually being retired
        // above. A task can legitimately have more than one concurrent session/PR (e.g. an earlier attempt
        // still winding down while a later one already succeeded) - cancelling all of them here silently
        // orphaned a completely unrelated, genuinely successful PR (#38) the moment a DIFFERENT stale PR
        // (#37) on the same task got cleaned up. Its session was cancelled, which excludes it from every
        // other sweep in the system (all of them filter by active session status), so the real PR sat open
        // on GitHub, invisible, for hours. Scope this to only the session whose externalSessionId matches
        // the branch actually being retired - same token-substring scheme GitHubPullRequestService.
        // matchesSessionToken and this file's own cleanOrphanedAndStagnatedPullRequests already use. If
        // branchName is blank we have no way to know which session is ours to touch, so skip rather than
        // guess - guessing was exactly today's bug.
        if (branchName == null || branchName.isBlank()) {
            log.warn("[BRANCH-GC] No branch name available while retiring task {}; skipping session cleanup (Step 3.5) "
                    + "rather than guessing which session to cancel", task.getId());
        } else {
            for (JulesSessionEntity session : julesSessionRepository.findByTaskId(task.getId())) {
                if (!ACTIVE_SESSION_STATUSES.contains(session.getStatus())) {
                    continue;
                }
                if (!sessionMatchesBranchOrPullNumber(session, branchName, pullNumber)) {
                    // A different session on the same task - e.g. another still-legitimate PR - not ours to touch.
                    continue;
                }
                String originalStatus = session.getStatus();
                sessionLifecycleService.retireSessionOnly(session.getId(), "Branch GC: superseded by fresh re-queue - " + reason);
                log.info("[BRANCH-GC] Cancelled stale session {} (was {}) for task {} so redispatch is not blocked",
                        session.getId(), originalStatus, task.getId());
            }
        }

        // Step 4: Re-queue task off clean main with Priority 100
        if (task.isTerminal()) {
            log.info("[BRANCH-GC] Task {} is already terminal ({}); skipping re-queue", task.getId(), task.getStatus());
            return false;
        }
        int updated = taskRepository.writeStatusUnlessTerminal(task.getId(), TaskStatus.queued);
        if (updated == 0) {
            log.info("[BRANCH-GC] Task {} reached a terminal status concurrently; re-queue skipped", task.getId());
            return false;
        }
        task.setStatus(TaskStatus.queued);
        task.setPriority(100);
        taskRepository.save(task);

        log.info("[BRANCH-GC][SUCCESS] Task '{}' (ID: {}) re-queued off fresh main with Priority 100. Old branch retired.",
                task.getTitle(), task.getId());
        return true;
    }

    /**
     * Scans GitHub open PRs for a project, closing orphaned/superseded PRs and retiring stagnated ones.
     */
    @Transactional
    public int cleanOrphanedAndStagnatedPullRequests(ProjectEntity project) {
        if (project == null) return 0;
        var openPrs = gitHubPullRequestService.fetchOpenPullRequests(project);
        log.info("[BRANCH-GC] Found {} open PR(s) on GitHub for project {}", openPrs.size(), project.getName());
        if (openPrs.isEmpty()) return 0;

        Instant now = Instant.now();
        int cleaned = 0;
        List<JulesSessionEntity> projectSessions = null;
        Map<UUID, TaskEntity> tasksById = null;

        for (var pr : openPrs) {
            String title = pr.title();
            String headRef = pr.headRef();
            int pullNumber = pr.number();
            log.debug("[BRANCH-GC] Inspecting open PR #{} ('{}') headRef='{}'", pullNumber, title, headRef);

            // Case A: Closeout PR where the feature has already been merged via another PR.
            //
            // Engineering invariant #14 (2026-08-08, docs/ENGINEERING_INVARIANTS_CHARTER.md, AGM belief
            // revision) - real, confirmed incident: this branch used to close ANY open PR whose title
            // merely started with "Closeout", on every sweep of this method (runs on a ~1-2 minute cadence
            // across every project), with zero check that the feature was actually already merged anywhere.
            // A closeout PR opened by AutoMergeService.progressCloseout got destroyed by THIS method under
            // two minutes after opening, before it ever had a chance to merge - real, never-yet-shipped work
            // (feature 1ad15184, test-forty-third, PR#53) silently lost. "This PR's title says Closeout" is
            // testimony, not evidence the feature is done - FeatureThreadEntity is the real belief-holder
            // for that fact (mergedToMainAt set = genuinely done elsewhere; closeoutPrUrl pointing at a
            // DIFFERENT PR = superseded by a newer closeout attempt). Only those two, confirmed against the
            // thread's own record, count as "orphaned" - anything else is left alone for progressCloseout's
            // normal cycle to finish handling.
            if (GitHubPullRequestService.isCloseoutPr(pr)) {
                UUID closeoutFeatureId = parseFeatureIdFromCloseoutTitle(title);
                Optional<FeatureThreadEntity> thread = closeoutFeatureId != null
                        ? featureThreadRepository.findByProjectIdAndFeatureId(project.getId(), closeoutFeatureId)
                        : Optional.empty();
                boolean confirmedSuperseded = thread.isPresent()
                        && (thread.get().getMergedToMainAt() != null || !pr.url().equals(thread.get().getCloseoutPrUrl()));
                if (confirmedSuperseded) {
                    gitHubPullRequestService.closeSinglePullRequest(project, pr, "Branch GC: Orphaned closeout PR superseded by main");
                    log.info("[BRANCH-GC] Closed orphaned closeout PR #{} ('{}') on project {} - feature thread confirms superseded",
                            pullNumber, title, project.getName());
                    cleaned++;
                } else {
                    log.info("[BRANCH-GC] Leaving closeout PR #{} ('{}') alone on project {} - feature thread record "
                                    + "does not confirm it is actually superseded", pullNumber, title, project.getName());
                }
                continue;
            }

            if (projectSessions == null) {
                List<TaskEntity> projectTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
                tasksById = new java.util.HashMap<>();
                if (projectTasks != null && !projectTasks.isEmpty()) {
                    for (TaskEntity t : projectTasks) {
                        if (t != null && t.getId() != null) {
                            tasksById.put(t.getId(), t);
                        }
                    }
                    projectSessions = julesSessionRepository.findByTaskIdIn(new java.util.ArrayList<>(tasksById.keySet()));
                } else {
                    projectSessions = julesSessionRepository.findByExternalSessionIdIsNotNull();
                }
                if (projectSessions == null || projectSessions.isEmpty()) {
                    projectSessions = julesSessionRepository.findAll();
                }
            }

            // WO #20 (Mechanism #22, D002/D003/D013): Ownership predicate covers both legacy Jules token
            // branches AND sovereign worker branches (DeepSeek `worker/<taskId>`, LocalAgy `worker/<worktreeToken>`,
            // or exact `session.prUrl` match). Sovereign workers push `worker/<uuid>` while `externalSessionId`
            // carries `deepseek-<uuid>` / `local-agy-<uuid>`, so legacy `matchesSessionToken` alone falsely
            // destroyed live sovereign PRs seconds after opening.
            Optional<JulesSessionEntity> sessionOpt = findOwningSession(pr, projectSessions);
            UUID workerTaskId = extractUuidFromHeadRef(headRef);

            TaskEntity task = null;
            if (sessionOpt.isPresent()) {
                JulesSessionEntity session = sessionOpt.get();
                task = tasksById.get(session.getTaskId());
                if (task == null && session.getTaskId() != null) {
                    task = taskRepository.findById(session.getTaskId()).orElse(null);
                }
            } else if (workerTaskId != null) {
                task = tasksById.get(workerTaskId);
                if (task == null && headRef != null && headRef.startsWith("worker/")) {
                    task = taskRepository.findById(workerTaskId)
                            .filter(t -> t.getProject() == null || project.getId().equals(t.getProject().getId()))
                            .orElse(null);
                }
            }

            if (task != null) {
                if (task.getStatus() == TaskStatus.done) {
                    continue;
                }
                // 2026-08-03 (confirmed live risk during philosophical-audit persistent-worker design):
                // a persistent worker (compiler/review-fallback/philosophical-audit) deliberately parks
                // at pr_opened for long stretches between follow-ups - by design, not stagnation. This
                // sweep had no awareness of that at all and would destructively close the PR, delete the
                // branch, and re-queue the carrier task the moment STALENESS_TRUST_WINDOW_MINUTES elapsed,
                // silently wiping out an in-progress multi-cycle worker (already a live risk for the two
                // pre-existing purposes, not just the new one).
                if (projectFlowService.isPersistentWorkerCarrierTask(task)) {
                    continue;
                }
                if (sessionOpt.isPresent()) {
                    JulesSessionEntity session = sessionOpt.get();
                    // Real staleness evidence - the session's own last observed progress - not a status
                    // snapshot alone. A task that is simply still in progress must never be retired just
                    // because its status isn't literally "done" yet.
                    Instant lastProgress = session.getLastProgressAt() != null
                            ? session.getLastProgressAt()
                            : (session.getUpdatedAt() != null ? session.getUpdatedAt() : session.getCreatedAt());
                    boolean stale = lastProgress != null && lastProgress.isBefore(now.minus(Duration.ofMinutes(STALENESS_TRUST_WINDOW_MINUTES)));
                    if (stale) {
                        retireAbandonedBranchAndPR(project, task, headRef, pullNumber, "Branch GC: Cleaning stagnated PR #" + pullNumber);
                        cleaned++;
                    }
                    continue;
                } else if (PROTECTED_SOVEREIGN_TASK_STATUSES.contains(task.getStatus())) {
                    // Sovereign worker branch `worker/<taskId>` matched directly to an active project task
                    // (even if session persistence is still in flight or no matching session row was loaded).
                    Instant lastProgress = task.getUpdatedAt() != null ? task.getUpdatedAt() : task.getCreatedAt();
                    boolean stale = lastProgress != null && lastProgress.isBefore(now.minus(Duration.ofMinutes(STALENESS_TRUST_WINDOW_MINUTES)));
                    if (stale) {
                        retireAbandonedBranchAndPR(project, task, headRef, pullNumber, "Branch GC: Cleaning stagnated PR #" + pullNumber);
                        cleaned++;
                    }
                    continue;
                }
            }

            // No session anywhere - past or present - and no active sovereign worker task matched this PR.
            // Genuinely orphaned.
            gitHubPullRequestService.closeSinglePullRequest(project, pr, "Branch GC: Orphaned PR without active task");
            gitHubPullRequestService.deleteBranch(project, headRef);
            log.info("[BRANCH-GC] Retired orphaned PR #{} ('{}') with branch '{}' on project {}", pullNumber, title, headRef, project.getName());
            cleaned++;
        }
        return cleaned;
    }

    // Title format is fixed at the one call site that creates it (AutoMergeService.progressCloseout):
    // "Closeout: integrate feature " + featureId + " into main". Returns null (never throws) for any title
    // that doesn't parse cleanly - callers treat that as "can't confirm supersession", not as "assume
    // orphaned", which is the whole point of this fix.
    private static UUID parseFeatureIdFromCloseoutTitle(String title) {
        String prefix = "Closeout: integrate feature ";
        String suffix = " into main";
        if (title == null || !title.startsWith(prefix) || !title.endsWith(suffix)) {
            return null;
        }
        String idPart = title.substring(prefix.length(), title.length() - suffix.length()).trim();
        try {
            return UUID.fromString(idPart);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * A GitHub PR whose owning session ended up in a terminal/inactive status (cancelled,
     * closed_terminal_task, failed) while the PR itself is still open - exactly the shape of the
     * 2026-08-03 incident (task 074efcb3/PR#38): real, successful work whose session got collaterally
     * cancelled and is now invisible to every status-filtered sweep in the system. Distinct from a
     * genuinely orphaned PR (no session anywhere ever matched it, handled by
     * cleanOrphanedAndStagnatedPullRequests's own "no session anywhere" branch) - here a session DID exist
     * and DID do the work, it just never got to finish being processed.
     */
    public record OrphanedPrCandidate(java.util.UUID taskId, int pullNumber, String pullUrl, String headRef,
                                       String sessionStatus, com.eneik.production.models.persistence.TaskEntity task) {
    }

    private static final java.util.Set<String> ORPHANED_CANDIDATE_SESSION_STATUSES =
            java.util.Set.of("cancelled", "closed_terminal_task", "failed");

    /**
     * Read-only detector reused by both GeminiProjectObserverService (surfacing this as an evidence signal)
     * and GeminiObserverActionService.resolveOrphanedPr (re-verifying at execution time) - one source of
     * truth for what counts as an orphan, not two copies of the same matching logic.
     */
    public List<OrphanedPrCandidate> findOrphanedPrCandidates(ProjectEntity project) {
        if (project == null) return List.of();
        var openPrs = gitHubPullRequestService.fetchOpenPullRequests(project);
        if (openPrs.isEmpty()) return List.of();

        List<TaskEntity> projectTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        Map<UUID, TaskEntity> tasksById = new java.util.HashMap<>();
        List<JulesSessionEntity> candidateSessions;
        if (projectTasks != null && !projectTasks.isEmpty()) {
            for (TaskEntity t : projectTasks) {
                if (t != null && t.getId() != null) {
                    tasksById.put(t.getId(), t);
                }
            }
            candidateSessions = julesSessionRepository.findByTaskIdIn(new java.util.ArrayList<>(tasksById.keySet()));
        } else {
            candidateSessions = julesSessionRepository.findByExternalSessionIdIsNotNull();
        }
        if (candidateSessions == null || candidateSessions.isEmpty()) {
            candidateSessions = julesSessionRepository.findAll();
        }
        List<OrphanedPrCandidate> candidates = new java.util.ArrayList<>();
        for (var pr : openPrs) {
            JulesSessionEntity match = findOwningSession(pr, candidateSessions).orElse(null);
            if (match == null || !ORPHANED_CANDIDATE_SESSION_STATUSES.contains(match.getStatus())) {
                continue;
            }
            TaskEntity task = tasksById.get(match.getTaskId());
            if (task == null) {
                task = taskRepository.findById(match.getTaskId()).orElse(null);
            }
            if (task == null || task.getProject() == null || !project.getId().equals(task.getProject().getId())) {
                continue;
            }
            if (task.getStatus() == TaskStatus.done) {
                // Consistent with cleanOrphanedAndStagnatedPullRequests's own done-task skip - a "done" task
                // is presumed already handled elsewhere (e.g. genuinely merged via a different PR); not this
                // detector's job to second-guess that.
                continue;
            }
            candidates.add(new OrphanedPrCandidate(task.getId(), pr.number(), pr.url(), pr.headRef(), match.getStatus(), task));
        }
        return candidates;
    }

    private static Optional<JulesSessionEntity> findOwningSession(
            GitHubPullRequestService.GitHubPullRequest pr,
            List<JulesSessionEntity> sessions) {
        if (pr == null || sessions == null || sessions.isEmpty()) {
            return Optional.empty();
        }
        java.util.Comparator<JulesSessionEntity> sessionPreference =
                java.util.Comparator
                        .comparing((JulesSessionEntity s) -> ACTIVE_SESSION_STATUSES.contains(s.getStatus()))
                        .thenComparing(
                                s -> s.getLastProgressAt() != null
                                        ? s.getLastProgressAt()
                                        : (s.getUpdatedAt() != null ? s.getUpdatedAt() : s.getCreatedAt()),
                                java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder()));

        // 1. Exact PR URL match (most specific when session.prUrl has already been persisted)
        if (pr.url() != null && !pr.url().isBlank()) {
            Optional<JulesSessionEntity> byPrUrl = sessions.stream()
                    .filter(s -> s != null && pr.url().equals(s.getPrUrl()))
                    .max(sessionPreference);
            if (byPrUrl.isPresent()) {
                return byPrUrl;
            }
        }

        // 2. Legacy Jules session token match (backward compatible with all existing token-named branches)
        Optional<JulesSessionEntity> byLegacyToken = sessions.stream()
                .filter(s -> s != null && s.getExternalSessionId() != null && !s.getExternalSessionId().isBlank())
                .filter(s -> GitHubPullRequestService.matchesSessionToken(pr, s.getExternalSessionId()))
                .max(sessionPreference);
        if (byLegacyToken.isPresent()) {
            return byLegacyToken;
        }

        // 3. Sovereign session token match (e.g. externalSessionId = "local-agy-<uuid>" / "deepseek-<uuid>"
        //    against headRef = "worker/<uuid>")
        String headRef = pr.headRef();
        if (headRef != null && !headRef.isBlank()) {
            Optional<JulesSessionEntity> bySovereignToken = sessions.stream()
                    .filter(s -> s != null && s.getExternalSessionId() != null && !s.getExternalSessionId().isBlank())
                    .filter(s -> {
                        String sovereignToken = extractSovereignSessionToken(s.getExternalSessionId());
                        return sovereignToken != null && headRef.contains(sovereignToken);
                    })
                    .max(sessionPreference);
            if (bySovereignToken.isPresent()) {
                return bySovereignToken;
            }
        }

        // 4. Sovereign worker branch `worker/<taskId>` (or embedded task UUID) matched against session.taskId
        UUID workerTaskId = extractUuidFromHeadRef(headRef);
        if (workerTaskId != null) {
            return sessions.stream()
                    .filter(s -> s != null && workerTaskId.equals(s.getTaskId()))
                    .max(sessionPreference);
        }
        return Optional.empty();
    }

    private static boolean sessionMatchesBranchOrPullNumber(JulesSessionEntity session, String branchName, Integer pullNumber) {
        if (session == null || branchName == null || branchName.isBlank()) {
            return false;
        }
        if (pullNumber != null && pullNumber > 0 && session.getPrUrl() != null
                && session.getPrUrl().endsWith("/pull/" + pullNumber)) {
            return true;
        }
        String externalId = session.getExternalSessionId();
        if (externalId != null && !externalId.isBlank()) {
            String token = externalId.startsWith("sessions/") ? externalId.substring("sessions/".length()) : externalId;
            if (!token.isBlank() && branchName.contains(token)) {
                return true;
            }
            String sovereignToken = extractSovereignSessionToken(externalId);
            if (sovereignToken != null && branchName.contains(sovereignToken)) {
                return true;
            }
        }
        return session.getTaskId() != null && branchName.equals("worker/" + session.getTaskId());
    }

    private static String extractSovereignSessionToken(String externalSessionId) {
        if (externalSessionId == null || externalSessionId.isBlank()) {
            return null;
        }
        String trimmed = externalSessionId.trim();
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        String suffix = null;
        if (lower.startsWith("local-agy-")) {
            suffix = trimmed.substring("local-agy-".length()).trim();
        } else if (lower.startsWith("deepseek-")) {
            suffix = trimmed.substring("deepseek-".length()).trim();
        }
        return (suffix != null && suffix.length() >= 8) ? suffix : null;
    }

    private static UUID extractUuidFromHeadRef(String headRef) {
        if (headRef == null || headRef.isBlank()) {
            return null;
        }
        if (headRef.startsWith("worker/")) {
            String suffix = headRef.substring("worker/".length()).trim();
            try {
                return UUID.fromString(suffix);
            } catch (IllegalArgumentException ignored) {
            }
        }
        java.util.regex.Matcher matcher = UUID_PATTERN.matcher(headRef);
        if (matcher.find()) {
            try {
                return UUID.fromString(matcher.group(1));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return null;
    }
}
