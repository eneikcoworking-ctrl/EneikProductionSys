package com.eneik.production.services.worker.agy;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.worker.BelnapStatus;
import com.eneik.production.services.worker.SovereignWorkerContextAssembler;
import com.eneik.production.services.worker.WorkerDispatchResult;
import com.eneik.production.services.worker.WorkerEngineType;
import com.eneik.production.services.worker.WorkerExecutionEngine;
import com.eneik.production.services.worker.WorkerPollResult;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.deepseek.ScopeStatus;
import com.eneik.production.services.worker.verification.DuhemQuineDetector;
import com.eneik.production.services.worker.verification.LocalVerificationRunner;
import com.eneik.production.services.worker.verification.VerificationResult;
import com.eneik.production.services.worker.worktree.ExclusionaryReasonViolationException;
import com.eneik.production.services.worker.worktree.FileScopeEnforcer;
import com.eneik.production.services.worker.worktree.GitWorktreeExecutionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Sovereign Local Agy Worktree Execution Engine (Zero-Cost Local Sovereign Compute).
 * Dispatches tasks into ephemeral git worktrees using the local agy CLI under
 * dedicated unprivileged product worker profiles (remotecli3 / root).
 *
 * Implements Daniel Dennett's Autonomy Architecture:
 * - Multiple Drafts Selection (competitive draft evaluation)
 * - Homuncular Blind Arbiter & Popperian Severe Tests (D008)
 * - Duhem-Quine Anti-Looping & SCOPE_INSUFFICIENT Escalation
 * - Cranes, not Skyhooks (Zero-cost Local Homeostasis)
 * - Center of Narrative Gravity (Epistemic Belnap Transitions)
 */
@Service
public class LocalAgyWorktreeExecutionEngine implements WorkerExecutionEngine {

    private static final Logger log = LoggerFactory.getLogger(LocalAgyWorktreeExecutionEngine.class);

    private final LocalAgyCliClient agyClient;
    private final GitWorktreeExecutionManager worktreeManager;
    private final FileScopeEnforcer fileScopeEnforcer;
    private final LocalVerificationRunner verificationRunner;
    private final JulesSessionRepository sessionRepository;
    private final AccountRepository accountRepository;
    private final GitHubPullRequestService githubPrService;
    private final SovereignWorkerContextAssembler workerContextAssembler;

    public LocalAgyWorktreeExecutionEngine(
            LocalAgyCliClient agyClient,
            GitWorktreeExecutionManager worktreeManager,
            FileScopeEnforcer fileScopeEnforcer,
            LocalVerificationRunner verificationRunner,
            JulesSessionRepository sessionRepository,
            AccountRepository accountRepository,
            GitHubPullRequestService githubPrService) {
        this(agyClient, worktreeManager, fileScopeEnforcer, verificationRunner,
                sessionRepository, accountRepository, githubPrService, null);
    }

    @Autowired
    public LocalAgyWorktreeExecutionEngine(
            LocalAgyCliClient agyClient,
            GitWorktreeExecutionManager worktreeManager,
            FileScopeEnforcer fileScopeEnforcer,
            LocalVerificationRunner verificationRunner,
            JulesSessionRepository sessionRepository,
            AccountRepository accountRepository,
            GitHubPullRequestService githubPrService,
            @Autowired(required = false) SovereignWorkerContextAssembler workerContextAssembler) {
        this.agyClient = agyClient;
        this.worktreeManager = worktreeManager;
        this.fileScopeEnforcer = fileScopeEnforcer;
        this.verificationRunner = verificationRunner;
        this.sessionRepository = sessionRepository;
        this.accountRepository = accountRepository;
        this.githubPrService = githubPrService;
        this.workerContextAssembler = workerContextAssembler;
    }

    @Override
    public WorkerEngineType getEngineType() {
        return WorkerEngineType.LOCAL_AGY;
    }

    @Override
    public boolean supports(TaskEntity task) {
        return true;
    }

    @Override
    public WorkerDispatchResult dispatch(TaskEntity task, AccountEntity account, String mode) {
        return dispatch(task, account, mode, null);
    }

    @Override
    public WorkerDispatchResult dispatch(TaskEntity task, AccountEntity account, String mode, UUID existingSessionId) {
        UUID taskId = task.getId();
        log.info("LocalAgyWorktreeEngine: dispatching task {} [Cynefin: {}, Mode: {}, existingSessionId: {}]",
                taskId, task.getCynefinDomain(), mode, existingSessionId);

        // 1. Reuse canonical session by existingSessionId (or fallback pre-dispatched lookup), else create new
        JulesSessionEntity session = null;
        UUID worktreeToken = null;
        if (existingSessionId != null) {
            session = sessionRepository.findById(existingSessionId).orElse(null);
            if (session != null) {
                worktreeToken = extractWorktreeToken(session.getExternalSessionId());
                Instant now = Instant.now();
                session.setWorkerEngine("LOCAL_AGY");
                session.setExternalSessionId("local-agy-" + worktreeToken);
                if (account != null) {
                    session.setAccountId(account.getId());
                }
                session.setStatus("running");
                session.setBelnapStatus(BelnapStatus.NEITHER.name());
                session.setClosureReason(null);
                session.setClosedAt(null);
                session.setWorktreePath(null);
                session.setUpdatedAt(now);
                session.setLastProgressAt(now);
                JulesSessionEntity saved = sessionRepository.save(session);
                if (saved != null) {
                    session = saved;
                }
            }
        }
        if (session == null && existingSessionId == null) {
            List<JulesSessionEntity> existingSessions = sessionRepository.findByTaskId(taskId);
            if (existingSessions != null) {
                for (JulesSessionEntity s : existingSessions) {
                    if (("running".equalsIgnoreCase(s.getStatus()) || "queued".equalsIgnoreCase(s.getStatus()))
                            && s.getExternalSessionId() != null
                            && s.getExternalSessionId().startsWith("local-agy-")
                            && s.getWorktreePath() == null) {
                        try {
                            worktreeToken = UUID.fromString(s.getExternalSessionId().substring("local-agy-".length()));
                            session = s;
                            break;
                        } catch (IllegalArgumentException ignored) {
                        }
                    }
                }
            }
        }
        if (session == null || worktreeToken == null) {
            session = new JulesSessionEntity();
            session.setTaskId(taskId);
            if (account != null) {
                session.setAccountId(account.getId());
            }
            worktreeToken = UUID.randomUUID();
            session.setWorkerEngine("LOCAL_AGY");
            session.setExternalSessionId("local-agy-" + worktreeToken);
            session.setStatus("queued");
            session.setBelnapStatus(BelnapStatus.NEITHER.name());
            session.setCreatedAt(Instant.now());
            session.setUpdatedAt(Instant.now());
            session.setLastProgressAt(Instant.now());
            session = sessionRepository.save(session);
        }
        UUID sessionId = session.getId();

        Path baseRepo = null;
        Path worktreePath = null;
        DuhemQuineDetector antiLoopDetector = new DuhemQuineDetector();

        try {
            baseRepo = worktreeManager.resolveBaseRepository(task.getProject());
            String startingBranch = resolveStartingBranch(task);
            worktreePath = worktreeManager.createWorktree(worktreeToken, baseRepo, startingBranch);

            session.setWorktreePath(worktreePath.toString());
            session.setStatus("running");
            session.setLastProgressAt(Instant.now());
            sessionRepository.save(session);

            List<String> repoFiles = worktreeManager.listRepositoryFiles(worktreePath);
            String repoTreeBlock = buildRepositoryFileTreeBlock(repoFiles);
            java.util.List<String> declaredScope = new java.util.ArrayList<>(fileScopeEnforcer.parseDeclaredScope(task.getFileScope()));
            java.util.List<String> filesToRead = declaredScope.isEmpty()
                    ? selectGroundedFilesFromTree(task, repoFiles)
                    : declaredScope;
            String rawScopedContent = worktreeManager.readScopedFiles(worktreePath, filesToRead);
            String scopedFilesContent = repoTreeBlock.isEmpty()
                    ? rawScopedContent
                    : (rawScopedContent == null || rawScopedContent.isBlank() ? repoTreeBlock : repoTreeBlock + "\n\n" + rawScopedContent);

            // Mechanism #14 (D014/D010/D001): Assemble dynamic BARCAN role charter + Memorilla K=16 once before draft attempts
            String workerDoctrineContext = workerContextAssembler != null
                    ? workerContextAssembler.assemble(task, mode)
                    : "";

            // Multiple Drafts loop (up to 2 attempts, +1 if Dynamic Scope Expansion triggers)
            String reflectionFeedback = null;
            boolean success = false;
            String pullRequestUrl = null;
            int maxAttempts = 2;

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                log.info("Task {}: Generating draft #{} via Local agy CLI...", taskId, attempt);

                DeepSeekResponse response = (workerDoctrineContext != null && !workerDoctrineContext.isBlank())
                        ? agyClient.generateSolution(task, scopedFilesContent, account, reflectionFeedback, workerDoctrineContext)
                        : agyClient.generateSolution(task, scopedFilesContent, account, reflectionFeedback);

                // Dennett Dynamic Scope Expansion on SCOPE_INSUFFICIENT
                if (response.scopeStatus() == ScopeStatus.SCOPE_INSUFFICIENT) {
                    java.util.List<String> safeMissing = filterSafeDynamicScopePaths(response.missingFiles(), repoFiles);
                    if (!safeMissing.isEmpty() && maxAttempts < 3) {
                        log.info("Task {}: Dennett Dynamic Scope Expansion adding {} to scope within worktree", taskId, safeMissing);
                        for (String m : safeMissing) {
                            if (!declaredScope.contains(m)) {
                                declaredScope.add(m);
                            }
                            if (!filesToRead.contains(m)) {
                                filesToRead.add(m);
                            }
                        }
                        if (task.getFileScope() != null && !task.getFileScope().isBlank() && !"[]".equals(task.getFileScope().trim())) {
                            task.setFileScope(toJsonArrayString(declaredScope));
                        }
                        String expandedContent = worktreeManager.readScopedFiles(worktreePath, filesToRead);
                        scopedFilesContent = repoTreeBlock.isEmpty()
                                ? expandedContent
                                : (expandedContent == null || expandedContent.isBlank() ? repoTreeBlock : repoTreeBlock + "\n\n" + expandedContent);
                        reflectionFeedback = "Dynamic Scope Expansion (Dennett): The requested files " + safeMissing
                                + " are now permitted in your scope and loaded above (if they exist in the repository). "
                                + "Do NOT return SCOPE_INSUFFICIENT again. Output scope_status=SUFFICIENT with the complete file changes.";
                        maxAttempts = 3;
                        continue;
                    }
                    log.warn("Task {}: Local agy returned SCOPE_INSUFFICIENT. Missing files: {}",
                            taskId, response.missingFiles());
                    session.setStatus("scope_insufficient");
                    session.setBelnapStatus(BelnapStatus.NEITHER.name());
                    session.setClosureReason("SCOPE_INSUFFICIENT: missing " + response.missingFiles());
                    sessionRepository.save(session);
                    return WorkerDispatchResult.failed(sessionId, "SCOPE_INSUFFICIENT: " + response.missingFiles(), WorkerEngineType.LOCAL_AGY);
                }

                // Expand declaredScope for admissible companion product files created/modified in draft
                if (!declaredScope.isEmpty() && response.files() != null) {
                    boolean scopeExpanded = false;
                    for (var patch : response.files()) {
                        if (patch != null && patch.path() != null && isAdmissibleDynamicPath(patch.path())) {
                            String norm = fileScopeEnforcer.normalizePath(patch.path());
                            if (!declaredScope.contains(norm)) {
                                declaredScope.add(norm);
                                scopeExpanded = true;
                            }
                        }
                    }
                    if (scopeExpanded) {
                        task.setFileScope(toJsonArrayString(declaredScope));
                    }
                }

                // Apply surgical patch
                worktreeManager.applyPatches(worktreePath, response.files());

                // Epistemic Pulse: RAZ_SCOPE_VERIFIED (Deontic Gate D006)
                try {
                    fileScopeEnforcer.enforce(worktreePath, task);
                } catch (ExclusionaryReasonViolationException e) {
                    log.warn("Draft #{} violated Raz deontic scope: {}", attempt, e.getMessage());
                    reflectionFeedback = "Raz Deontic Gate breach: you modified files outside declared scope: " + e.getViolatingFiles()
                            + ". Declared scope is: " + e.getDeclaredScope();
                    continue;
                }

                // Epistemic Pulse: POPPER_TEST_RUNNING (Severe Test D008)
                VerificationResult vResult;
                if (task != null && (task.isWishlistCompiler() || task.isCarrier())) {
                    log.info("Task {}: Carrier/compiler task detected, skipping Docker Maven build", taskId);
                    vResult = VerificationResult.success(0, "Carrier/compiler task — skipped Maven build");
                } else {
                    vResult = verificationRunner.runVerification(worktreePath, task);
                }

                if (vResult.passed()) {
                    log.info("Task {}: draft #{} passed Popperian Severe Test!", taskId, attempt);
                    session.setSevereTestPassed(Boolean.TRUE);
                    success = true;
                    break;
                } else {
                    log.warn("Task {}: draft #{} failed Popperian verification: {}",
                            taskId, attempt, vResult.errorSignature());

                    // Duhem-Quine Anti-Looping check
                    if (antiLoopDetector.isLoopDetected(response.rawContent(), vResult.errorSignature())) {
                        log.warn("Task {}: Duhem-Quine semantic loop detected in agy drafts. Aborting reflection.", taskId);
                        session.setClosureReason("DUHEM_QUINE_LOOP_DETECTED: " + vResult.errorSignature());
                        break;
                    }

                    reflectionFeedback = "Popperian verification failed with signature: " + vResult.errorSignature()
                            + "\nOutput excerpt:\n" + truncateLogs(vResult.output(), 500);

                    // Clean worktree before next draft attempt
                    fileScopeEnforcer.rollbackWorktree(worktreePath);
                }
            }

            if (success) {
                String workerBranch = "worker/" + worktreeToken;
                worktreeManager.commit(worktreePath, "feat(" + (task.getTitle() != null ? task.getTitle() : "worker") + "): implement task " + taskId);

                try {
                    worktreeManager.verifyCommonHistoryWithBase(worktreePath, startingBranch);
                } catch (Exception orphanEx) {
                    log.error("Task {}: Orphan history detected before PR creation: {}", taskId, orphanEx.getMessage());
                    return failPublication(session, task, "pr_creation_failed",
                            "PR_CREATION_FAILED: " + orphanEx.getMessage());
                }

                try {
                    worktreeManager.push(worktreePath, workerBranch);
                } catch (Exception pushEx) {
                    log.error("Task {}: Git push failed for branch {}: {}", taskId, workerBranch, pushEx.getMessage());
                    return failPublication(session, task, "push_failed",
                            "PUSH_FAILED: " + pushEx.getMessage());
                }

                pullRequestUrl = openPullRequest(task, workerBranch, startingBranch);
                if (pullRequestUrl == null || pullRequestUrl.isBlank()) {
                    String err = "PR_CREATION_FAILED: Failed to open GitHub Pull Request for branch " + workerBranch;
                    log.error("LocalAgyWorktreeEngine: Task {} PR creation FAILED: {}", taskId, err);
                    return failPublication(session, task, "pr_creation_failed", err);
                }
                session.setPrUrl(pullRequestUrl);
                session.setStatus("pr_opened");
                session.setBelnapStatus(BelnapStatus.TRUE.name());
                session.setLastProgressAt(Instant.now());
                sessionRepository.save(session);

                log.info("LocalAgyWorktreeEngine: Task {} COMPLETED with PR: {}", taskId, pullRequestUrl);
                return WorkerDispatchResult.completed(sessionId, session.getExternalSessionId(), WorkerEngineType.LOCAL_AGY, pullRequestUrl);
            } else {
                session.setStatus("closed_no_code");
                session.setBelnapStatus(BelnapStatus.FALSE.name());
                session.setClosureReason("Failed Popperian severe tests after reflection");
                session.setClosedAt(Instant.now());
                sessionRepository.save(session);

                log.warn("LocalAgyWorktreeEngine: Task {} FALSIFIED after reflection", taskId);
                return WorkerDispatchResult.failed(sessionId, "Popperian severe test failed", WorkerEngineType.LOCAL_AGY);
            }

        } catch (Exception e) {
            log.error("LocalAgyWorktreeEngine: error executing task {}: {}", taskId, e.getMessage(), e);
            session.setStatus("closed_no_code");
            session.setBelnapStatus(BelnapStatus.FALSE.name());
            session.setClosureReason(e.getMessage());
            session.setClosedAt(Instant.now());
            sessionRepository.save(session);
            return WorkerDispatchResult.failed(sessionId, e.getMessage(), WorkerEngineType.LOCAL_AGY);
        } finally {
            // Guaranteed teardown in finally block (Anti-Freeze invariant)
            if (baseRepo != null && worktreePath != null) {
                worktreeManager.removeWorktree(baseRepo, worktreePath);
            }
        }
    }

    @Override
    public WorkerPollResult poll(UUID sessionId) {
        Optional<JulesSessionEntity> opt = sessionRepository.findById(sessionId);
        if (opt.isEmpty()) {
            return WorkerPollResult.failed(sessionId, "Session not found: " + sessionId);
        }
        JulesSessionEntity session = opt.get();
        String status = session.getStatus();
        BelnapStatus belnap = BelnapStatus.fromString(session.getBelnapStatus());

        if (belnap.isSuccess() || "pr_opened".equalsIgnoreCase(status) || "completed".equalsIgnoreCase(status)) {
            return WorkerPollResult.success(sessionId, session.getPrUrl());
        }
        if (belnap.isFalsified()
                || "closed_no_code".equalsIgnoreCase(status)
                || "failed".equalsIgnoreCase(status)
                || "push_failed".equalsIgnoreCase(status)
                || "pr_creation_failed".equalsIgnoreCase(status)) {
            return WorkerPollResult.failed(sessionId, session.getClosureReason());
        }
        if (belnap.isConflict() || "git_conflict_detected".equalsIgnoreCase(status)) {
            return WorkerPollResult.conflict(sessionId, session.getClosureReason());
        }
        return WorkerPollResult.inProgress(sessionId, status);
    }

    @Override
    public void cancel(UUID sessionId, String reason) {
        Optional<JulesSessionEntity> opt = sessionRepository.findById(sessionId);
        if (opt.isPresent()) {
            JulesSessionEntity session = opt.get();
            session.setStatus("cancelled");
            session.setClosureReason(reason);
            session.setClosedAt(Instant.now());
            sessionRepository.save(session);
        }
    }

    private WorkerDispatchResult failPublication(
            JulesSessionEntity session,
            TaskEntity task,
            String failureStatus,
            String errorMessage) {
        if (task.getProject() != null) {
            worktreeManager.resyncMirrorWithOriginMain(task.getProject());
        }
        Instant now = Instant.now();
        session.setPrUrl(null);
        session.setStatus(failureStatus);
        session.setBelnapStatus(BelnapStatus.FALSE.name());
        session.setClosureReason(errorMessage);
        session.setClosedAt(now);
        session.setUpdatedAt(now);
        sessionRepository.save(session);
        return WorkerDispatchResult.failed(session.getId(), errorMessage, WorkerEngineType.LOCAL_AGY);
    }

    private String resolveStartingBranch(TaskEntity task) {
        return (task.getProject() != null && task.getProject().getDefaultBranch() != null)
                ? task.getProject().getDefaultBranch()
                : "main";
    }

    private String openPullRequest(TaskEntity task, String workerBranch, String baseBranch) {
        if (task.getProject() == null || task.getProject().getName() == null) {
            return null;
        }
        try {
            String rawTitle = task.getTitle() != null ? task.getTitle() : "task " + task.getId();
            if (rawTitle.length() > 200) {
                rawTitle = rawTitle.substring(0, 197) + "...";
            }
            String title = "feat: " + rawTitle;
            String body = "Autonomous sovereign worker PR for task " + task.getId() + "\n\n"
                    + "Description:\n" + truncateLogs(task.getDescription(), 12000) + "\n\n"
                    + "Verified by LocalVerificationRunner (Semaphore(1), D008). Engine: LOCAL_AGY.";

            var prOpt =
                    githubPrService.createPullRequest(task.getProject(), workerBranch, baseBranch, title, body);

            return prOpt.map(GitHubPullRequestService.GitHubPullRequest::url).orElse(null);
        } catch (Exception e) {
            log.warn("Failed to create GitHub PR for task {}: {}", task.getId(), e.getMessage());
            return null;
        }
    }

    private String buildRepositoryFileTreeBlock(List<String> repoFiles) {
        if (repoFiles == null || repoFiles.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("### REPOSITORY FILE TREE (git ls-files вЂ” use ONLY real package/directory paths from this tree):\n");
        int count = 0;
        for (String f : repoFiles) {
            if (count >= 120) {
                sb.append("... (truncated)\n");
                break;
            }
            sb.append("- ").append(f).append("\n");
            count++;
        }
        return sb.toString();
    }

    private java.util.List<String> selectGroundedFilesFromTree(TaskEntity task, List<String> repoFiles) {
        if (repoFiles == null || repoFiles.isEmpty() || task == null) {
            return java.util.List.of();
        }
        String text = ((task.getTitle() != null ? task.getTitle() : "") + " "
                + (task.getDescription() != null ? task.getDescription() : "")).toLowerCase(java.util.Locale.ROOT);
        java.util.List<String> selected = new java.util.ArrayList<>();
        if (repoFiles.contains("pom.xml")) {
            selected.add("pom.xml");
        }
        for (String rel : repoFiles) {
            int slash = rel.lastIndexOf('/');
            String base = (slash >= 0 ? rel.substring(slash + 1) : rel).toLowerCase(java.util.Locale.ROOT);
            String stem = base.contains(".") ? base.substring(0, base.indexOf('.')) : base;
            if (stem.length() >= 4 && text.contains(stem)) {
                if (!selected.contains(rel)) {
                    selected.add(rel);
                }
            } else {
                for (String token : stem.split("(?=[A-Z])|[_\\-]+")) {
                    if (token.length() >= 5 && text.contains(token.toLowerCase(java.util.Locale.ROOT))) {
                        if (!selected.contains(rel)) {
                            selected.add(rel);
                        }
                        break;
                    }
                }
            }
            if (selected.size() >= 10) {
                break;
            }
        }
        return selected;
    }

    private java.util.List<String> filterSafeDynamicScopePaths(List<String> requested, List<String> repoFiles) {
        if (requested == null || requested.isEmpty()) {
            return java.util.List.of();
        }
        java.util.List<String> safe = new java.util.ArrayList<>();
        for (String raw : requested) {
            if (raw == null || raw.isBlank()) continue;
            String norm = fileScopeEnforcer.normalizePath(raw);
            if (isAdmissibleDynamicPath(norm) && !safe.contains(norm)) {
                safe.add(norm);
            }
            // Also match by filename in repoFiles if worker guessed wrong directory prefix
            int slash = norm.lastIndexOf('/');
            String baseName = slash >= 0 ? norm.substring(slash + 1) : norm;
            if (repoFiles != null && !baseName.isEmpty()) {
                for (String rf : repoFiles) {
                    if (rf.endsWith("/" + baseName) || rf.equals(baseName)) {
                        if (isAdmissibleDynamicPath(rf) && !safe.contains(rf)) {
                            safe.add(rf);
                        }
                    }
                }
            }
        }
        return safe;
    }

    private boolean isAdmissibleDynamicPath(String path) {
        if (path == null || path.isBlank()) return false;
        String norm = fileScopeEnforcer.normalizePath(path);
        if (norm.contains("..") || norm.startsWith(".github/") || norm.startsWith(".eneik/")
                || norm.startsWith(".env") || norm.contains("com/eneik/production/")) {
            return false;
        }
        return norm.startsWith("src/") || norm.startsWith("frontend/") || norm.startsWith("backend/")
                || norm.startsWith("docs/") || norm.startsWith("tests/") || norm.startsWith("design/")
                || norm.equals("pom.xml") || norm.equals("package.json") || norm.equals("playwright.config.ts");
    }

    private String toJsonArrayString(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("\"").append(items.get(i).replace("\"", "\\\"")).append("\"");
        }
        sb.append("]");
        return sb.toString();
    }

    private String truncateLogs(String output, int maxChars) {
        if (output == null) return "";
        if (output.length() <= maxChars) return output;
        return output.substring(output.length() - maxChars);
    }

    private static UUID extractWorktreeToken(String externalSessionId) {
        if (externalSessionId != null) {
            for (String prefix : List.of("local-agy-", "deepseek-", "sovereign-")) {
                if (externalSessionId.startsWith(prefix)) {
                    try {
                        return UUID.fromString(externalSessionId.substring(prefix.length()));
                    } catch (IllegalArgumentException ignored) {
                        return UUID.randomUUID();
                    }
                }
            }
        }
        return UUID.randomUUID();
    }
}
