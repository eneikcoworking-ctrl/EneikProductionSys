package com.eneik.production.services;

import com.eneik.production.dto.OrchestrationResultDto;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.ProjectStatus;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.services.logging.LogScope;
import java.util.ArrayList;
import java.util.List;
import com.eneik.production.services.operational.OperationalAction;
import com.eneik.production.services.operational.OperationalPolicyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.eneik.production.services.MLPredictionServiceClient;

import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.models.persistence.WishlistEntity;
import com.eneik.production.models.persistence.WishlistSource;
import com.eneik.production.models.persistence.WishlistStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.eneik.production.kaizen.model.DefectJournalEntity;
import com.eneik.production.kaizen.repository.DefectJournalRepository;
import com.eneik.production.kaizen.service.DefectJournalService;
import com.eneik.production.services.task.TaskDuplicateDetector;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ContinuousOrchestrationService {
    private static final Logger log = LoggerFactory.getLogger(ContinuousOrchestrationService.class);
    private static final Pattern FAILING_TEST_CLASS_PATTERN = Pattern.compile("\\b[A-Z][A-Za-z0-9_]*Test\\b");

    private final ProjectRepository projectRepository;
    private final ProjectFlowService projectFlowService;
    private final AccountRepository accountRepository;
    private final com.eneik.production.repositories.JulesSessionRepository julesSessionRepository;
    private final com.eneik.production.services.jules.JulesDispatchService julesDispatchService;
    private final com.eneik.production.repositories.WishlistRepository wishlistRepository;
    private final com.eneik.production.services.compiler.TechnicalLeadCompiler technicalLeadCompiler;
    private final MLPredictionServiceClient mlPredictionServiceClient;
    private final com.eneik.production.repositories.TaskRepository taskRepository;
    private final com.eneik.production.services.monitor.SystemProgressTracker systemProgressTracker;
    private final com.eneik.production.services.settings.SystemSettingsService settingsService;
    private final PlannedWorkRecoveryService plannedWorkRecoveryService;
    private final OperationalPolicyService operationalPolicyService;

    @org.springframework.beans.factory.annotation.Value("${system-stall.threshold-minutes:45}")
    private int stallThresholdMinutes = 45;

    @org.springframework.beans.factory.annotation.Value("${orchestration.unchanged-failed-recalc-cooldown-minutes:5}")
    private int unchangedFailedRecalcCooldownMinutes = 5;

    // Pass 1 Operator directive (2026-12-22): strict Operator Pull mode — disable background autopoiesis spam by default.
    @org.springframework.beans.factory.annotation.Value("${orchestration.perpetual-autopoiesis-enabled:false}")
    private boolean perpetualAutopoiesisEnabled = false;

    @org.springframework.beans.factory.annotation.Value("${eneik.budget-state-path:/var/lib/eneik_budget.json}")
    private String budgetStatePath = "/var/lib/eneik_budget.json";

    boolean isFactoryPausedByOperator() {
        try {
            java.nio.file.Path path = java.nio.file.Path.of(budgetStatePath);
            if (!java.nio.file.Files.isRegularFile(path)) {
                return false;
            }
            String raw = java.nio.file.Files.readString(path);
            if (raw == null || raw.isBlank()) {
                return false;
            }
            com.fasterxml.jackson.databind.JsonNode root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            return root.path("factory_paused").asBoolean(false);
        } catch (Exception ignored) {
            return false;
        }
    }

    private final java.util.Map<UUID, UnchangedFailureCooldownState> unchangedFailureCooldownByProject =
            new java.util.concurrent.ConcurrentHashMap<>();

    private record UnchangedFailureCooldownState(String failureSignature, Instant lastEvaluatedAt) {}

    boolean isUnchangedFailureRecalcInCooldown(UUID projectId,
                                               com.eneik.production.dto.operational.FlowCoreDto flowSnapshot,
                                               Instant now) {
        if (projectId == null || flowSnapshot == null || flowSnapshot.snapshot() == null
                || flowSnapshot.snapshot().counts() == null || unchangedFailedRecalcCooldownMinutes <= 0) {
            return false;
        }
        var counts = flowSnapshot.snapshot().counts();
        if (counts.failedTasksRecoveryCanResume() <= 0 && counts.failedTasksTotal() <= 0) {
            unchangedFailureCooldownByProject.remove(projectId);
            return false;
        }
        Instant current = now != null ? now : Instant.now();
        String sig = counts.queuedTasks() + "|" + counts.reviewTasks() + "|" + counts.doneTasks()
                + "|" + counts.failedTasksRecoveryCanResume() + "|" + counts.failedTasksTotal()
                + "|" + counts.blockedTasks()
                + "|" + counts.completeFeatures() + "|" + counts.totalFeatures()
                + "|" + flowSnapshot.snapshot().currentState();
        UnchangedFailureCooldownState prev = unchangedFailureCooldownByProject.get(projectId);
        if (prev != null && sig.equals(prev.failureSignature())
                && current.isBefore(prev.lastEvaluatedAt().plus(Duration.ofMinutes(unchangedFailedRecalcCooldownMinutes)))) {
            return true;
        }
        unchangedFailureCooldownByProject.put(projectId, new UnchangedFailureCooldownState(sig, current));
        return false;
    }

    private final com.eneik.production.services.orchestration.BranchGarbageCollectorService branchGarbageCollectorService;
    private final com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProjectAuditPipelineService projectAuditPipelineService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.services.quality.MainHealthCircuitBreaker mainHealthCircuitBreaker;

    public void setMainHealthCircuitBreaker(com.eneik.production.services.quality.MainHealthCircuitBreaker mainHealthCircuitBreaker) {
        this.mainHealthCircuitBreaker = mainHealthCircuitBreaker;
    }

    private DefectJournalService defectJournalService;
    private DefectJournalRepository defectJournalRepository;

    // 2026-08-01: account-health ownership (status transitions, backoff math, statusChangedAt correctness)
    // moved entirely to AccountHealthService - this class only triggers it on schedule now, matching the
    // "single choke point for a shared invariant" fix for the same class of bug found live today.
    private final com.eneik.production.services.accounts.AccountHealthService accountHealthService;
    // 2026-08-09 (Phase 0, client runtime observability plan) - see ProductLaunchabilityService's own
    // javadoc. Deliberately called from this existing per-project tick, not a new @Scheduled cron.
    private final com.eneik.production.services.runtime.ProductLaunchabilityService productLaunchabilityService;
    private final com.eneik.production.services.runtime.ClientRuntimeObservabilityService clientRuntimeObservabilityService;
    private final com.eneik.production.services.judgment.DeliveredWorkJudgmentService deliveredWorkJudgmentService;
    private final com.eneik.production.services.toc.TocSubordinationLever tocSubordinationLever;
    private final com.eneik.production.services.verdict.AutonomousVerdictObservationService autonomousVerdictObservationService;

    public ContinuousOrchestrationService(ProjectRepository projectRepository,
                                         ProjectFlowService projectFlowService,
                                         AccountRepository accountRepository,
                                         com.eneik.production.repositories.JulesSessionRepository julesSessionRepository,
                                         com.eneik.production.services.jules.JulesDispatchService julesDispatchService,
                                         com.eneik.production.repositories.WishlistRepository wishlistRepository,
                                         com.eneik.production.services.compiler.TechnicalLeadCompiler technicalLeadCompiler,
                                         MLPredictionServiceClient mlPredictionServiceClient,
                                         com.eneik.production.repositories.TaskRepository taskRepository,
                                         com.eneik.production.services.monitor.SystemProgressTracker systemProgressTracker,
                                         com.eneik.production.services.settings.SystemSettingsService settingsService,
                                         PlannedWorkRecoveryService plannedWorkRecoveryService,
                                         com.eneik.production.services.orchestration.BranchGarbageCollectorService branchGarbageCollectorService,
                                         com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService,
                                         OperationalPolicyService operationalPolicyService,
                                         com.eneik.production.services.accounts.AccountHealthService accountHealthService,
                                         com.eneik.production.services.runtime.ProductLaunchabilityService productLaunchabilityService,
                                         com.eneik.production.services.runtime.ClientRuntimeObservabilityService clientRuntimeObservabilityService,
                                         com.eneik.production.services.judgment.DeliveredWorkJudgmentService deliveredWorkJudgmentService,
                                         com.eneik.production.services.toc.TocSubordinationLever tocSubordinationLever) {
        this(projectRepository, projectFlowService, accountRepository, julesSessionRepository, julesDispatchService,
                wishlistRepository, technicalLeadCompiler, mlPredictionServiceClient, taskRepository,
                systemProgressTracker, settingsService, plannedWorkRecoveryService, branchGarbageCollectorService,
                gitHubPullRequestService, operationalPolicyService, accountHealthService, productLaunchabilityService,
                clientRuntimeObservabilityService, deliveredWorkJudgmentService, tocSubordinationLever, null, null, null);
    }

    public ContinuousOrchestrationService(ProjectRepository projectRepository,
                                         ProjectFlowService projectFlowService,
                                         AccountRepository accountRepository,
                                         com.eneik.production.repositories.JulesSessionRepository julesSessionRepository,
                                         com.eneik.production.services.jules.JulesDispatchService julesDispatchService,
                                         com.eneik.production.repositories.WishlistRepository wishlistRepository,
                                         com.eneik.production.services.compiler.TechnicalLeadCompiler technicalLeadCompiler,
                                         MLPredictionServiceClient mlPredictionServiceClient,
                                         com.eneik.production.repositories.TaskRepository taskRepository,
                                         com.eneik.production.services.monitor.SystemProgressTracker systemProgressTracker,
                                         com.eneik.production.services.settings.SystemSettingsService settingsService,
                                         PlannedWorkRecoveryService plannedWorkRecoveryService,
                                         com.eneik.production.services.orchestration.BranchGarbageCollectorService branchGarbageCollectorService,
                                         com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService,
                                         OperationalPolicyService operationalPolicyService,
                                         com.eneik.production.services.accounts.AccountHealthService accountHealthService,
                                         com.eneik.production.services.runtime.ProductLaunchabilityService productLaunchabilityService,
                                         com.eneik.production.services.runtime.ClientRuntimeObservabilityService clientRuntimeObservabilityService,
                                         com.eneik.production.services.judgment.DeliveredWorkJudgmentService deliveredWorkJudgmentService,
                                         com.eneik.production.services.toc.TocSubordinationLever tocSubordinationLever,
                                         com.eneik.production.services.verdict.AutonomousVerdictObservationService autonomousVerdictObservationService) {
        this(projectRepository, projectFlowService, accountRepository, julesSessionRepository, julesDispatchService,
                wishlistRepository, technicalLeadCompiler, mlPredictionServiceClient, taskRepository,
                systemProgressTracker, settingsService, plannedWorkRecoveryService, branchGarbageCollectorService,
                gitHubPullRequestService, operationalPolicyService, accountHealthService, productLaunchabilityService,
                clientRuntimeObservabilityService, deliveredWorkJudgmentService, tocSubordinationLever,
                autonomousVerdictObservationService, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ContinuousOrchestrationService(ProjectRepository projectRepository,
                                         ProjectFlowService projectFlowService,
                                         AccountRepository accountRepository,
                                         com.eneik.production.repositories.JulesSessionRepository julesSessionRepository,
                                         com.eneik.production.services.jules.JulesDispatchService julesDispatchService,
                                         com.eneik.production.repositories.WishlistRepository wishlistRepository,
                                         com.eneik.production.services.compiler.TechnicalLeadCompiler technicalLeadCompiler,
                                         MLPredictionServiceClient mlPredictionServiceClient,
                                         com.eneik.production.repositories.TaskRepository taskRepository,
                                         com.eneik.production.services.monitor.SystemProgressTracker systemProgressTracker,
                                         com.eneik.production.services.settings.SystemSettingsService settingsService,
                                         PlannedWorkRecoveryService plannedWorkRecoveryService,
                                         com.eneik.production.services.orchestration.BranchGarbageCollectorService branchGarbageCollectorService,
                                         com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService,
                                         OperationalPolicyService operationalPolicyService,
                                         com.eneik.production.services.accounts.AccountHealthService accountHealthService,
                                         com.eneik.production.services.runtime.ProductLaunchabilityService productLaunchabilityService,
                                         com.eneik.production.services.runtime.ClientRuntimeObservabilityService clientRuntimeObservabilityService,
                                         com.eneik.production.services.judgment.DeliveredWorkJudgmentService deliveredWorkJudgmentService,
                                         com.eneik.production.services.toc.TocSubordinationLever tocSubordinationLever,
                                         com.eneik.production.services.verdict.AutonomousVerdictObservationService autonomousVerdictObservationService,
                                         DefectJournalService defectJournalService,
                                         DefectJournalRepository defectJournalRepository) {
        this.projectRepository = projectRepository;
        this.projectFlowService = projectFlowService;
        this.accountRepository = accountRepository;
        this.julesSessionRepository = julesSessionRepository;
        this.julesDispatchService = julesDispatchService;
        this.wishlistRepository = wishlistRepository;
        this.technicalLeadCompiler = technicalLeadCompiler;
        this.mlPredictionServiceClient = mlPredictionServiceClient;
        this.taskRepository = taskRepository;
        this.systemProgressTracker = systemProgressTracker;
        this.settingsService = settingsService;
        this.plannedWorkRecoveryService = plannedWorkRecoveryService;
        this.branchGarbageCollectorService = branchGarbageCollectorService;
        this.gitHubPullRequestService = gitHubPullRequestService;
        this.operationalPolicyService = operationalPolicyService;
        this.accountHealthService = accountHealthService;
        this.productLaunchabilityService = productLaunchabilityService;
        this.clientRuntimeObservabilityService = clientRuntimeObservabilityService;
        this.deliveredWorkJudgmentService = deliveredWorkJudgmentService;
        this.tocSubordinationLever = tocSubordinationLever;
        this.autonomousVerdictObservationService = autonomousVerdictObservationService;
        this.defectJournalService = defectJournalService;
        this.defectJournalRepository = defectJournalRepository;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.toc.service.TocSentinelService tocSentinelService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DeliveryRealityProducerService deliveryRealityProducerService;

    public void setTocSentinelService(com.eneik.production.toc.service.TocSentinelService tocSentinelService) {
        this.tocSentinelService = tocSentinelService;
    }

    public void setDeliveryRealityProducerService(DeliveryRealityProducerService deliveryRealityProducerService) {
        this.deliveryRealityProducerService = deliveryRealityProducerService;
    }

    @Scheduled(fixedDelayString = "${orchestration.delay-ms:${orchestration.rate-ms:60000}}")
    public void continuousOrchestrate() {
        if (isFactoryPausedByOperator()) {
            log.debug("[ORCHESTRATION] Factory paused by operator ({}); skipping orchestration tick (0 tokens).", budgetStatePath);
            return;
        }
        if (tocSentinelService != null) {
            com.eneik.production.toc.model.TocToken token = tocSentinelService.startExecution("ORCHESTRATION_CYCLE", 30);
            if (token.getStatus() == com.eneik.production.toc.model.TocToken.TokenStatus.THROTTLED) {
                log.info("[ORCHESTRATION] Cycle throttled by TOC Sentinel DBR Rope due to constraint buffer overflow.");
                return;
            }
            try {
                tocSentinelService.enterStep(token, com.eneik.production.toc.model.TocStages.ORCHESTRATION_PROCESSING);
                executeContinuousOrchestrate();
            } finally {
                tocSentinelService.exitStep(token, com.eneik.production.toc.model.TocStages.ORCHESTRATION_PROCESSING, true);
                tocSentinelService.endExecution(token, true);
            }
        } else {
            executeContinuousOrchestrate();
        }
    }

    public void executeContinuousOrchestrate() {
        LogScope.system();
        try {
            repairMisclassifiedJulesAccountLimits();

            // runSessionSafetyMaintenance (stuck-session detection, forced blind-overflow unblock, abandoned-
            // PR reconciliation) is NOT called here - it already has its own independent @Scheduled trigger
            // (JulesDispatchService.detectStuck(), same ~60s rate). Calling it a second time from this
            // unrelated scheduled method meant two independent Spring scheduled tasks (which Spring does not
            // mutually exclude - overlap prevention only applies to a task and itself) could both find the
            // same session eligible before either committed its update, sending the same "forced unblock"
            // message to Jules twice within a couple of seconds. Confirmed live on test-thirty-second,
            // operator noticed the literal duplicate message in the Jules UI.

            pollActiveJulesSessions();
            checkForSystemStall();
        } finally {
            LogScope.clear();
        }

        List<ProjectEntity> activeProjects = new java.util.ArrayList<>(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active));
        // DZHON_OSTIN_02 / DZHOZEF_RAZ_01: Stalled is a telemetry stall predicate, not an eviction from the universe.
        // A stalled project must still receive continuous orchestration runs (recoverBlockedWork, recovery-dispatch)
        // so that the factory autonomously recovers from bottlenecks instead of deadlocking!
        activeProjects.addAll(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.stalled));
        for (ProjectEntity project : activeProjects) {
            LogScope.project(project.getId());
            try {
                log.info("Continuous Orchestration: Processing project {}", project.getName());
                // One snapshot for this project's whole tick (2026-08-29, action plan 4.5). Every
                // isAllowed below used to build the flow model from scratch - the project's entire task
                // history, its wishlists, the sessions on those tasks, the reviews on those sessions, then
                // fifteen stream passes - and there are ten of them here. Measured that day: fifty-two
                // rebuilds in twenty minutes returning byte-identical numbers, up to five in one second.
                //
                // The consequence to be explicit about: checks after the first read the state as of the
                // tick's start rather than after actions this tick already performed. That is sound for
                // these ten and not in general - they are project-wide coordination gates, whose excessive
                // width the Charter already calls a defect (invariant 11), not the preconditions of the
                // actions themselves. Each action still checks its own on fresh data: dispatch re-reads the
                // task, recovery re-reads the frontier, merge asks the gate. A gate may lag one tick; an
                // action may not.
                com.eneik.production.dto.operational.FlowCoreDto flowSnapshot;
                try {
                    flowSnapshot = operationalPolicyService.snapshot(project.getId());
                } catch (Exception e) {
                    log.warn("Continuous Orchestration: flow snapshot failed for project {}; every policy "
                            + "check this tick fails closed: {}", project.getId(), e.getMessage());
                    flowSnapshot = null;
                }

                // 2026-09-11 (Prescription 8, D011 Teleosemantic Feedback): autonomous reader of layer
                // verdicts. Observes composite layer rulings on declared propositions; records refusals
                // to DefectJournalService on state transitions (delta-only, no duplicate spam).
                if (autonomousVerdictObservationService != null) {
                    try {
                        autonomousVerdictObservationService.observe(project.getId());
                    } catch (Exception e) {
                        log.error("Continuous Orchestration: layer verdict observation failed for project {}", project.getId(), e);
                    }
                }

                // 2026-08-14 (bug-hunt sweep): these 3 calls used to run unguarded, unlike every other step
                // in this loop. An uncaught exception here would skip the rest of THIS project's steps below
                // AND propagate out of the whole method, aborting every subsequent project in activeProjects
                // for this cycle - the single-active-project invariant makes that low-impact today, but it's
                // the same inconsistency the rest of this loop was already careful to avoid everywhere else.
                try {
                    if (gitHubPullRequestService != null && isAllowed(project, flowSnapshot, OperationalAction.SYNC_GITHUB)) {
                        gitHubPullRequestService.syncCiWorkflow(project);
                    }
                    if (branchGarbageCollectorService != null) {
                        branchGarbageCollectorService.cleanOrphanedAndStagnatedPullRequests(project);
                    }
                    checkForDuplicateTaskContent(project);
                    checkDuplicateGenerationVelocity(project);
                } catch (Exception e) {
                    log.error("Continuous Orchestration: CI sync/PR cleanup/duplicate-content check failed for project {}", project.getId(), e);
                }

                if (isAllowed(project, flowSnapshot, OperationalAction.CHECK_LAUNCHABILITY)) {
                    try {
                        productLaunchabilityService.checkOnce(project);
                        // 2026-08-22: deliberately OUTSIDE checkOnce, which runs exactly once per project
                        // for its whole life - `launchabilityCheckedAt` is set once and never cleared, so
                        // every check inside it is a bootstrap gate blind to anything introduced later.
                        // Measured: this product's application config landed at 05:58 and its compose file
                        // at 06:10; by then checkOnce had run and would never look again, so the two
                        // disagreeing about the datastore stayed invisible for five days while 148 tasks
                        // closed against a product that had never once answered. Same authorisation, same
                        // service, same tick - only the once-ever guard is not shared.
                        productLaunchabilityService.checkDatastoreAgreement(project);
                        // Same tick, same authorisation: a page that renders records the product cannot
                        // produce is an operability fact about the delivered product, decidable from the
                        // repository without launching anything.
                        productLaunchabilityService.checkFrontendRendersOnlyProducedRecords(project);
                        // Popper Falsification (D008) & Goldman D010: Iteratively detect all stubs and transform into tasks
                        productLaunchabilityService.checkAndEliminateSimulacraAndStubs(project);
                        // The client's own words into the product's repository, so |C| has somewhere to be
                        // derived FROM (8.2). Idempotent - no commit when nothing changed.
                        projectFlowService.syncClientBriefToRepository(project);
                    } catch (Exception e) {
                        log.error("Continuous Orchestration: launchability check failed for project {}", project.getId(), e);
                    }
                }
                if (isAllowed(project, flowSnapshot, OperationalAction.OBSERVE_CLIENT_RUNTIME)) {
                    try {
                        clientRuntimeObservabilityService.maybeObserve(project);
                    } catch (Exception e) {
                        log.error("Continuous Orchestration: runtime observability failed for project {}", project.getId(), e);
                    }
                }

                if (isAllowed(project, flowSnapshot, OperationalAction.JUDGE_DELIVERED_WORK)) {
                    try {
                        // 2026-08-23: the one question nothing was asking. Measured on test-fiftieth the day
                        // before: 26 of 26 tasks closed with IMPLEMENTATION_RESULT checks applied = 0, because
                        // runQualityGate stands on one of the five paths that write done and covers five of
                        // thirteen roles. This asks each closed task its OWN acceptance criteria instead, which
                        // every task carries and which say what the client asked for rather than what a role
                        // generally owes. Records a verdict, files scope when one is refuted, blocks nothing.
                        deliveredWorkJudgmentService.judgeDeliveredWork(project);
                    } catch (Exception e) {
                        log.error("Continuous Orchestration: delivery judgment failed for project {}", project.getId(), e);
                    }
                }

                boolean workMutatedThisTick = false;
                boolean unchangedFailureInCooldown = isUnchangedFailureRecalcInCooldown(project.getId(), flowSnapshot, Instant.now());
                if (unchangedFailureInCooldown) {
                    log.debug("Continuous Orchestration: unchanged failed requirements for project {} are in {}m recalculation cooldown; skipping redundant recovery sweeps",
                            project.getName(), unchangedFailedRecalcCooldownMinutes);
                }

                // KARL_POPPER_01_FALSIFICATION_HARNESS (D008): Safe resolution of BLOCKED_BY_MAIN_CI
                if (isMainCiRecoveryNeeded(flowSnapshot)) {
                    try {
                        MainCiRecoveryResult recovery = recoverFailingMainCi(project, flowSnapshot);
                        if (recovery.recoveryActive()) {
                            workMutatedThisTick = true;
                            flowSnapshot = refreshFlowSnapshot(project, flowSnapshot);
                        }
                    } catch (Exception e) {
                        log.error("Continuous Orchestration: Karl Popper D008 Main CI recovery failed for project {}", project.getId(), e);
                    }
                }
                if (!unchangedFailureInCooldown && isAllowed(project, flowSnapshot, OperationalAction.RECOVER_FAILED_FRONTIER)) {
                    int resumedPlanTasks = plannedWorkRecoveryService.resumeNextFrontier(project);
                    if (resumedPlanTasks > 0) {
                        workMutatedThisTick = true;
                        log.warn("Continuous Orchestration: Resumed {} existing planned task(s) for project {}; "
                                        + "no new task or wishlist identity was created",
                                resumedPlanTasks, project.getName());
                    }
                }

                int recoveredCompiling = plannedWorkRecoveryService.recoverStuckCompilingWishlists(project);
                if (recoveredCompiling > 0) {
                    flowSnapshot = refreshFlowSnapshot(project, flowSnapshot);
                }
                plannedWorkRecoveryService.cleanoutOrphanedMetaTasksWhenProductComplete(project);

                boolean mainBroken = mainHealthCircuitBreaker != null && mainHealthCircuitBreaker.isMainBroken(project);
                if (mainBroken) {
                    log.warn("Continuous Orchestration: skipping work expansion for project {} - reason=main_ci_red", project.getName());
                }

                // ENDI_KLARK_01_PERCEPTION_ACTION_LOOP [D011] & RUT_MILLIKEN_06_TELEOSEMANTIC_FEEDBACK [D011]:
                // When a project is starving with unfinished product scope, attempt bounded homeostatic epoch
                // recovery first; if all epochs are cooling down or exhausted, trigger immediate Multiple Drafts
                // delivery-gap wishlist generation before ORCHESTRATE runs in this very tick.
                if (!mainBroken && !unchangedFailureInCooldown && isProjectStarvingForAutonomy(flowSnapshot)) {
                    try {
                        int epochResumed = plannedWorkRecoveryService.recoverStarvingFrontierForAutonomy(project);
                        if (epochResumed > 0) {
                            workMutatedThisTick = true;
                            flowSnapshot = refreshFlowSnapshot(project, flowSnapshot);
                        } else if (deliveryRealityProducerService != null) {
                            deliveryRealityProducerService.produceForProject(project);
                            flowSnapshot = refreshFlowSnapshot(project, flowSnapshot);
                        }
                    } catch (Exception e) {
                        log.error("Continuous Orchestration: Homeostatic autonomy recovery failed for project {}", project.getId(), e);
                    }
                }

                // Pass 1 Operator directive (2026-12-22): strict Pull mode — Perpetual Autopoiesis disabled by default.
                if (perpetualAutopoiesisEnabled && !mainBroken && isPerpetualAutopoiesisEvolutionNeeded(project, flowSnapshot)) {
                    try {
                        AutopoiesisEvolutionResult evolution = triggerPerpetualAutopoiesisEvolution(project, flowSnapshot);
                        if (evolution.evolutionTriggered()) {
                            workMutatedThisTick = true;
                            flowSnapshot = refreshFlowSnapshot(project, flowSnapshot);
                        }
                    } catch (Exception e) {
                        log.error("Continuous Orchestration: Niklas Luhmann D014 Perpetual Autopoiesis failed for project {}", project.getId(), e);
                    }
                }

                // Compile any pending wishlist items into tasks. This is the step that used to only run when a
                // human clicked "Orchestrate" or chatted with the operator — without it, autonomous operation
                // stalls the moment the queue drains down to a wishlist item that isn't a circuit-breaker
                // recovery follow-up. orchestrate() is self-rate-limited (5 min/project cooldown), so calling it
                // every cycle is cheap and safe; it's a separate try/catch so its cooldown never skips the
                // recovery/dispatch calls below.
                try {
                    if (isAllowed(project, flowSnapshot, OperationalAction.ORCHESTRATE)) {
                        OrchestrationResultDto orchestration = projectFlowService.orchestrate(project.getId());
                        if (orchestration != null && (orchestration.processedWishlistItems() > 0
                                || (orchestration.createdTasks() != null && !orchestration.createdTasks().isEmpty()))) {
                            workMutatedThisTick = true;
                            log.info("Continuous Orchestration: Compiled {} wishlist item(s) into {} task(s) for project {}",
                                    orchestration.processedWishlistItems(),
                                    orchestration.createdTasks() == null ? 0 : orchestration.createdTasks().size(),
                                    project.getName());
                        }
                    } else {
                        log.warn("Continuous Orchestration: Flow policy denies wishlist compilation for project {}; skipping",
                                project.getName());
                    }
                } catch (OrchestrationCooldownException e) {
                    log.debug("Continuous Orchestration: Orchestration on cooldown for project {} ({}s remaining)",
                            project.getId(), e.getRetryAfterSeconds());
                } catch (Exception e) {
                    log.error("Continuous Orchestration: Failed to compile wishlist for project {}", project.getId(), e);
                }

                try {
                    int recovered = unchangedFailureInCooldown ? 0 : projectFlowService.recoverBlockedWork(project.getId());
                    if (recovered > 0) {
                        workMutatedThisTick = true;
                        log.info("Continuous Orchestration: Recovered {} blocked work item(s) for project {}",
                                recovered, project.getName());
                    }
                    if (workMutatedThisTick) {
                        flowSnapshot = refreshFlowSnapshot(project, flowSnapshot);
                    }
                    if (isAllowed(project, flowSnapshot, OperationalAction.DISPATCH_QUEUED_TASKS)) {
                        projectFlowService.dispatchQueuedTasks(project.getId());
                    } else {
                        // INFO, not WARN (2026-08-29, action plan 4.6). isAllowed above already logged the
                        // decision together with the reason that actually produced it; repeating it louder
                        // adds no fact and teaches the reader that warnings are not about problems.
                        log.info("Continuous Orchestration: queued-task dispatch not authorized for project {} this tick",
                                project.getName());
                    }
                    if (isAllowed(project, flowSnapshot, OperationalAction.DISPATCH_REVIEW_TASKS)) {
                        projectFlowService.dispatchReviewTasks(project.getId());
                    } else {
                        log.info("Continuous Orchestration: review dispatch not authorized for project {} this tick",
                                project.getName());
                    }
                } catch (OrchestrationCooldownException e) {
                    log.info("Continuous Orchestration: Skipping project {} for {} seconds because orchestration is on cooldown",
                            project.getId(), e.getRetryAfterSeconds());
                } catch (Exception e) {
                    log.error("Continuous Orchestration: Failed for project {}", project.getId(), e);
                }

                try {
                    if (!mainBroken && isAllowed(project, flowSnapshot, OperationalAction.CHECK_COVERAGE_AUDITS)) {
                        projectFlowService.checkAndDispatchCoverageAudits(project.getId());
                    }
                    if (projectAuditPipelineService != null && isAllowed(project, flowSnapshot, OperationalAction.RUN_PROJECT_AUDIT_PIPELINE)) {
                        projectAuditPipelineService.executeSequentialAuditPipeline(project.getId());
                    }
                } catch (Exception e) {
                    log.error("Continuous Orchestration: Failed to check coverage-audit eligibility for project {}", project.getId(), e);
                }

            } finally {
                // Closes the snapshot opened at the top of this project's tick (action plan 4.18). In the
                // same finally as the log scope and for the same reason: the scheduler thread is pooled, so
                // a snapshot left open would answer the next project, or the next tick, with this one.
                operationalPolicyService.closeTick();
                LogScope.clear();
            }
        }
    }

    /**
     * Content-truthfulness signal, not process activity: flags when a project's recent tasks share
     * suspiciously repeated titles. This is exactly the failure mode a Gemini-generation fallback bug
     * produced for hours across two separate runs (generic titles like "recommendation based task
     * completion slice 1" repeated verbatim across many unrelated tasks) - visible instantly to a human
     * skimming PR titles, but invisible to every process-activity metric this system had (dispatch
     * counts, merge counts, stall detection). Direct, cheap, catches the exact class of regression.
     */
    // Phase follow-up (2026-07-21, operator directive): TaskEntity.getTitle() is a generic role-template string
    // ("API Slice" for any BARCAN-TAG-02 slice, "UI Slice" for any BARCAN-TAG-11 slice) - confirmed live to
    // false-positive on genuinely distinct work that just happens to share a role (3 unrelated tasks - an
    // original CRUD endpoint slice, an unrelated auth-endpoints follow-up, and a dead-code cleanup - all
    // flagged as "duplicates" purely because all three were BARCAN-TAG-02). Use the actual distinguishing
    // content instead: payload.slice_title carries the real per-slice semantic content ("Internal work
    // item N from wishlist X: <the real JTBD-derived description>"), falling back to the full description
    // for any task that didn't go through the epic-slice compiler path.
    private boolean isAllowed(ProjectEntity project,
            com.eneik.production.dto.operational.FlowCoreDto snapshot,
            OperationalAction action) {
        if (snapshot == null) {
            return false;
        }
        try {
            var decision = operationalPolicyService.authorize(snapshot, action);
            if (!decision.allowed()) {
                log.info("Continuous Orchestration: policy denied {} for project {} in state {}: {}",
                        action, project.getName(), decision.state(), decision.reason());
            }
            // 2026-08-20, TOC step 3: record what subordination WOULD decide against what the policy
            // actually decided. A subordination gate that is wrong freezes a whole project - measured once
            // already, when one task in pending_review put the flow into SYSTEM_STALLED and dispatch was
            // denied project-wide - so observe_only first, per the operational-math promotion policy.
            //
            // 2026-08-21 (plan L-6): this is still the ONLY place subordination is applied. It is not moved
            // into OperationalPolicyService.authorize even though that is the more general predicate:
            // authorize() is also consulted by read-only status endpoints under a readOnly transaction, and
            // the lever writes an observation for every pair it sees. One point of application (invariant
            // #10) means this one, where a decision is actually acted on - not everywhere the question is
            // merely asked. The lever's own return contract is what changed: from soft_gate upward it may
            // now take a permission away, and it can never grant one.
            return tocSubordinationLever.subordinate(project, action, decision.allowed());
        } catch (Exception e) {
            log.warn("Continuous Orchestration: policy check failed for {} on project {}; failing closed: {}",
                    action, project.getId(), e.getMessage());
            return false;
        }
    }

    // 2026-08-04 (live incident, test-forty-first): this used to count ALL of the last 30 tasks regardless
    // of status, including ones already done/failed/blocked long ago. That created a permanent deadlock -
    // once 3+ historical (fully resolved) duplicates existed in that window, BLOCKED_BY_DUPLICATE_CONTENT
    // (a hard-stop state, see OperationalFlowCoreService.isHardStopState) blocked wishlist compilation AND
    // task dispatch alike, so no NEW task could ever be created to push the old duplicates out of the
    // window - the only way out was more dispatch, which was exactly what the block forbade. Confirmed
    // live: 4 duplicate pairs, all long since `done`, kept the entire project stuck for hours with no
    // recovery path (this state has no Gemini lever either). The detector's real purpose is catching a
    // generation fallback actively wasting capacity RIGHT NOW - a duplicate that already completed spent
    // its waste once and is not still spending it, so it must not count toward the block.
    private static final java.util.Set<TaskStatus> TERMINAL_STATUSES = TaskDuplicateDetector.TERMINAL_STATUSES;

    private boolean checkForDuplicateTaskContent(ProjectEntity project) {
        try {
            List<TaskEntity> recentTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
            List<TaskDuplicateDetector.StuckDuplicateContent> stuckDuplicates =
                    TaskDuplicateDetector.findStuckDuplicateContent(recentTasks);

            stuckDuplicates.forEach(stuck -> {
                log.error("DUPLICATE TASK CONTENT: a task with this exact content appears {} times among the "
                                + "recent non-terminal tasks for project {} - likely sign of a generation fallback producing "
                                + "generic/fabricated content instead of real derived work. Content: '{}'. "
                                + "Investigate before trusting recent throughput numbers.",
                        stuck.count(), project.getName(), preview(stuck.contentKey()));
            });
            boolean duplicated = !stuckDuplicates.isEmpty();
            if (duplicated) {
                setSystemStatus("content_defect");
            }
            return duplicated;
        } catch (Exception e) {
            log.error("Continuous Orchestration: Failed to run duplicate-title check for project {}", project.getId(), e);
            return false;
        }
    }

    public void checkDuplicateGenerationVelocity(ProjectEntity project) {
        if (project == null) {
            return;
        }
        if (defectJournalService == null || defectJournalRepository == null) {
            log.error("Continuous Orchestration: DefectJournalService or DefectJournalRepository is missing; duplicate velocity tracking is disabled (Prescription 19: TRUTH_STATUS_TABLE / D012)");
            return;
        }
        try {
            Instant now = Instant.now();
            Instant windowStart = now.minus(TaskDuplicateDetector.DEFAULT_VELOCITY_WINDOW);
            Duration window = TaskDuplicateDetector.DEFAULT_VELOCITY_WINDOW;
            int threshold = TaskDuplicateDetector.DEFAULT_VELOCITY_THRESHOLD;

            List<TaskDuplicateDetector.DuplicateGenerationVelocity> velocities = new java.util.ArrayList<>();

            // 1. Check tasks created in the window (multiple rows: decomposition loops, recovery cascades)
            List<TaskEntity> tasksInWindow = taskRepository.findByProjectIdAndCreatedAtAfter(project.getId(), windowStart);
            velocities.addAll(TaskDuplicateDetector.detectDuplicateGenerationVelocity(
                    tasksInWindow, windowStart, now, threshold));

            // 2. Check compiler tasks (V137 revives the single TaskEntity row by contentKey;
            // process unit is Jules sessions across the window, fetched in batch via findByTaskIdIn)
            List<TaskEntity> compilerTasks = taskRepository.findByProjectIdAndContentKeyStartingWith(project.getId(), "compile:");
            java.util.Map<UUID, String> taskToContentKey = new java.util.HashMap<>();
            for (TaskEntity ct : compilerTasks) {
                if (ct.getId() != null && ct.getContentKey() != null) {
                    taskToContentKey.put(ct.getId(), ct.getContentKey());
                }
            }

            if (!taskToContentKey.isEmpty()) {
                List<com.eneik.production.models.persistence.JulesSessionEntity> sessions =
                        julesSessionRepository.findByTaskIdIn(new java.util.ArrayList<>(taskToContentKey.keySet()));
                java.util.Map<String, Long> sessionsPerKey = sessions.stream()
                        .filter(s -> s.getCreatedAt() != null && !s.getCreatedAt().isBefore(windowStart))
                        .filter(s -> s.getTaskId() != null && taskToContentKey.containsKey(s.getTaskId()))
                        .collect(java.util.stream.Collectors.groupingBy(s -> taskToContentKey.get(s.getTaskId()), java.util.stream.Collectors.counting()));
                for (java.util.Map.Entry<String, Long> entry : sessionsPerKey.entrySet()) {
                    TaskDuplicateDetector.evaluateVelocity(entry.getKey(), entry.getValue(), window, windowStart, now, threshold)
                            .ifPresent(velocities::add);
                }
            }

            if (velocities.isEmpty()) {
                return;
            }

            List<DefectJournalEntity> recentDefects =
                    defectJournalRepository.findByProjectIdAndCreatedAtAfter(project.getId(), windowStart);

            for (TaskDuplicateDetector.DuplicateGenerationVelocity velocity : velocities) {
                // Exactly one record per contentKey per window (no duplicate spam per tick)
                boolean alreadyRecorded = recentDefects.stream()
                        .anyMatch(d -> "DUPLICATE_GENERATION_VELOCITY".equals(d.getDefectType())
                                && d.getDescription() != null
                                && d.getDescription().contains(velocity.contentKey()));
                if (!alreadyRecorded) {
                    String desc = String.format(
                            "Duplicate generation velocity threshold exceeded (%d attempts/tasks > %d within %s) for contentKey: '%s'",
                            velocity.count(),
                            threshold,
                            window,
                            velocity.contentKey());
                    defectJournalService.recordDefect(
                            project.getId(),
                            null, // featureId
                            null, // rootCausePatternId is NULL (Prescription 19: do not pollute Thagard evidence graph with un-triaged pattern)
                            "HIGH",
                            "WASTE_REDUCTION",
                            "ContinuousOrchestrationService",
                            "DUPLICATE_GENERATION_VELOCITY",
                            desc,
                            (double) velocity.count());
                    log.warn("DUPLICATE GENERATION VELOCITY recorded for project {}: {} attempts/tasks generated with key '{}' in window {}",
                            project.getName(), velocity.count(), velocity.contentKey(), window);
                }
            }
        } catch (Exception e) {
            log.error("Continuous Orchestration: Failed to check duplicate generation velocity for project {}", project.getId(), e);
        }
    }

    public void setDefectJournalService(DefectJournalService defectJournalService) {
        if (defectJournalService == null) {
            throw new IllegalArgumentException("DefectJournalService cannot be null (Prescription 19: TRUTH_STATUS_TABLE / D012)");
        }
        this.defectJournalService = defectJournalService;
    }

    public void setDefectJournalRepository(DefectJournalRepository defectJournalRepository) {
        if (defectJournalRepository == null) {
            throw new IllegalArgumentException("DefectJournalRepository cannot be null (Prescription 19: TRUTH_STATUS_TABLE / D012)");
        }
        this.defectJournalRepository = defectJournalRepository;
    }

    private String duplicateDetectionKey(TaskEntity task) {
        return TaskDuplicateDetector.taskContentKey(task);
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 200 ? text : text.substring(0, 200) + "...";
    }

    /**
     * Flags SYSTEM-level stall: idle capacity clearly exists (an idle/enabled account, or a project
     * with pending wishlist/queued work) but nothing genuinely progressed (dispatch, merge) for the
     * configured window. This is what the first 8h unattended run had no way to surface - hours of
     * quiet with idle Jules accounts and open work looked identical to "nothing left to do".
     */
    private void checkForSystemStall() {
        try {
            Instant lastProgress = systemProgressTracker.lastProgressAt();
            if (lastProgress != null) {
                long minutesSinceProgress = java.time.Duration.between(
                        lastProgress, java.time.Instant.now()).toMinutes();
                if (minutesSinceProgress < stallThresholdMinutes) {
                    setSystemStatus("ok");
                    List<ProjectEntity> stalledProjects = projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.stalled);
                    for (ProjectEntity stalled : stalledProjects) {
                        stalled.setStatus(ProjectStatus.active);
                        projectRepository.save(stalled);
                        log.info("Continuous Orchestration: Project {} status recovered from STALLED back to ACTIVE (forward progress made {}m ago)",
                                stalled.getSlug(), minutesSinceProgress);
                    }
                    return;
                }
            }

            SystemWorkSnapshot work = systemWorkSnapshot();
            if (!work.hasActionableWork()) {
                setSystemStatus("idle_no_actionable_work");
                return;
            }

            boolean idleCapacityExists = accountRepository.existsByEnabledTrueAndStatus(
                    com.eneik.production.models.persistence.AccountStatus.idle);

            if (idleCapacityExists) {
                boolean isStalled = lastProgress != null
                        || systemProgressTracker.startedAt().plus(java.time.Duration.ofMinutes(stallThresholdMinutes)).isBefore(java.time.Instant.now());
                if (isStalled) {
                    long minutesSinceProgress = lastProgress != null
                            ? java.time.Duration.between(lastProgress, java.time.Instant.now()).toMinutes()
                            : java.time.Duration.between(systemProgressTracker.startedAt(), java.time.Instant.now()).toMinutes();
                    log.error("SYSTEM STALLED: no forward progress (dispatch/merge) for {} minutes with actionable work present: {}.", minutesSinceProgress, work.describe());
                    setSystemStatus("stalled");

                    // NUEL_BELNAP_03_TRUTH_STATUS_TABLE (D012 / Belnap 1977):
                    // Transition active projects to first-class ProjectStatus.stalled so readers distinguish a stall with 1 read
                    List<ProjectEntity> activeProjects = projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active);
                    for (ProjectEntity project : activeProjects) {
                        project.setStatus(ProjectStatus.stalled);
                        projectRepository.save(project);
                        log.warn("Continuous Orchestration: Project {} marked as STALLED due to lack of forward progress (idle capacity + no progress for {}m)",
                                project.getSlug(), minutesSinceProgress);
                    }

                    if (branchGarbageCollectorService != null && work.reviewTasksWithPr() > 0) {
                        List<ProjectEntity> candidateProjects = new ArrayList<>(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active));
                        candidateProjects.addAll(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.stalled));
                        for (ProjectEntity project : candidateProjects) {
                            List<TaskEntity> reviewTasks = taskRepository.findByProjectIdAndStatusOrderByPriorityDescCreatedAtAsc(project.getId(), TaskStatus.review);
                            for (TaskEntity t : reviewTasks) {
                                var prOpt = julesSessionRepository.findByTaskId(t.getId()).stream()
                                        .filter(s -> s.getPrUrl() != null && !s.getPrUrl().isBlank())
                                        .findFirst();
                                if (prOpt.isPresent()) {
                                    String prUrl = prOpt.get().getPrUrl();
                                    String prNumStr = prUrl.substring(prUrl.lastIndexOf("/") + 1);
                                    try {
                                        int prNum = Integer.parseInt(prNumStr);
                                        String branch = gitHubPullRequestService.fetchPullRequestByNumber(project, prNum)
                                                .map(com.eneik.production.services.github.GitHubPullRequestService.GitHubPullRequest::headRef)
                                                .orElse(null);
                                        branchGarbageCollectorService.retireAbandonedBranchAndPR(project, t, branch, prNum, "System Stall auto-recovery (> " + minutesSinceProgress + "m idle)");
                                    } catch (Exception ex) {
                                        log.warn("Continuous Orchestration: Failed to parse/retire PR #{} for task {}: {}", prNumStr, t.getId(), ex.getMessage());
                                    }
                                }
                            }
                        }
                    } else {
                        log.warn("SYSTEM STALLED: Branch Garbage Collector not triggered because no review task with a PR URL is actionable.");
                    }
                } else {
                    setSystemStatus("undetermined");
                }
            } else {
                List<com.eneik.production.models.persistence.AccountEntity> operational = accountRepository.findAll().stream()
                        .filter(a -> a.getStatus() != com.eneik.production.models.persistence.AccountStatus.decommissioned)
                        .toList();
                long disabledCount = operational.stream().filter(a -> !a.isEnabled()).count();
                if (!operational.isEmpty() && disabledCount == operational.size()) {
                    log.error("SYSTEM STALLED: all {} operational accounts are disabled (enabled=false); actionable work cannot be dispatched: {}.",
                            disabledCount, work.describe());
                    setSystemStatus("stalled");
                    List<ProjectEntity> activeProjects = projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active);
                    for (ProjectEntity project : activeProjects) {
                        project.setStatus(ProjectStatus.stalled);
                        projectRepository.save(project);
                        log.warn("Continuous Orchestration: Project {} marked as STALLED due to disabled operational accounts",
                                project.getSlug());
                    }
                } else {
                    setSystemStatus(lastProgress == null ? "undetermined" : "busy_with_actionable_work");
                }
            }
        } catch (Exception e) {
            log.error("Continuous Orchestration: Failed to run system stall check", e);
        }
    }

    SystemWorkSnapshot systemWorkSnapshot() {
        List<ProjectEntity> targetProjects = new ArrayList<>(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active));
        targetProjects.addAll(projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.stalled));
        List<TaskEntity> activeProjectTasks = targetProjects.stream()
                .flatMap(project -> taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId()).stream())
                .toList();
        quarantineUndispatchableQueuedTasks(activeProjectTasks);
        long queuedTasks = activeProjectTasks.stream()
                .filter(ContinuousOrchestrationService::isDispatchableQueuedWorkForStallCheck)
                .count();
        long pendingWishlists = targetProjects.stream()
                .flatMap(project -> wishlistRepository.findByProjectId(project.getId()).stream())
                .filter(com.eneik.production.models.persistence.WishlistEntity::movable)
                .count();
        // Only work THIS factory can still move counts as stalled-able (2026-08-30, plan §4.43). A task
        // that is claimed with a live Jules session is not idle work - it has already been dispatched and
        // the factory is waiting on another system, which is not a stall of the factory. Sessions here run
        // 117 seconds to twenty hours, mean thirty-nine minutes (measured over 115 compiler sessions), so
        // "no dispatch or merge for N minutes while one session runs" describes normal waiting.
        //
        // Measured overnight 29->30.08: 122 identical SYSTEM STALLED errors, every one of them printing
        // queuedTasks=0, pendingOrCompilingWishlists=0, activeNonTerminalTasks=1 - one task in flight and
        // nothing else. `stalled` is a globally blocking state, so those verdicts denied ORCHESTRATE and
        // both dispatch actions for 241 ticks, including the compilation of client requirements returned
        // to the queue at 00:29.
        //
        // The distinction is the one this codebase already defines once: JulesSessionEntity.isActive.
        long activeNonTerminalTasks = activeProjectTasks.stream()
                .filter(task -> task.getStatus() == TaskStatus.claimed
                        || task.getStatus() == TaskStatus.in_progress
                        || task.getStatus() == TaskStatus.pending_review
                        || task.getStatus() == TaskStatus.review)
                .filter(task -> julesSessionRepository.findByTaskId(task.getId()).stream()
                        .noneMatch(com.eneik.production.models.persistence.JulesSessionEntity::isActive))
                .count();
        long reviewTasksWithPr = activeProjectTasks.stream()
                .filter(task -> task.getStatus() == TaskStatus.review)
                .filter(task -> julesSessionRepository.findByTaskId(task.getId()).stream()
                        .anyMatch(session -> session.getPrUrl() != null && !session.getPrUrl().isBlank()))
                .count();
        return new SystemWorkSnapshot(queuedTasks, pendingWishlists, activeNonTerminalTasks, reviewTasksWithPr);
    }

    private void quarantineUndispatchableQueuedTasks(List<TaskEntity> tasks) {
        for (TaskEntity task : tasks) {
            if (task.getStatus() == TaskStatus.queued) {
                if (task.getDependsOn() != null && task.getDependsOn().getStatus() != TaskStatus.done
                        && task.getDependsOn().getStatus() != TaskStatus.spike_completed
                        && task.getDependsOn().getStatus() != TaskStatus.failed
                        && task.getDependsOn().getStatus() != TaskStatus.blocked) {
                    continue;
                }
                boolean targetUndetermined = task.getDependsOn() == null
                        && (task.getTargetContext() == null || task.getTargetContext().isUndetermined());
                boolean dispatchRejected = task.getJulesDispatchStatus() != null && task.getJulesDispatchStatus().startsWith("Dispatch rejected");
                if (targetUndetermined || dispatchRejected) {
                    log.warn("Continuous Orchestration: Quarantining non-dispatchable queued task {} (targetContext={}, dispatchStatus={}) to BLOCKED",
                            task.getId(), task.getTargetContext(), task.getJulesDispatchStatus());
                    task.setStatus(TaskStatus.blocked);
                    if (task.getJulesDispatchStatus() == null || !task.getJulesDispatchStatus().startsWith("Dispatch rejected")) {
                        task.setJulesDispatchStatus("Dispatch rejected: target context is undetermined");
                    }
                    taskRepository.save(task);
                }
            }
        }
    }

    static boolean isDispatchableQueuedWorkForStallCheck(TaskEntity task) {
        if (task == null || task.getStatus() != TaskStatus.queued) {
            return false;
        }
        if (task.getDependsOn() == null && (task.getTargetContext() == null || task.getTargetContext().isUndetermined())) {
            return false;
        }
        if (task.getJulesDispatchStatus() != null && task.getJulesDispatchStatus().startsWith("Dispatch rejected")) {
            return false;
        }
        TaskEntity dep = task.getDependsOn();
        if (dep == null) {
            return true;
        }
        TaskStatus depStatus = dep.getStatus();
        return depStatus == null
                || depStatus == TaskStatus.done
                || depStatus == TaskStatus.spike_completed
                || depStatus == TaskStatus.failed
                || depStatus == TaskStatus.blocked;
    }

    private com.eneik.production.dto.operational.FlowCoreDto refreshFlowSnapshot(
            ProjectEntity project,
            com.eneik.production.dto.operational.FlowCoreDto previous) {
        try {
            com.eneik.production.dto.operational.FlowCoreDto refreshed = operationalPolicyService.snapshot(project.getId());
            return refreshed != null ? refreshed : previous;
        } catch (Exception e) {
            log.debug("Continuous Orchestration: flow snapshot refresh failed for project {}: {}",
                    project.getId(), e.getMessage());
            return previous;
        }
    }

    static boolean isProjectStarvingForAutonomy(com.eneik.production.dto.operational.FlowCoreDto flowSnapshot) {
        if (flowSnapshot == null || flowSnapshot.snapshot() == null) {
            return false;
        }
        var counts = flowSnapshot.snapshot().counts();
        var evidence = flowSnapshot.snapshot().evidence();
        if (counts == null || evidence == null) {
            return false;
        }
        if ("GITHUB_RATE_LIMITED".equals(flowSnapshot.snapshot().currentState())
                || "BLOCKED_BY_DUPLICATE_CONTENT".equals(flowSnapshot.snapshot().currentState())) {
            return false;
        }
        boolean nothingInFlight = counts.activeTasks() == 0
                && counts.queuedTasks() == 0
                && counts.reviewTasks() == 0
                && evidence.openSessions() == 0
                && evidence.pendingWishlist() == 0
                && evidence.compilingWishlist() == 0;
        if (!nothingInFlight) {
            return false;
        }
        boolean incompleteProduct = !counts.decompositionComplete()
                || (counts.totalFeatures() > 0 && counts.completeFeatures() < counts.totalFeatures())
                || (counts.totalDeliverables() > 0 && counts.mergedDeliverables() < counts.totalDeliverables())
                || counts.failedTasksTotal() > 0;
        return incompleteProduct && !"DELIVERED".equals(flowSnapshot.snapshot().currentState());
    }

    record SystemWorkSnapshot(long queuedTasks, long pendingWishlists, long activeNonTerminalTasks, long reviewTasksWithPr) {
        boolean hasActionableWork() {
            return queuedTasks > 0 || pendingWishlists > 0 || activeNonTerminalTasks > 0;
        }

        String describe() {
            return "queuedTasks=" + queuedTasks
                    + ", pendingOrCompilingWishlists=" + pendingWishlists
                    + ", activeNonTerminalTasks=" + activeNonTerminalTasks
                    + ", reviewTasksWithPr=" + reviewTasksWithPr;
        }
    }

    private void setSystemStatus(String status) {
        // Best-effort only: system_status is observational, never let a settings write break orchestration.
        try {
            settingsService.save("system_stall_status", status);
        } catch (Exception e) {
            log.debug("Continuous Orchestration: could not persist system status '{}': {}", status, e.getMessage());
        }
    }

    @Scheduled(cron = "${jules.daily-limit-reset-cron:0 5 0 * * ?}")
    @Transactional
    public void resetDailyLimitedAccounts() {
        int reset = accountHealthService.resetDailyLimitedAccounts();
        if (reset > 0) {
            log.info("Continuous Orchestration: Reset {} Jules account(s) from daily_limited to idle", reset);
        }
        accountRepository.resetDailySessionCounts();
        if (reset > 0 && projectFlowService != null) {
            try {
                int requeued = projectFlowService.requeueUntestedTasksOnRestoredCapacity();
                if (requeued > 0) {
                    log.info("Continuous Orchestration: Requeued {} untested task(s) on daily limit reset", requeued);
                }
            } catch (Exception e) {
                log.warn("Continuous Orchestration: failed to requeue untested tasks on daily limit reset: {}", e.getMessage());
            }
        }
    }

    // api_blocked accounts otherwise stay blocked indefinitely once nothing left references them (e.g. the
    // project that blocked them finished or was abandoned) - no other scheduled job ever revisits them, so
    // a block picked up on one project silently starves every future project of that account forever.
    // 2026-08-01: the actual recovery math (data-driven, median+z*sigma of observed recovery durations,
    // falling back to exponential backoff when too few samples exist) now lives entirely in
    // AccountHealthService - this is just the scheduled trigger.
    @Scheduled(fixedRateString = "${jules.blocked-account-recovery-rate-ms:900000}")
    @Transactional
    public void recoverStaleBlockedAccounts() {
        int recovered = accountHealthService.recoverEligibleAccounts();
        if (recovered > 0) {
            log.info("Continuous Orchestration: Reset {} Jules account(s) from api_blocked to idle for retry", recovered);
        }
    }

    @Transactional
    public void repairMisclassifiedJulesAccountLimits() {
        int repaired = accountHealthService.reclassifyPreconditionDailyLimitedAccounts();
        if (repaired > 0) {
            log.warn("Continuous Orchestration: Reclassified {} Jules account(s) from daily_limited to api_blocked because the latest evidence is precondition/API refusal, not quota", repaired);
        }
    }

    @org.springframework.beans.factory.annotation.Value("${eneik.jules.enabled:false}")
    private boolean julesFeatureEnabled = false;

    private void pollActiveJulesSessions() {
        try {
            // Status pushed into the query (2026-08-28): four statuses are wanted, and asking for them
            // costs the answer instead of every session ever created, on a 60-second tick.
            List<com.eneik.production.models.persistence.JulesSessionEntity> activeSessions = julesSessionRepository
                    .findByStatusIn(java.util.List.of("running", "queued", "revising", "pr_opened")).stream()
                    .filter(s -> "running".equals(s.getStatus())
                            || "queued".equals(s.getStatus())
                            || "revising".equals(s.getStatus())
                            || "stuck".equals(s.getStatus()))
                    .filter(s -> julesFeatureEnabled
                            || com.eneik.production.services.jules.JulesApiClient.isSovereignSessionId(s.getExternalSessionId())
                            || (s.getWorkerEngine() != null && !"JULES".equalsIgnoreCase(s.getWorkerEngine())))
                    .toList();
            for (com.eneik.production.models.persistence.JulesSessionEntity session : activeSessions) {
                taskRepository.findById(session.getTaskId())
                        .map(task -> task.getProject())
                        .ifPresentOrElse(
                                project -> LogScope.project(project.getId()),
                                LogScope::system
                        );
                try {
                    julesDispatchService.pollStatus(session.getId());
                } catch (Exception e) {
                    log.error("Failed to poll status for Jules session {}", session.getId(), e);
                } finally {
                    LogScope.clear();
                }
            }
        } catch (Exception e) {
            log.error("Failed to poll active Jules sessions", e);
        }
    }

    public static boolean isMainCiRecoveryNeeded(com.eneik.production.dto.operational.FlowCoreDto flowSnapshot) {
        if (flowSnapshot == null || flowSnapshot.snapshot() == null) {
            return false;
        }
        String state = flowSnapshot.snapshot().currentState();
        boolean isRed = flowSnapshot.snapshot().counts() != null
                && "failure".equalsIgnoreCase(flowSnapshot.snapshot().counts().mainCiStatus());
        return "BLOCKED_BY_MAIN_CI".equals(state) || isRed;
    }

    /**
     * KARL_POPPER_01_FALSIFICATION_HARNESS (D008):
     * Constructive falsification harness safely resolving BLOCKED_BY_MAIN_CI.
     * When main branch CI check-runs fail (e.g. TelemetryMetricsServiceTest, InternalServiceTest),
     * rather than deadlocking the factory or unblocking blindly, the harness:
     * 1) Identifies the specific failing test classes from CI reports and evidence.
     * 2) Constructs an atomic, targeted recovery wishlist/task (MAIN_CI_RECOVERY).
     * 3) Bypasses regular non-recovery task dispatch and routes recovery work directly to workers.
     * 4) Unblocks forward progress safely once the tests are verified green by LocalVerificationRunner.
     */
    public MainCiRecoveryResult recoverFailingMainCi(ProjectEntity project, com.eneik.production.dto.operational.FlowCoreDto flowSnapshot) {
        if (project == null || !isMainCiRecoveryNeeded(flowSnapshot)) {
            return MainCiRecoveryResult.clean();
        }

        // 1. Identify failing tests from evidence, check-runs, or surefire reports
        List<String> failingTests = extractFailingMainCiTests(project, flowSnapshot);
        String blockingReason = (flowSnapshot != null && flowSnapshot.snapshot() != null
                && flowSnapshot.snapshot().blockingReason() != null)
                ? flowSnapshot.snapshot().blockingReason().trim()
                : "";
        String failingSummary = !failingTests.isEmpty()
                ? String.join(", ", failingTests)
                : (!blockingReason.isEmpty() ? blockingReason : "main branch CI verification (mvn test)");

        // 2. Check if a recovery task, wishlist, or open recovery PR is already in progress
        List<TaskEntity> recentTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        List<WishlistEntity> recoveryWishlists = wishlistRepository.findByProjectIdAndSourceAndStatusIn(
                project.getId(),
                WishlistSource.self_falsification,
                List.of(WishlistStatus.pending, WishlistStatus.compiling, WishlistStatus.converted_to_task)
        );
        java.util.Set<UUID> mainCiRecoveryWishlistIds = new java.util.HashSet<>();
        for (WishlistEntity w : recoveryWishlists) {
            if (w != null && w.getId() != null && "MAIN_CI_RECOVERY".equals(w.getTocConstraintRef())) {
                mainCiRecoveryWishlistIds.add(w.getId());
            }
        }

        for (TaskEntity task : recentTasks) {
            if (isLiveNonTerminalTask(task) && isMainCiRecoveryTask(task, mainCiRecoveryWishlistIds)) {
                log.info("Continuous Orchestration: MAIN_CI_RECOVERY task {} (status={}) already in flight for project {}",
                        task.getId(), task.getStatus(), project.getName());
                if (task.getStatus() == TaskStatus.queued && projectFlowService != null) {
                    try {
                        projectFlowService.dispatchQueuedTasks(project.getId());
                    } catch (Exception ignored) {
                    }
                }
                return MainCiRecoveryResult.inProgress(task.getId(), failingTests, "Recovery task already active: " + task.getId());
            }
        }

        boolean hasActiveWishlist = recoveryWishlists.stream()
                .anyMatch(w -> isActiveRecoveryWishlist(w, "MAIN_CI_RECOVERY", recentTasks));

        if (hasActiveWishlist) {
            log.info("Continuous Orchestration: MAIN_CI_RECOVERY wishlist already pending/compiling for project {}", project.getName());
            if (projectFlowService != null) {
                try {
                    projectFlowService.orchestrate(project.getId());
                    dispatchQueuedTasksIfAny(project.getId());
                } catch (Exception ignored) {
                }
            }
            return MainCiRecoveryResult.inProgress(null, failingTests, "Recovery wishlist already pending");
        }

        if (gitHubPullRequestService != null) {
            java.util.Set<UUID> recoveryTaskIds = new java.util.HashSet<>();
            for (TaskEntity task : recentTasks) {
                if (task != null && task.getId() != null && isMainCiRecoveryTask(task, mainCiRecoveryWishlistIds)) {
                    recoveryTaskIds.add(task.getId());
                }
            }
            for (com.eneik.production.services.github.GitHubPullRequestService.GitHubPullRequest pr : gitHubPullRequestService.fetchOpenPullRequests(project)) {
                if (pr != null && !pr.closed() && !pr.merged() && isMainCiRecoveryPullRequest(pr, recoveryTaskIds)) {
                    log.info("Continuous Orchestration: open MAIN_CI_RECOVERY PR #{} ({}) already pending review for project {}",
                            pr.number(), pr.headRef(), project.getName());
                    return MainCiRecoveryResult.inProgress(null, failingTests, "Recovery PR already open: #" + pr.number());
                }
            }
        }

        // 3. Create targeted Popperian falsification recovery wishlist
        WishlistEntity wishlist = new WishlistEntity();
        wishlist.setProjectId(project.getId());
        wishlist.setTargetContext(com.eneik.production.models.persistence.TargetContext.PRODUCT_CODEBASE);
        wishlist.setSource(WishlistSource.self_falsification);
        wishlist.setSourceRoleTag("BARCAN-TAG-06");
        wishlist.setTocConstraintRef("MAIN_CI_RECOVERY");
        wishlist.setStatus(WishlistStatus.pending);
        wishlist.setLeanValue(com.eneik.production.models.persistence.LeanValue.essential);
        wishlist.setSixSigmaMetric("falsification_run_rate");
        wishlist.setCynefinDomain("clear");
        wishlist.setJtbd("When main branch CI fails, I want automated targeted recovery tasks created and dispatched, "
                + "so that the factory safely unblocks BLOCKED_BY_MAIN_CI without manual operator intervention.");
        java.util.Optional<com.eneik.production.services.github.GitHubPullRequestService.FlywayCollisionBrief> collisionBrief =
                (gitHubPullRequestService != null)
                        ? gitHubPullRequestService.buildFlywayCollisionBrief(project, "main")
                        : java.util.Optional.empty();
        String collisionBriefText = collisionBrief
                .filter(com.eneik.production.services.github.GitHubPullRequestService.FlywayCollisionBrief::hasCollisions)
                .map(com.eneik.production.services.github.GitHubPullRequestService.FlywayCollisionBrief::formatBrief)
                .orElse("");

        if (failingTests.isEmpty()) {
            wishlist.setContent("KARL_POPPER_01_FALSIFICATION_HARNESS (D008): Main branch CI is failing ("
                    + failingSummary + "). Diagnose and repair existing failing tests or build errors in the "
                    + "repository using mvn test (do not invent non-existent test classes), repair underlying "
                    + "services and assertions, verify clean in Docker Maven, and restore main branch CI to green."
                    + (collisionBriefText.isEmpty() ? "" : "\n\n" + collisionBriefText));
            wishlist.setAcceptanceCriteria("Given main branch CI failure (" + failingSummary + "), "
                    + "When existing tests and build are diagnosed and repaired (mvn test)"
                    + (collisionBriefText.isEmpty() ? "" : " and each colliding Flyway migration group is consolidated into one canonical migration without renaming to new versions (with contract tests rebound)")
                    + " and verified by LocalVerificationRunner, Then all tests pass and main branch CI returns to success.");
            wishlist.setDod("KARL_POPPER_01_FALSIFICATION_HARNESS (D008): 100% of existing main branch tests "
                    + "pass cleanly (mvn test; resolved: " + failingSummary + "); "
                    + (collisionBriefText.isEmpty() ? "" : "all colliding Flyway version groups consolidated to one canonical file each, duplicate tables removed, referencing src/test contracts rebound; ")
                    + "zero failures on main CI.");
        } else {
            wishlist.setContent("KARL_POPPER_01_FALSIFICATION_HARNESS (D008): Main branch CI is failing due to tests: "
                    + failingSummary + ". Construct a targeted falsification harness, repair existing test assertions "
                    + "and underlying services, verify clean in Docker Maven (mvn test), "
                    + "and restore main branch CI to green."
                    + (collisionBriefText.isEmpty() ? "" : "\n\n" + collisionBriefText));
            wishlist.setAcceptanceCriteria("Given failing tests on main branch (" + failingSummary + "), "
                    + "When targeted recovery is executed"
                    + (collisionBriefText.isEmpty() ? "" : " (consolidating colliding Flyway migrations into one canonical file per group without renaming and rebinding contract tests)")
                    + " and verified by LocalVerificationRunner, Then all tests pass and main branch CI returns to success.");
            wishlist.setDod("KARL_POPPER_01_FALSIFICATION_HARNESS (D008): 100% of failing main branch tests ("
                    + failingSummary + ") pass cleanly (mvn test); "
                    + (collisionBriefText.isEmpty() ? "" : "colliding Flyway migration groups consolidated without renaming and contract tests rebound; ")
                    + "zero failures on main CI.");
        }

        wishlistRepository.save(wishlist);
        log.warn("Popper D008: Created targeted MAIN_CI_RECOVERY wishlist {} for project {} (failing: {})",
                wishlist.getId(), project.getName(), failingSummary);

        // 4. Compile and dispatch immediately
        if (projectFlowService != null) {
            try {
                projectFlowService.orchestrate(project.getId());
                dispatchQueuedTasksIfAny(project.getId());
            } catch (Exception e) {
                log.error("Continuous Orchestration: Failed to orchestrate MAIN_CI_RECOVERY wishlist: {}", e.getMessage());
            }
        }

        return MainCiRecoveryResult.triggered(wishlist.getId(), failingTests, "Created MAIN_CI_RECOVERY wishlist: " + wishlist.getId());
    }

    private boolean hasActiveSelfFalsificationWishlist(
            UUID projectId,
            String tocConstraintRef,
            List<TaskEntity> recentTasks
    ) {
        return wishlistRepository.findByProjectIdAndSourceAndStatusIn(
                projectId,
                WishlistSource.self_falsification,
                List.of(WishlistStatus.pending, WishlistStatus.compiling, WishlistStatus.converted_to_task)
        ).stream().anyMatch(w -> isActiveRecoveryWishlist(w, tocConstraintRef, recentTasks));
    }

    private static boolean isActiveRecoveryWishlist(
            WishlistEntity wishlist,
            String tocConstraintRef,
            List<TaskEntity> recentTasks
    ) {
        if (wishlist == null || !tocConstraintRef.equals(wishlist.getTocConstraintRef())) {
            return false;
        }
        if (wishlist.decompositionRefused()) {
            return false;
        }
        if (wishlist.movable()) {
            return true;
        }
        if (wishlist.getStatus() == WishlistStatus.converted_to_task) {
            return hasLiveTaskForWishlist(wishlist, recentTasks);
        }
        return false;
    }

    private static boolean hasLiveTaskForWishlist(WishlistEntity wishlist, List<TaskEntity> recentTasks) {
        if (recentTasks == null || recentTasks.isEmpty()) {
            return false;
        }
        UUID wishlistId = wishlist.getId();
        for (TaskEntity task : recentTasks) {
            if (!isLiveNonTerminalTask(task)) {
                continue;
            }
            if (wishlistId == null || task.getSourceWishlistId() == null || wishlistId.equals(task.getSourceWishlistId())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLiveNonTerminalTask(TaskEntity task) {
        if (task == null || task.getStatus() == null) {
            return false;
        }
        return task.getStatus() == TaskStatus.queued
                || task.getStatus() == TaskStatus.claimed
                || task.getStatus() == TaskStatus.in_progress
                || task.getStatus() == TaskStatus.review
                || task.getStatus() == TaskStatus.pending_review;
    }

    private static boolean isMainCiRecoveryTask(TaskEntity task, java.util.Set<UUID> mainCiRecoveryWishlistIds) {
        if (task == null) {
            return false;
        }
        if (task.getSourceWishlistId() != null && mainCiRecoveryWishlistIds != null
                && mainCiRecoveryWishlistIds.contains(task.getSourceWishlistId())) {
            return true;
        }
        if (task.getPayload() != null) {
            String tocRef = task.getPayload().path("toc_constraint_ref").asText(null);
            if ("MAIN_CI_RECOVERY".equals(tocRef)) {
                return true;
            }
            String camelTocRef = task.getPayload().path("tocConstraintRef").asText(null);
            if ("MAIN_CI_RECOVERY".equals(camelTocRef)) {
                return true;
            }
        }
        String title = task.getTitle();
        return title != null && (title.contains("MAIN_CI_RECOVERY")
                || title.contains("Failing main branch tests")
                || title.contains("KARL_POPPER_01_FALSIFICATION_HARNESS"));
    }

    private static boolean isMainCiRecoveryPullRequest(
            com.eneik.production.services.github.GitHubPullRequestService.GitHubPullRequest pr,
            java.util.Set<UUID> recoveryTaskIds
    ) {
        if (pr == null) {
            return false;
        }
        String headRef = pr.headRef();
        if (headRef != null && recoveryTaskIds != null) {
            for (UUID taskId : recoveryTaskIds) {
                if (headRef.contains(taskId.toString())) {
                    return true;
                }
            }
        }
        String title = pr.title();
        return title != null && (title.contains("MAIN_CI_RECOVERY")
                || title.contains("Failing main branch tests")
                || title.contains("KARL_POPPER_01_FALSIFICATION_HARNESS"));
    }

    private void dispatchQueuedTasksIfAny(UUID projectId) {
        if (taskRepository != null && taskRepository.countByProjectIdAndStatus(projectId, TaskStatus.queued) > 0) {
            projectFlowService.dispatchQueuedTasks(projectId);
        }
    }

    private List<String> extractFailingMainCiTests(ProjectEntity project, com.eneik.production.dto.operational.FlowCoreDto flowSnapshot) {
        List<String> tests = new ArrayList<>();
        String detail = null;
        if (flowSnapshot != null && flowSnapshot.snapshot() != null) {
            detail = flowSnapshot.snapshot().blockingReason();
        }

        if (detail != null && !detail.isBlank()) {
            Matcher matcher = FAILING_TEST_CLASS_PATTERN.matcher(detail);
            while (matcher.find()) {
                String testName = matcher.group();
                if (!tests.contains(testName)) {
                    tests.add(testName);
                }
            }
        }

        if (project != null && project.getWorkspacePath() != null) {
            try {
                Path surefireDir = Path.of(project.getWorkspacePath(), "target/surefire-reports");
                if (Files.isDirectory(surefireDir)) {
                    try (var stream = Files.list(surefireDir)) {
                        for (Path p : stream.toList()) {
                            String fn = p.getFileName().toString();
                            if (fn.endsWith(".txt") && !fn.startsWith("TEST-")) {
                                String testName = fn.substring(0, fn.length() - 4);
                                int lastDot = testName.lastIndexOf('.');
                                if (lastDot >= 0) testName = testName.substring(lastDot + 1);
                                String content = Files.readString(p, StandardCharsets.UTF_8);
                                if (content.contains("FAILURE!") || content.contains("ERROR!")) {
                                    if (!tests.contains(testName)) {
                                        tests.add(testName);
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        return tests;
    }

    public record MainCiRecoveryResult(
            boolean recoveryActive,
            String status,
            List<String> failingTests,
            UUID recoveryTaskId,
            UUID recoveryWishlistId,
            String explanation
    ) {
        public static MainCiRecoveryResult clean() {
            return new MainCiRecoveryResult(false, "CLEAN", List.of(), null, null, "Main branch CI is healthy");
        }

        public static MainCiRecoveryResult inProgress(UUID taskId, List<String> failingTests, String explanation) {
            return new MainCiRecoveryResult(true, "IN_PROGRESS", failingTests, taskId, null, explanation);
        }

        public static MainCiRecoveryResult triggered(UUID wishlistId, List<String> failingTests, String explanation) {
            return new MainCiRecoveryResult(true, "TRIGGERED", failingTests, null, wishlistId, explanation);
        }
    }

    /**
     * NIKLAS_LUHMANN_01_AUTOPOIETIC_CLOSURE [D014]: Perpetual Autopoiesis (Mechanism #8).
     * Eliminates passive standby simulacra. When the project queue has drained, the factory
     * actively examines the repository for institutional purity (D010), chat session continuity (D002),
     * dynamic document generation (D003), and targeted packaging (D007).
     */
    public boolean isPerpetualAutopoiesisEvolutionNeeded(ProjectEntity project, com.eneik.production.dto.operational.FlowCoreDto flowSnapshot) {
        if (!perpetualAutopoiesisEnabled) {
            return false;
        }
        if (project == null || flowSnapshot == null || flowSnapshot.snapshot() == null || flowSnapshot.snapshot().counts() == null) {
            return false;
        }
        // Active if project is operational (not frozen or archived) and queue has drained (0 queued, 0 active, 0 review)
        if (project.getStatus() == com.eneik.production.models.persistence.ProjectStatus.frozen
                || project.getStatus() == com.eneik.production.models.persistence.ProjectStatus.archived) {
            return false;
        }
        if (isProjectStarvingForAutonomy(flowSnapshot)) {
            return false;
        }
        var evidence = flowSnapshot.snapshot().evidence();
        if (evidence != null && (evidence.pendingWishlist() > 0 || evidence.compilingWishlist() > 0)) {
            return false;
        }
        var counts = flowSnapshot.snapshot().counts();
        return counts.queuedTasks() == 0 && counts.activeTasks() == 0 && counts.reviewTasks() == 0;
    }

    public record AutopoiesisEvolutionResult(
            boolean evolutionTriggered,
            String status,
            UUID wishlistId,
            String targetConstraint,
            String explanation
    ) {
        public static AutopoiesisEvolutionResult notNeeded(String explanation) {
            return new AutopoiesisEvolutionResult(false, "NOT_NEEDED", null, null, explanation);
        }

        public static AutopoiesisEvolutionResult inProgress(UUID wishlistId, String explanation) {
            return new AutopoiesisEvolutionResult(true, "IN_PROGRESS", wishlistId, "PERPETUAL_AUTOPOIESIS", explanation);
        }

        public static AutopoiesisEvolutionResult triggered(UUID wishlistId, String explanation) {
            return new AutopoiesisEvolutionResult(true, "TRIGGERED", wishlistId, "PERPETUAL_AUTOPOIESIS", explanation);
        }
    }

    public AutopoiesisEvolutionResult triggerPerpetualAutopoiesisEvolution(ProjectEntity project, com.eneik.production.dto.operational.FlowCoreDto flowSnapshot) {
        if (!perpetualAutopoiesisEnabled) {
            return AutopoiesisEvolutionResult.notNeeded("Perpetual autopoiesis disabled by Operator directive (strict Pull mode)");
        }
        if (project == null || project.getId() == null) {
            return AutopoiesisEvolutionResult.notNeeded("No active project");
        }

        List<TaskEntity> recentTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());

        // 1. Guard against duplicate evolution items in flight
        boolean hasActiveAutopoiesis = hasActiveSelfFalsificationWishlist(
                project.getId(),
                "PERPETUAL_AUTOPOIESIS",
                recentTasks
        );

        if (hasActiveAutopoiesis) {
            return AutopoiesisEvolutionResult.inProgress(null, "Autopoiesis evolution already in flight");
        }

        // Check recent tasks for active in-flight task with this constraint
        for (TaskEntity task : recentTasks) {
            if (task.getStatus() == TaskStatus.queued || task.getStatus() == TaskStatus.in_progress || task.getStatus() == TaskStatus.review) {
                if (task.getTitle() != null && task.getTitle().contains("PERPETUAL_AUTOPOIESIS")) {
                    return AutopoiesisEvolutionResult.inProgress(null, "Autopoiesis task already in flight: " + task.getId());
                }
            }
        }

        // 2. Synthesize targeted evolutionary wishlist for Mechanism #8
        WishlistEntity wishlist = new WishlistEntity();
        wishlist.setProjectId(project.getId());
        wishlist.setTargetContext(com.eneik.production.models.persistence.TargetContext.PRODUCT_CODEBASE);
        wishlist.setSource(WishlistSource.self_falsification);
        wishlist.setSourceRoleTag("BARCAN-TAG-11");
        wishlist.setTocConstraintRef("PERPETUAL_AUTOPOIESIS");
        wishlist.setStatus(WishlistStatus.pending);
        wishlist.setLeanValue(com.eneik.production.models.persistence.LeanValue.essential);
        wishlist.setSixSigmaMetric("institutional_purity_index");
        wishlist.setCynefinDomain("clear");
        wishlist.setContent("NIKLAS_LUHMANN_01_AUTOPOIETIC_CLOSURE (D014 / Mechanism #8): Continuous autonomous evolution: "
                + "1) Eliminate UI abstraction leaks (D010: purge DeepSeek branding and 1713 document counters; enforce institutional branding); "
                + "2) Temporal chat continuity (D002: bind chat sessions to localStorage and backend session state); "
                + "3) Dynamic document generator (D003: implement /api/generate/docx, /api/generate/xlsx, /api/generate/pdf); "
                + "4) Targeted packaging (D007: replace static 15-document mock download with dynamic targeted bundle generation).");
        wishlist.setJtbd("When product queue is idle, the factory must continuously evolve and harden product quality without waiting for human intervention.");
        wishlist.setAcceptanceCriteria("Given an idle factory state, "
                + "When perpetual autopoiesis triggers, "
                + "Then institutional UI purity is verified (zero DeepSeek/1713 leaks), chat session continuity is persistent, and dynamic generation endpoints are functional.");
        wishlist.setDod("Mechanism #8 verified: D010, D002, D003, D007 and D014 compliance 100% green.");

        wishlistRepository.save(wishlist);
        log.info("Luhmann D014: Triggered PERPETUAL_AUTOPOIESIS evolution wishlist {} for project {}",
                wishlist.getId(), project.getName());

        return AutopoiesisEvolutionResult.triggered(wishlist.getId(), "Triggered PERPETUAL_AUTOPOIESIS evolution");
    }
}
