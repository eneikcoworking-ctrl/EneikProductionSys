package com.eneik.production.services.worker.agy;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.ProjectFlowService;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.worker.BelnapStatus;
import com.eneik.production.services.worker.SovereignSessionResolver;
import com.eneik.production.services.worker.SovereignWorkerContextAssembler;
import com.eneik.production.services.worker.WorkerDispatchResult;
import com.eneik.production.services.worker.WorkerEngineType;
import com.eneik.production.services.worker.WorkerExecutionEngine;
import com.eneik.production.services.worker.WorkerPollResult;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.deepseek.ScopeStatus;
import com.eneik.production.services.compiler.ContractSkeletonExtractor;
import com.eneik.production.services.worker.verification.DuhemQuineDetector;
import com.eneik.production.services.worker.verification.FailureDigestFormatter;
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
    @Autowired(required = false)
    private TaskRepository taskRepository;
    @Autowired(required = false)
    private com.eneik.production.services.verification.FactoryRecordService factoryRecordService;

    public void setFactoryRecordService(com.eneik.production.services.verification.FactoryRecordService factoryRecordService) {
        this.factoryRecordService = factoryRecordService;
    }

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

        // 1. Resolve canonical session by existingSessionId or create a fresh session
        SovereignSessionResolver.ResolvedSession resolved = SovereignSessionResolver.resolveOrCreateSession(
                sessionRepository, taskId, account, existingSessionId, "LOCAL_AGY", "local-agy-");
        JulesSessionEntity session = resolved.session();
        UUID worktreeToken = resolved.worktreeToken();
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
            boolean descriptionAlreadyHasSkeleton = task.getDescription() != null
                    && task.getDescription().contains("### 1-HOP CONTRACT SKELETON");
            String skeletonBlock = "";
            if (!descriptionAlreadyHasSkeleton) {
                ContractSkeletonExtractor.OneHopContractResult oneHop =
                        ContractSkeletonExtractor.extractForWorkspace(worktreePath, filesToRead, filesToRead);
                skeletonBlock = oneHop != null ? oneHop.skeletonBlock() : "";
            }
            StringBuilder contextBuilder = new StringBuilder();
            if (!repoTreeBlock.isEmpty()) {
                contextBuilder.append(repoTreeBlock);
            }
            if (skeletonBlock != null && !skeletonBlock.isBlank()) {
                if (!contextBuilder.isEmpty()) contextBuilder.append("\n\n");
                contextBuilder.append(skeletonBlock);
            }
            if (rawScopedContent != null && !rawScopedContent.isBlank()) {
                if (!contextBuilder.isEmpty()) contextBuilder.append("\n\n");
                contextBuilder.append(rawScopedContent);
            }
            String scopedFilesContent = contextBuilder.toString();

            // Mechanism #14 (D014/D010/D001): Assemble dynamic BARCAN role charter + Memorilla K=16 once before draft attempts
            String workerDoctrineContext = workerContextAssembler != null
                    ? workerContextAssembler.assemble(task, mode)
                    : "";

            // Multiple Drafts loop (strictly capped at 2 attempts; attempt #2 escalates model one rung)
            String reflectionFeedback = null;
            boolean success = false;
            String pullRequestUrl = null;
            int maxAttempts = 2;
            int baseTaskAttempt = LocalAgyCliClient.resolveTaskAttempt(task);

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                int effectiveAttempt = Math.max(attempt, baseTaskAttempt);
                if (task != null) {
                    com.fasterxml.jackson.databind.node.ObjectNode payloadNode =
                            (task.getPayload() instanceof com.fasterxml.jackson.databind.node.ObjectNode existing)
                                    ? existing
                                    : new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
                    payloadNode.put("attempt_number", effectiveAttempt);
                    task.setPayload(payloadNode);
                }
                log.info("Task {}: Generating draft #{} (effectiveAttempt={}) via Local agy CLI...", taskId, attempt, effectiveAttempt);

                DeepSeekResponse response = (workerDoctrineContext != null && !workerDoctrineContext.isBlank())
                        ? agyClient.generateSolution(task, scopedFilesContent, account, reflectionFeedback, workerDoctrineContext)
                        : agyClient.generateSolution(task, scopedFilesContent, account, reflectionFeedback);

                recordTokenUsage(session, account, response);

                // Dennett Dynamic Scope Expansion on SCOPE_INSUFFICIENT (within strict 2-attempt ceiling)
                if (response.scopeStatus() == ScopeStatus.SCOPE_INSUFFICIENT) {
                    java.util.List<String> safeMissing = filterSafeDynamicScopePaths(response.missingFiles(), repoFiles);
                    if (!safeMissing.isEmpty() && attempt < maxAttempts) {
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

                // Pass 3 (Stage 1): Capture any .eneik/records/* into Factory DB and clean worktree
                // BEFORE Raz FileScopeEnforcer runs, eliminating the gate-vs-scope conflict permanently.
                if (factoryRecordService != null) {
                    factoryRecordService.captureAndCleanWorktreeRecords(worktreePath, task, sessionId);
                }

                // Epistemic Pulse: RAZ_SCOPE_VERIFIED (Deontic Gate D006)
                try {
                    fileScopeEnforcer.enforce(worktreePath, task);
                } catch (ExclusionaryReasonViolationException e) {
                    log.warn("Draft #{} violated Raz deontic gate: {}", attempt, e.getMessage());
                    reflectionFeedback = e.getMessage() != null && e.getMessage().contains("READ_ONLY_TEST_LOCK")
                            ? e.getMessage()
                            : "Raz Deontic Gate breach: you modified files outside declared scope: " + e.getViolatingFiles()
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
                    if (factoryRecordService != null && !(task != null && (task.isWishlistCompiler() || task.isCarrier()))) {
                        factoryRecordService.recordVerificationEvidence(task, sessionId, vResult, null);
                    }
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

                    reflectionFeedback = "Popperian verification failed (Observation-Masked Failure Digest):\n"
                            + FailureDigestFormatter.format(
                                    vResult.output(),
                                    vResult.errorSignature(),
                                    task != null ? task.getDescription() : null);

                    // Clean worktree before next draft attempt
                    fileScopeEnforcer.rollbackWorktree(worktreePath);
                }
            }

            if (success) {
                if (task != null && task.isWishlistCompiler()) {
                    boolean persisted = ProjectFlowService.persistCompilerPlanFromWorktree(worktreePath, task, taskRepository);
                    fileScopeEnforcer.rollbackWorktree(worktreePath);
                    if (!persisted) {
                        return failPublication(session, task, "closed_no_code",
                                "COMPILER_PLAN_MISSING: no task-plan JSON produced in worktree");
                    }
                    session.setPrUrl(null);
                    session.setStatus("pr_opened");
                    session.setBelnapStatus(BelnapStatus.TRUE.name());
                    session.setLastProgressAt(Instant.now());
                    sessionRepository.save(session);
                    log.info("LocalAgyWorktreeEngine: Compiler task {} COMPLETED into factory DB (zero product-repo commit)", taskId);
                    return WorkerDispatchResult.completed(sessionId, session.getExternalSessionId(), WorkerEngineType.LOCAL_AGY, null);
                }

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
            if (norm == null) {
                norm = raw.replace('\\', '/').trim();
            }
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

    private void recordTokenUsage(JulesSessionEntity session, AccountEntity account, DeepSeekResponse response) {
        if (session == null || response == null) {
            return;
        }
        int addedCached = Math.max(0, response.cachedTokens());
        int addedPrompt = Math.max(0, response.promptTokens());
        int addedCompletion = Math.max(0, response.completionTokens());
        int prevCached = session.getCachedTokens() != null ? Math.max(0, session.getCachedTokens()) : 0;
        int prevPrompt = session.getPromptTokens() != null ? Math.max(0, session.getPromptTokens()) : 0;
        int prevCompletion = session.getCompletionTokens() != null ? Math.max(0, session.getCompletionTokens()) : 0;

        session.setCachedTokens(prevCached + addedCached);
        session.setPromptTokens(prevPrompt + addedPrompt);
        session.setCompletionTokens(prevCompletion + addedCompletion);
        if (response.modelName() != null && !response.modelName().isBlank()) {
            session.setModelName(response.modelName());
        }
        sessionRepository.save(session);

        long addedBillable = (long) addedPrompt + addedCompletion;
        if (account != null && accountRepository != null && addedBillable > 0) {
            account.setTokensUsedToday(account.getTokensUsedToday() + addedBillable);
            accountRepository.save(account);
        }
    }

    private boolean isAdmissibleDynamicPath(String path) {
        if (path == null || path.isBlank()) return false;
        String norm = fileScopeEnforcer.normalizePath(path);
        if (norm == null) {
            norm = path.replace('\\', '/').trim();
        }
        if (norm.contains("..") || norm.startsWith(".github/") || norm.startsWith(".eneik/")
                || norm.startsWith(".env") || norm.contains("com/eneik/production/")) {
            return false;
        }
        return norm.startsWith("src/") || norm.startsWith("app/") || norm.startsWith("frontend/")
                || norm.startsWith("backend/") || norm.startsWith("docs/") || norm.startsWith("tests/")
                || norm.startsWith("design/") || norm.equals("pom.xml") || norm.equals("package.json")
                || norm.equals("playwright.config.ts") || norm.equals("Dockerfile")
                || norm.equals("docker-compose.yml") || norm.equals("requirements.txt")
                || norm.equals("pyproject.toml") || norm.equals("pytest.ini") || norm.equals("README.md");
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
}
