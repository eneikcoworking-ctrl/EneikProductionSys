package com.eneik.production.services.worker;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.ProjectFlowService;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.worker.deepseek.DeepSeekApiClient;
import com.eneik.production.services.worker.deepseek.DeepSeekBudgetGuardClient;
import com.eneik.production.services.worker.deepseek.DeepSeekOutputTruncatedException;
import com.eneik.production.services.worker.deepseek.DeepSeekQuotaExhaustedException;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.deepseek.PatchOperation;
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

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Sovereign DeepSeek Worktree Execution Engine (Phases 2-3).
 * Embodies Daniel Dennett's Autonomy Mechanisms:
 * - Multiple Drafts Selection (competitive draft evaluation)
 * - Homuncular Blind Arbiter & Popperian Severe Tests (D008)
 * - Duhem-Quine Anti-Looping & SCOPE_INSUFFICIENT Escalation
 * - Cranes, not Skyhooks (Account & Quota Homeostasis)
 * - Center of Narrative Gravity (Epistemic Pulse Tracking)
 */
@Service
public class DeepSeekWorktreeExecutionEngine implements WorkerExecutionEngine {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekWorktreeExecutionEngine.class);
    private static final int BASE_DRAFT_ATTEMPTS = 2;
    private static final int MAX_DRAFT_ATTEMPTS = 4;
    private static final int MAX_READ_ONLY_CONTEXT_EXPANSION_FILES = 12;

    private final DeepSeekApiClient deepSeekClient;
    private final GitWorktreeExecutionManager worktreeManager;
    private final FileScopeEnforcer fileScopeEnforcer;
    private final LocalVerificationRunner verificationRunner;
    private final JulesSessionRepository sessionRepository;
    private final AccountRepository accountRepository;
    private final GitHubPullRequestService githubPrService;
    private final SovereignWorkerContextAssembler workerContextAssembler;
    private final DeepSeekBudgetGuardClient budgetGuardClient;
    @Autowired(required = false)
    private TaskRepository taskRepository;
    @Autowired(required = false)
    private com.eneik.production.services.verification.FactoryRecordService factoryRecordService;

    public void setFactoryRecordService(com.eneik.production.services.verification.FactoryRecordService factoryRecordService) {
        this.factoryRecordService = factoryRecordService;
    }

    public DeepSeekWorktreeExecutionEngine(
            DeepSeekApiClient deepSeekClient,
            GitWorktreeExecutionManager worktreeManager,
            FileScopeEnforcer fileScopeEnforcer,
            LocalVerificationRunner verificationRunner,
            JulesSessionRepository sessionRepository,
            AccountRepository accountRepository,
            GitHubPullRequestService githubPrService) {
        this(deepSeekClient, worktreeManager, fileScopeEnforcer, verificationRunner,
                sessionRepository, accountRepository, githubPrService, null, null);
    }

    public DeepSeekWorktreeExecutionEngine(
            DeepSeekApiClient deepSeekClient,
            GitWorktreeExecutionManager worktreeManager,
            FileScopeEnforcer fileScopeEnforcer,
            LocalVerificationRunner verificationRunner,
            JulesSessionRepository sessionRepository,
            AccountRepository accountRepository,
            GitHubPullRequestService githubPrService,
            SovereignWorkerContextAssembler workerContextAssembler) {
        this(deepSeekClient, worktreeManager, fileScopeEnforcer, verificationRunner,
                sessionRepository, accountRepository, githubPrService, workerContextAssembler, null);
    }

    @Autowired
    public DeepSeekWorktreeExecutionEngine(
            DeepSeekApiClient deepSeekClient,
            GitWorktreeExecutionManager worktreeManager,
            FileScopeEnforcer fileScopeEnforcer,
            LocalVerificationRunner verificationRunner,
            JulesSessionRepository sessionRepository,
            AccountRepository accountRepository,
            GitHubPullRequestService githubPrService,
            @Autowired(required = false) SovereignWorkerContextAssembler workerContextAssembler,
            @Autowired(required = false) DeepSeekBudgetGuardClient budgetGuardClient) {
        this.deepSeekClient = deepSeekClient;
        this.worktreeManager = worktreeManager;
        this.fileScopeEnforcer = fileScopeEnforcer;
        this.verificationRunner = verificationRunner;
        this.sessionRepository = sessionRepository;
        this.accountRepository = accountRepository;
        this.githubPrService = githubPrService;
        this.workerContextAssembler = workerContextAssembler;
        this.budgetGuardClient = budgetGuardClient;
    }

    @Override
    public WorkerEngineType getEngineType() {
        return WorkerEngineType.DEEPSEEK_WORKTREE;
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
        log.info("DeepSeekWorktreeEngine: dispatching task {} [Cynefin: {}, Mode: {}, existingSessionId: {}]",
                taskId, task.getCynefinDomain(), mode, existingSessionId);

        // 1. Resolve canonical session by existingSessionId or create a fresh session
        SovereignSessionResolver.ResolvedSession resolved = SovereignSessionResolver.resolveOrCreateSession(
                sessionRepository, taskId, account, existingSessionId, "DEEPSEEK_WORKTREE", "deepseek-");
        JulesSessionEntity session = resolved.session();
        UUID worktreeToken = resolved.worktreeToken();
        UUID sessionId = session.getId();

        Path baseRepo = null;
        Path worktreePath = null;
        DuhemQuineDetector antiLoopDetector = new DuhemQuineDetector();

        try {
            // Epistemic Pulse: WORKTREE_READY
            baseRepo = worktreeManager.resolveBaseRepository(task.getProject());
            String startingBranch = resolveStartingBranch(task);
            worktreePath = worktreeManager.createWorktree(taskId, baseRepo, startingBranch);

            session.setWorktreePath(worktreePath.toString());
            session.setStatus("running");
            session.setLastProgressAt(Instant.now());
            sessionRepository.save(session);

            // Mechanism #13 (4B): Ground prompt with actual repository file tree (git ls-files)
            List<String> repoFiles = worktreeManager.listRepositoryFiles(worktreePath);
            if (repoFiles == null) {
                repoFiles = List.of();
            }
            String repoTreeBlock = buildRepositoryFileTreeBlock(repoFiles);
            List<String> parsedDeclaredScope = fileScopeEnforcer.parseDeclaredScope(task.getFileScope());
            List<String> declaredScope = new ArrayList<>(parsedDeclaredScope != null ? parsedDeclaredScope : List.of());
            String rawScopedContent = worktreeManager.readScopedFiles(worktreePath, declaredScope);
            boolean descriptionAlreadyHasSkeleton = task.getDescription() != null
                    && task.getDescription().contains("### 1-HOP CONTRACT SKELETON");
            String skeletonBlock = "";
            if (!descriptionAlreadyHasSkeleton) {
                ContractSkeletonExtractor.OneHopContractResult oneHop =
                        ContractSkeletonExtractor.extractForWorkspace(worktreePath, declaredScope, declaredScope);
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

            // Multiple Drafts loop (base 2 attempts, bounded to <= 3 with at most 1 greenfield retry)
            String reflectionFeedback = null;
            String failureReason = null;
            boolean success = false;
            String pullRequestUrl = null;
            boolean greenfieldRetryUsed = false;
            boolean contextExpansionUsed = false;
            boolean scopeExpanded = false;
            int maxAttempts = BASE_DRAFT_ATTEMPTS;

            int baseTaskAttempt = FileScopeEnforcer.resolveEffectiveAttempt(task);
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
                log.info("Task {}: Generating draft #{} (effectiveAttempt={}) via DeepSeek API...", taskId, attempt, effectiveAttempt);

                // Epistemic Pulse: DEEPSEEK_GENERATING
                DeepSeekResponse response;
                try {
                    if (workerDoctrineContext != null && !workerDoctrineContext.isBlank()) {
                        response = deepSeekClient.generateSolution(task, scopedFilesContent, account, reflectionFeedback, workerDoctrineContext);
                    } else {
                        response = deepSeekClient.generateSolution(task, scopedFilesContent, account, reflectionFeedback);
                    }
                } catch (DeepSeekQuotaExhaustedException e) {
                    log.error("DeepSeek quota exhausted during draft #{}: {}", attempt, e.getMessage());
                    throw e; // Caught upstream by WorkerExecutionRouter for Cranes homeostasis
                } catch (DeepSeekOutputTruncatedException e) {
                    if (attempt < maxAttempts) {
                        log.warn("Task {}: DeepSeek output truncated on draft #{}/{} (model={}, finish_reason={}, completionTokens={}); retrying with compact patch directive",
                                taskId, attempt, maxAttempts, e.getModel(), e.getFinishReason(), e.getCompletionTokens());
                        reflectionFeedback = "Previous JSON response was truncated at the token limit. "
                                + "Prefer compact search_replace patch blocks (mode=\"PATCH_BLOCKS\") instead of rewriting full files, "
                                + "and keep rationale concise.";
                        session.setLastProgressAt(Instant.now());
                        continue;
                    }
                    log.warn("Task {}: DeepSeek output truncated on final draft #{}/{}; propagating failure",
                            taskId, attempt, maxAttempts);
                    throw e;
                }

                // Update token accounting
                recordTokenUsage(session, account, response);

                // Duhem-Quine check 1: Scope Insufficient escalation & Mechanism #13 (4B) cross-stack classification
                if (response.scopeStatus() == ScopeStatus.SCOPE_INSUFFICIENT) {
                    boolean poisonedCrossStack = isCrossStackPoisonedScope(response.missingFiles(), repoFiles, declaredScope);
                    boolean allMissingNonExistent = areAllMissingFilesAbsent(response.missingFiles(), repoFiles);

                    if (!poisonedCrossStack && !contextExpansionUsed) {
                        List<String> existingMissingPaths = resolveExistingRepoPaths(response.missingFiles(), repoFiles);
                        if (!existingMissingPaths.isEmpty()) {
                            String expandedContent = worktreeManager.readScopedFiles(worktreePath, existingMissingPaths);
                            if (expandedContent != null && !expandedContent.isBlank()) {
                                scopedFilesContent = scopedFilesContent.isBlank()
                                        ? expandedContent
                                        : scopedFilesContent + "\n\n" + expandedContent;
                            }
                            contextExpansionUsed = true;
                            maxAttempts = MAX_DRAFT_ATTEMPTS;
                            reflectionFeedback = "Read-only context expansion: the requested existing repository files "
                                    + existingMissingPaths + " have been added to the context as read-only reference "
                                    + "(write scope is unchanged). Implement the task within the declared write scope "
                                    + "and return scope_status=\"SUFFICIENT\". Do NOT return SCOPE_INSUFFICIENT again.";
                            session.setLastProgressAt(Instant.now());
                            log.info("Task {}: SCOPE_INSUFFICIENT on draft #{} for existing files {}; "
                                    + "loaded read-only context and executing bounded 1-step retry (maxAttempts={})",
                                    taskId, attempt, existingMissingPaths, maxAttempts);
                            continue;
                        }
                    }

                    // Mechanism #24 (WO #22, D002/D008/D013) & WO #52: Bounded 1-step greenfield retry when non-existent
                    // same-stack files are reported missing (including mixed existing + greenfield lists after
                    // read-only context expansion). Strictly forbidden when Mechanism #13 (4B) flags cross-stack poisoning.
                    List<String> nonExistentMissingPaths = resolveNonExistentMissingPaths(response.missingFiles(), repoFiles);
                    boolean nonExistentPoisonedCrossStack = isCrossStackPoisonedScope(
                            nonExistentMissingPaths, repoFiles, declaredScope);
                    if (!poisonedCrossStack && !nonExistentPoisonedCrossStack && !greenfieldRetryUsed) {
                        List<String> safeGreenfieldPaths = filterSafeGreenfieldPaths(nonExistentMissingPaths);
                        if (!safeGreenfieldPaths.isEmpty()) {
                            greenfieldRetryUsed = true;
                            maxAttempts = MAX_DRAFT_ATTEMPTS;
                            if (!declaredScope.isEmpty()) {
                                for (String safePath : safeGreenfieldPaths) {
                                    if (!declaredScope.contains(safePath)) {
                                        declaredScope.add(safePath);
                                        scopeExpanded = true;
                                    }
                                }
                            }
                            reflectionFeedback = "Greenfield creation retry: the requested files " + safeGreenfieldPaths
                                    + " do not exist yet in the repository because this task creates them from scratch. "
                                    + "Create them from scratch with full implementation content and return "
                                    + "scope_status=\"SUFFICIENT\". Do NOT return SCOPE_INSUFFICIENT again.";
                            session.setLastProgressAt(Instant.now());
                            log.info("Task {}: Greenfield SCOPE_INSUFFICIENT (NON_EXISTENT_FILES) on draft #{} for {}; "
                                    + "admitting safe paths and executing bounded 1-step greenfield retry (maxAttempts={})",
                                    taskId, attempt, safeGreenfieldPaths, maxAttempts);
                            continue;
                        }
                    }

                    boolean isPoisoned = poisonedCrossStack || nonExistentPoisonedCrossStack;
                    String reason;
                    if (isPoisoned) {
                        reason = "POISONED_CROSS_STACK_SCOPE_INSUFFICIENT: missing foreign-stack files "
                                + response.missingFiles() + " do not exist in repository";
                        session.setBelnapStatus(BelnapStatus.FALSE.name());
                    } else if (allMissingNonExistent) {
                        reason = "SCOPE_INSUFFICIENT (NON_EXISTENT_FILES): missing " + response.missingFiles();
                        session.setBelnapStatus(BelnapStatus.NEITHER.name());
                    } else {
                        reason = "SCOPE_INSUFFICIENT: missing " + response.missingFiles();
                        session.setBelnapStatus(BelnapStatus.NEITHER.name());
                    }
                    log.warn("Task {}: DeepSeek returned {}. Missing files: {}",
                            taskId, isPoisoned ? "POISONED_CROSS_STACK_SCOPE_INSUFFICIENT" : "SCOPE_INSUFFICIENT",
                            response.missingFiles());
                    session.setStatus("scope_insufficient");
                    session.setClosureReason(reason);
                    session.setClosedAt(Instant.now());
                    session.setUpdatedAt(Instant.now());
                    sessionRepository.save(session);
                    return WorkerDispatchResult.failed(sessionId, reason, WorkerEngineType.DEEPSEEK_WORKTREE);
                }

                // Apply surgical patch with rollback and reflective retry on search-block mismatch
                String patchError = applyPatchesWithRollback(worktreePath, response.files());
                if (patchError != null) {
                    String patchErrorSignature = "PATCH_APPLY_ERROR:" + truncateLogs(patchError, 200);
                    log.warn("Task {}: draft #{}/{} failed to apply patches: {}",
                            taskId, attempt, maxAttempts, patchError);
                    if (antiLoopDetector.isLoopDetected(response.rawContent(), patchErrorSignature)) {
                        log.warn("Task {}: Duhem-Quine semantic loop detected on patch apply. Aborting reflection.", taskId);
                        failureReason = "DUHEM_QUINE_LOOP_DETECTED: " + patchErrorSignature;
                        session.setClosureReason(failureReason);
                        break;
                    }
                    failureReason = "PATCH_APPLY_FAILED: " + patchError;
                    reflectionFeedback = "Patch application failed: " + patchError
                            + "\nAdjust the search anchor to match the exact current file content from the repository context, "
                            + "or provide a full file replacement (content) instead of a search_replace block.";
                    session.setLastProgressAt(Instant.now());
                    continue;
                }
                failureReason = null;

                // Pass 3 (Stage 1): Capture any .eneik/records/* into Factory DB and clean worktree
                // BEFORE Raz FileScopeEnforcer runs, eliminating the gate-vs-scope conflict permanently.
                if (factoryRecordService != null) {
                    factoryRecordService.captureAndCleanWorktreeRecords(worktreePath, task, sessionId);
                }

                // Epistemic Pulse: RAZ_SCOPE_VERIFIED (Deontic Gate D006)
                try {
                    if (scopeExpanded) {
                        fileScopeEnforcer.enforce(worktreePath, task, declaredScope);
                    } else {
                        fileScopeEnforcer.enforce(worktreePath, task);
                    }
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
                        log.warn("Task {}: Duhem-Quine semantic loop detected. Aborting reflection to conserve resources.", taskId);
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
                        String err = "COMPILER_PLAN_MISSING: no task-plan JSON produced in worktree";
                        session.setStatus("closed_no_code");
                        session.setBelnapStatus(BelnapStatus.FALSE.name());
                        session.setClosureReason(err);
                        session.setClosedAt(Instant.now());
                        session.setUpdatedAt(Instant.now());
                        sessionRepository.save(session);
                        return WorkerDispatchResult.failed(sessionId, err, WorkerEngineType.DEEPSEEK_WORKTREE);
                    }
                    session.setPrUrl(null);
                    session.setStatus("pr_opened");
                    session.setBelnapStatus(BelnapStatus.TRUE.name());
                    session.setLastProgressAt(Instant.now());
                    sessionRepository.save(session);
                    log.info("DeepSeekWorktreeEngine: Compiler task {} COMPLETED into factory DB (zero product-repo commit)", taskId);
                    return WorkerDispatchResult.completed(sessionId, session.getExternalSessionId(), WorkerEngineType.DEEPSEEK_WORKTREE, null);
                }

                // Epistemic Pulse: PR_OPENED (Mechanism #13, 4A: strictly honest PR publication, zero simulacra)
                String workerBranch = "worker/" + taskId;
                worktreeManager.commit(worktreePath, "feat(" + (task.getTitle() != null ? task.getTitle() : "worker") + "): implement task " + taskId);

                // Verify HEAD shares common ancestry with origin/<startingBranch> (reject orphan commits before push/PR)
                try {
                    worktreeManager.verifyCommonHistoryWithBase(worktreePath, startingBranch);
                } catch (Exception orphanEx) {
                    log.error("Task {}: Orphan history detected before PR creation: {}", taskId, orphanEx.getMessage());
                    if (task.getProject() != null) {
                        worktreeManager.resyncMirrorWithOriginMain(task.getProject());
                    }
                    String err = "PR_CREATION_FAILED: " + orphanEx.getMessage();
                    session.setPrUrl(null);
                    session.setStatus("pr_creation_failed");
                    session.setBelnapStatus(BelnapStatus.FALSE.name());
                    session.setClosureReason(err);
                    session.setClosedAt(Instant.now());
                    session.setUpdatedAt(Instant.now());
                    sessionRepository.save(session);
                    return WorkerDispatchResult.failed(sessionId, err, WorkerEngineType.DEEPSEEK_WORKTREE);
                }

                // Push MUST succeed; never swallow push failure
                worktreeManager.push(worktreePath, workerBranch);

                PrOpenOutcome prOutcome = openPullRequest(task, workerBranch, startingBranch);
                if (!prOutcome.created()) {
                    if (task.getProject() != null) {
                        worktreeManager.resyncMirrorWithOriginMain(task.getProject());
                    }
                    String err = "PR_CREATION_FAILED: " + prOutcome.errorReason();
                    session.setPrUrl(null);
                    session.setStatus("pr_creation_failed");
                    session.setBelnapStatus(BelnapStatus.FALSE.name());
                    session.setClosureReason(err);
                    session.setClosedAt(Instant.now());
                    session.setUpdatedAt(Instant.now());
                    sessionRepository.save(session);

                    log.error("DeepSeekWorktreeEngine: Task {} PR creation FAILED (honest D010 refusal, no fake URL): {}", taskId, err);
                    return WorkerDispatchResult.failed(sessionId, err, WorkerEngineType.DEEPSEEK_WORKTREE);
                }

                pullRequestUrl = prOutcome.url();
                session.setPrUrl(pullRequestUrl);
                session.setStatus("pr_opened");
                session.setBelnapStatus(BelnapStatus.TRUE.name());
                session.setLastProgressAt(Instant.now());
                sessionRepository.save(session);

                log.info("DeepSeekWorktreeEngine: Task {} COMPLETED with PR: {}", taskId, pullRequestUrl);
                return WorkerDispatchResult.completed(sessionId, session.getExternalSessionId(), WorkerEngineType.DEEPSEEK_WORKTREE, pullRequestUrl);
            } else {
                String finalClosureReason = failureReason != null
                        ? failureReason
                        : "Failed Popperian severe tests after reflection";
                String finalErrorMessage = failureReason != null
                        ? failureReason
                        : "Popperian severe test failed";
                session.setStatus("closed_no_code");
                session.setBelnapStatus(BelnapStatus.FALSE.name());
                session.setClosureReason(finalClosureReason);
                session.setClosedAt(Instant.now());
                sessionRepository.save(session);

                log.warn("DeepSeekWorktreeEngine: Task {} FALSIFIED after reflection ({})", taskId, finalClosureReason);
                return WorkerDispatchResult.failed(sessionId, finalErrorMessage, WorkerEngineType.DEEPSEEK_WORKTREE);
            }

        } catch (DeepSeekQuotaExhaustedException e) {
            session.setStatus("api_blocked");
            session.setBelnapStatus(BelnapStatus.NEITHER.name());
            sessionRepository.save(session);
            throw e;
        } catch (Exception e) {
            log.error("DeepSeekWorktreeEngine: error executing task {}: {}", taskId, e.getMessage(), e);
            session.setStatus("closed_no_code");
            session.setBelnapStatus(BelnapStatus.FALSE.name());
            session.setClosureReason(e.getMessage());
            session.setClosedAt(Instant.now());
            sessionRepository.save(session);
            return WorkerDispatchResult.failed(sessionId, e.getMessage(), WorkerEngineType.DEEPSEEK_WORKTREE);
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
        if (belnap.isFalsified() || "closed_no_code".equalsIgnoreCase(status) || "failed".equalsIgnoreCase(status)) {
            return WorkerPollResult.failed(sessionId, session.getClosureReason());
        }
        if (belnap.isConflict() || "git_conflict_detected".equalsIgnoreCase(status)) {
            return WorkerPollResult.conflict(sessionId, session.getClosureReason());
        }

        return WorkerPollResult.inProgress(sessionId, status);
    }

    @Override
    public void cancel(UUID sessionId, String reason) {
        sessionRepository.findById(sessionId).ifPresent(session -> {
            session.setStatus("cancelled");
            session.setClosureReason(reason);
            session.setClosedAt(Instant.now());
            sessionRepository.save(session);
            log.info("Cancelled DeepSeek session {}: {}", sessionId, reason);
        });
    }

    private void recordTokenUsage(JulesSessionEntity session, AccountEntity account, DeepSeekResponse response) {
        if (response == null) return;
        session.setCachedTokens(response.cachedTokens());
        session.setPromptTokens(response.promptTokens());
        session.setCompletionTokens(response.completionTokens());
        session.setModelName(response.modelName());
        sessionRepository.save(session);

        if (account != null) {
            long totalTokens = response.promptTokens() + response.completionTokens();
            account.setTokensUsedToday(account.getTokensUsedToday() + totalTokens);
            accountRepository.save(account);
        }
        if (budgetGuardClient != null) {
            budgetGuardClient.recordUsage(
                    response.modelName(),
                    response.promptTokens(),
                    response.completionTokens(),
                    response.cachedTokens(),
                    "java_deepseek_worktree");
        }
    }

    private String resolveStartingBranch(TaskEntity task) {
        if (task != null && task.getProject() != null
                && task.getProject().getDefaultBranch() != null
                && !task.getProject().getDefaultBranch().isBlank()) {
            return task.getProject().getDefaultBranch().trim();
        }
        return "main";
    }

    private record PrOpenOutcome(String url, String errorReason) {
        boolean created() {
            return url != null && !url.isBlank();
        }
    }

    private PrOpenOutcome openPullRequest(TaskEntity task, String workerBranch, String startingBranch) {
        if (task == null || task.getProject() == null) {
            return new PrOpenOutcome(null, "Task project is null; cannot create GitHub PR");
        }
        if (githubPrService == null) {
            return new PrOpenOutcome(null, "GitHubPullRequestService is unavailable");
        }
        try {
            var prOpt = githubPrService.createPullRequest(
                    task.getProject(),
                    workerBranch,
                    startingBranch,
                    "feat: " + (task.getTitle() != null ? task.getTitle() : "Task " + task.getId()),
                    "Autonomous implementation by Sovereign DeepSeek Worker.\nTask ID: " + task.getId()
            );
            if (prOpt != null && prOpt.isPresent() && prOpt.get().url() != null && !prOpt.get().url().isBlank()) {
                return new PrOpenOutcome(prOpt.get().url(), null);
            }
            var failureOpt = githubPrService.lastCreatePullRequestFailure();
            String detail = (failureOpt != null && failureOpt.isPresent())
                    ? failureOpt.get().summary()
                    : "GitHubPullRequestService.createPullRequest returned empty Optional for branch " + workerBranch + " -> " + startingBranch;
            return new PrOpenOutcome(null, detail);
        } catch (Exception e) {
            log.warn("Failed to create GitHub PR via API: {}", e.getMessage());
            return new PrOpenOutcome(null, "Exception calling GitHub createPullRequest: " + e.getMessage());
        }
    }

    static String buildRepositoryFileTreeBlock(List<String> repoFiles) {
        if (repoFiles == null || repoFiles.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("### REPOSITORY FILE TREE (git ls-files — use ONLY real package/directory paths from this tree):\n");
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

    /**
     * Mechanism #13 (4B): Detects poisoned cross-stack SCOPE_INSUFFICIENT (e.g. missing *.py files
     * requested in a Java/Maven repository containing pom.xml and zero *.py files).
     */
    public static boolean isCrossStackPoisonedScope(List<String> missingFiles, List<String> repoFiles) {
        return isCrossStackPoisonedScope(missingFiles, repoFiles, List.of());
    }

    /**
     * Mechanism #31 (WO #29, D002/D013): Detects poisoned cross-stack SCOPE_INSUFFICIENT while
     * honoring foreign-stack paths explicitly authorized in the task's {@code declaredScope}.
     * Any unauthorized foreign-stack missing file still triggers cross-stack poisoning (Mechanism #13 / 4B).
     */
    public static boolean isCrossStackPoisonedScope(
            List<String> missingFiles, List<String> repoFiles, List<String> declaredScope) {
        if (missingFiles == null || missingFiles.isEmpty() || repoFiles == null || repoFiles.isEmpty()) {
            return false;
        }
        if (!areAllMissingFilesAbsent(missingFiles, repoFiles)) {
            return false;
        }

        boolean repoHasPomOrGradle = false;
        boolean repoHasJava = false;
        boolean repoHasPython = false;
        boolean repoHasGo = false;
        boolean repoHasRust = false;
        for (String rf : repoFiles) {
            if (rf == null) continue;
            String lower = rf.trim().toLowerCase(java.util.Locale.ROOT);
            if (lower.equals("pom.xml") || lower.endsWith("/pom.xml") || lower.equals("build.gradle") || lower.equals("build.gradle.kts")) {
                repoHasPomOrGradle = true;
            }
            if (lower.endsWith(".java")) repoHasJava = true;
            if (lower.endsWith(".py")) repoHasPython = true;
            if (lower.endsWith(".go")) repoHasGo = true;
            if (lower.endsWith(".rs")) repoHasRust = true;
        }

        boolean missingHasPython = false;
        boolean missingHasJava = false;
        boolean missingHasGo = false;
        boolean missingHasRust = false;
        for (String mf : missingFiles) {
            if (mf == null || mf.isBlank()) continue;
            if (isAuthorizedByDeclaredScope(mf, declaredScope)) {
                continue;
            }
            String lower = mf.trim().toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".py")) missingHasPython = true;
            if (lower.endsWith(".java")) missingHasJava = true;
            if (lower.endsWith(".go")) missingHasGo = true;
            if (lower.endsWith(".rs")) missingHasRust = true;
        }

        if ((repoHasPomOrGradle || repoHasJava) && !repoHasPython && missingHasPython) {
            return true;
        }
        if ((repoHasPomOrGradle || repoHasJava) && !repoHasGo && missingHasGo) {
            return true;
        }
        if ((repoHasPomOrGradle || repoHasJava) && !repoHasRust && missingHasRust) {
            return true;
        }
        if (repoHasPython && !repoHasPomOrGradle && !repoHasJava && missingHasJava) {
            return true;
        }
        return false;
    }

    private static boolean isAuthorizedByDeclaredScope(String missingFile, List<String> declaredScope) {
        if (declaredScope == null || declaredScope.isEmpty()) {
            return false;
        }
        String normMissing = normalizeScopePath(missingFile);
        if (normMissing.isEmpty() || normMissing.startsWith("/") || normMissing.contains("..")) {
            return false;
        }
        for (String rawDecl : declaredScope) {
            String decl = normalizeScopePath(rawDecl);
            if (decl.isEmpty() || decl.equals("/") || decl.equals(".") || decl.equals("*")
                    || decl.equals("**") || decl.equals("/*") || decl.equals("/**")
                    || decl.contains("..")) {
                continue;
            }
            if (normMissing.equals(decl)) {
                return true;
            }
            if (decl.endsWith("/") && normMissing.startsWith(decl)) {
                return true;
            }
            if (decl.endsWith("/**") && normMissing.startsWith(decl.substring(0, decl.length() - 2))) {
                return true;
            }
            if (decl.endsWith("/*") && normMissing.startsWith(decl.substring(0, decl.length() - 1))) {
                return true;
            }
            int globIdx = decl.indexOf("/*.");
            if (globIdx > 0) {
                String prefix = decl.substring(0, globIdx + 1);
                String suffix = decl.substring(globIdx + 2);
                if (!suffix.contains("*") && normMissing.startsWith(prefix) && normMissing.endsWith(suffix)) {
                    return true;
                }
            }
            if (!decl.contains("*") && normMissing.startsWith(decl + "/")) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeScopePath(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        String p = rawPath.trim().replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        return p;
    }

    static String extractRequestedRepoPath(String raw) {
        if (raw == null) {
            return "";
        }
        String p = raw.trim();
        int noteIdx = p.indexOf(" (");
        if (noteIdx >= 0) {
            p = p.substring(0, noteIdx).trim();
        }
        return normalizeScopePath(p);
    }

    static List<String> resolveExistingRepoPaths(List<String> missingFiles, List<String> repoFiles) {
        if (missingFiles == null || missingFiles.isEmpty() || repoFiles == null || repoFiles.isEmpty()) {
            return List.of();
        }
        Set<String> exactRepoPaths = new HashSet<>();
        for (String rf : repoFiles) {
            String normRepo = normalizeScopePath(rf);
            if (!normRepo.isBlank()) {
                exactRepoPaths.add(normRepo);
            }
        }
        Set<String> resolved = new LinkedHashSet<>();
        for (String raw : missingFiles) {
            if (resolved.size() >= MAX_READ_ONLY_CONTEXT_EXPANSION_FILES) {
                break;
            }
            String candidate = extractRequestedRepoPath(raw);
            if (candidate.isBlank() || candidate.startsWith("/") || candidate.contains("..")
                    || candidate.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7F)) {
                continue;
            }
            String[] segments = candidate.split("/", -1);
            boolean unsafeSegment = false;
            for (String seg : segments) {
                if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg) || ".git".equalsIgnoreCase(seg)) {
                    unsafeSegment = true;
                    break;
                }
            }
            if (!unsafeSegment && exactRepoPaths.contains(candidate)) {
                resolved.add(candidate);
            }
        }
        return new ArrayList<>(resolved);
    }

    private record RepoPathIndex(Set<String> exactPaths, Set<String> baseNames) {
        static RepoPathIndex from(List<String> repoFiles) {
            Set<String> exact = new HashSet<>();
            Set<String> base = new HashSet<>();
            if (repoFiles != null) {
                for (String rf : repoFiles) {
                    if (rf == null || rf.isBlank()) continue;
                    String norm = normalizeScopePath(rf).toLowerCase(Locale.ROOT);
                    exact.add(norm);
                    int slash = norm.lastIndexOf('/');
                    base.add(slash >= 0 ? norm.substring(slash + 1) : norm);
                }
            }
            return new RepoPathIndex(exact, base);
        }

        boolean contains(String extractedPath) {
            String norm = extractedPath.toLowerCase(Locale.ROOT);
            int slash = norm.lastIndexOf('/');
            String base = slash >= 0 ? norm.substring(slash + 1) : norm;
            return exactPaths.contains(norm) || baseNames.contains(base);
        }
    }

    public static boolean areAllMissingFilesAbsent(List<String> missingFiles, List<String> repoFiles) {
        if (missingFiles == null || missingFiles.isEmpty()) {
            return false;
        }
        if (repoFiles == null || repoFiles.isEmpty()) {
            return true;
        }
        RepoPathIndex index = RepoPathIndex.from(repoFiles);
        for (String mf : missingFiles) {
            String extracted = extractRequestedRepoPath(mf);
            if (!extracted.isBlank() && index.contains(extracted)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Extracts normalized paths from {@code missingFiles} that do not exist in {@code repoFiles}
     * (neither by exact normalized path nor by basename).
     */
    static List<String> resolveNonExistentMissingPaths(List<String> missingFiles, List<String> repoFiles) {
        if (missingFiles == null || missingFiles.isEmpty()) {
            return List.of();
        }
        RepoPathIndex index = RepoPathIndex.from(repoFiles);
        List<String> nonExistent = new ArrayList<>();
        for (String mf : missingFiles) {
            String extracted = extractRequestedRepoPath(mf);
            if (!extracted.isBlank() && !index.contains(extracted)) {
                nonExistent.add(extracted);
            }
        }
        return nonExistent;
    }

    /**
     * Mechanism #24 (WO #22): Filters safe relative paths for bounded 1-step greenfield retry.
     * Rejects path traversal (".."), absolute/leading-"/" paths, Windows drive prefixes,
     * ".git" segments, trailing slashes, wildcards, and control characters.
     */
    static List<String> filterSafeGreenfieldPaths(List<String> missingFiles) {
        if (missingFiles == null || missingFiles.isEmpty()) {
            return List.of();
        }
        Set<String> safe = new LinkedHashSet<>();
        for (String raw : missingFiles) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String norm = raw.trim().replace('\\', '/');
            if (norm.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7F)) {
                continue;
            }
            while (norm.startsWith("./")) {
                norm = norm.substring(2);
            }
            if (norm.length() >= 2 && Character.isLetter(norm.charAt(0)) && norm.charAt(1) == ':') {
                continue;
            }
            if (norm.isBlank() || norm.contains("*") || norm.contains("?")) {
                continue;
            }
            String[] segments = norm.split("/", -1);
            boolean unsafeSegment = false;
            for (String seg : segments) {
                if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg) || ".git".equalsIgnoreCase(seg)) {
                    unsafeSegment = true;
                    break;
                }
            }
            if (!unsafeSegment) {
                safe.add(norm);
            }
        }
        return new ArrayList<>(safe);
    }

    /**
     * Applies candidate patches to the worktree and rolls back partial edits when patch application
     * fails with {@link IllegalArgumentException} (for example, an unmatched search block).
     *
     * @return {@code null} when patches applied cleanly, or the patch failure message otherwise
     */
    private String applyPatchesWithRollback(Path worktreePath, List<PatchOperation> patches) throws IOException {
        try {
            worktreeManager.applyPatches(worktreePath, patches);
            return null;
        } catch (IllegalArgumentException e) {
            fileScopeEnforcer.rollbackWorktree(worktreePath);
            String message = e.getMessage();
            return (message != null && !message.isBlank()) ? message : e.getClass().getSimpleName();
        }
    }

    private String truncateLogs(String text, int maxLength) {
        if (text == null) return "";
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
    }
}
