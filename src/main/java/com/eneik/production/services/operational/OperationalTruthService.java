package com.eneik.production.services.operational;

import com.eneik.production.dto.operational.OperationalTruthDto;
import com.eneik.production.kaizen.model.DefectJournalEntity;
import com.eneik.production.kaizen.repository.DefectJournalRepository;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.PrReviewEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.models.persistence.WishlistEntity;
import com.eneik.production.models.persistence.WishlistStatus;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.PrReviewRepository;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.repositories.WishlistRepository;
import com.eneik.production.services.ClientDeliverableReadinessService;
import com.eneik.production.services.dashboard.SystemStatusService;
import com.eneik.production.services.task.TaskTitleBuilder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class OperationalTruthService {
    /**
     * Freshness window for accumulating positive delivery/verification evidence
     * (ELVIN_GOLDMAN_21_ASYMMETRIC_TRUST_DYNAMICS / D010 Data lineage loss).
     * Older evidence does not hold trust at 1.0 forever.
     */
    public static final Duration TRUST_RECENCY_WINDOW = Duration.ofDays(30);

    private static final Set<String> REVIEW_FAILING_STATUSES = Set.of(
            "failure", "failing", "conflict", "escalated", "closed_unmerged", "invalid_pr", "unowned"
    );
    private static final Set<String> REVIEW_PENDING_STATUSES = Set.of("pending", "unavailable", "success", "conflict");
    private static final Set<String> OPEN_SESSION_STATUSES = Set.of("queued", "running", "pr_opened");
    private static final Set<TaskStatus> TERMINAL_TASK_STATUSES =
            Set.of(TaskStatus.done, TaskStatus.failed, TaskStatus.spike_completed);

    private final ProjectRepository projectRepository;
    private final TaskRepository taskRepository;
    private final WishlistRepository wishlistRepository;
    private final JulesSessionRepository julesSessionRepository;
    private final PrReviewRepository prReviewRepository;
    private final DefectJournalRepository defectJournalRepository;
    private final ClientDeliverableReadinessService readinessService;
    private final SystemStatusService systemStatusService;
    private final com.eneik.production.services.ProjectFlowService projectFlowService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.services.quality.ProcessControlService processControlService;

    public OperationalTruthService(ProjectRepository projectRepository,
                                   TaskRepository taskRepository,
                                   WishlistRepository wishlistRepository,
                                   JulesSessionRepository julesSessionRepository,
                                   PrReviewRepository prReviewRepository,
                                   DefectJournalRepository defectJournalRepository,
                                   ClientDeliverableReadinessService readinessService,
                                   SystemStatusService systemStatusService,
                                   com.eneik.production.services.ProjectFlowService projectFlowService) {
        this.projectRepository = projectRepository;
        this.taskRepository = taskRepository;
        this.wishlistRepository = wishlistRepository;
        this.julesSessionRepository = julesSessionRepository;
        this.prReviewRepository = prReviewRepository;
        this.defectJournalRepository = defectJournalRepository;
        this.readinessService = readinessService;
        this.systemStatusService = systemStatusService;
        this.projectFlowService = projectFlowService;
    }

    public void setProcessControlService(com.eneik.production.services.quality.ProcessControlService processControlService) {
        this.processControlService = processControlService;
    }

    @Transactional(readOnly = true)
    public OperationalTruthDto build(UUID projectId) {
        ProjectEntity project = projectRepository.findById(projectId)
                .orElseThrow(() -> new IllegalArgumentException("Project not found: " + projectId));
        List<TaskEntity> allProjectTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId);
        long archivedBaselineTasksExcluded = allProjectTasks.stream().filter(TaskEntity::isBaselineArchived).count();
        List<TaskEntity> tasks = allProjectTasks.stream().filter(t -> !t.isBaselineArchived()).toList();
        List<WishlistEntity> wishlist = wishlistRepository.findByProjectId(projectId);
        List<JulesSessionEntity> sessions = sessionsForTasks(tasks);
        List<PrReviewEntity> reviews = reviewsForSessions(sessions);
        List<DefectJournalEntity> allRecentDefects = defectJournalRepository.findByProjectIdAndCreatedAtAfter(
                projectId, Instant.now().minus(24, ChronoUnit.HOURS));
        List<DefectJournalEntity> recentDefects = allRecentDefects.stream()
                .filter(d -> !com.eneik.production.kaizen.service.DefectJournalService.NON_DEFECT_AUDIT_CATEGORIES.contains(d.getCategory()))
                .toList();
        long carrierDeaths = allRecentDefects.stream()
                .filter(d -> "DISPATCH_BUDGET_EXHAUSTION_COMPOSITION".equals(d.getDefectType()))
                .filter(d -> "carrier".equalsIgnoreCase(d.getSourceComponent())
                        || (d.getDescription() != null && d.getDescription().contains("carrier=true")))
                .count();
        long namespaceRefusals = allRecentDefects.stream()
                .filter(d -> "COMPILER".equalsIgnoreCase(d.getCategory())
                        && ("PRODUCT_NAMESPACE_VIOLATION".equals(d.getDefectType())
                            || "UNKNOWN_PRODUCT_NAMESPACE".equals(d.getDefectType())))
                .count();

        ClientDeliverableReadinessService.Readiness readiness = readinessService.computeForProject(projectId);
        String systemStatus = systemStallStatus(systemStatusService.getStatus(projectId));
        DuplicateContent duplicateContent = duplicateContent(tasks);
        Map<UUID, List<JulesSessionEntity>> sessionsByTask = sessions.stream()
                .collect(Collectors.groupingBy(JulesSessionEntity::getTaskId));
        Map<UUID, List<PrReviewEntity>> reviewsBySession = reviews.stream()
                .collect(Collectors.groupingBy(PrReviewEntity::getJulesSessionId));

        // Live-evidence scoping (2026-07-31, same fix as FlowSpineService.inputs): `tasks` is the
        // project's entire history, so a review belonging to a session whose task's fate is already
        // decided (done/failed/spike_completed) is historical, not a currently-actionable problem or
        // signal. See FlowSpineService for the full incident writeup (task 529e5252/test-fortieth).
        Set<UUID> terminalTaskIds = tasks.stream()
                .filter(task -> TERMINAL_TASK_STATUSES.contains(task.getStatus()))
                .map(TaskEntity::getId)
                .collect(Collectors.toSet());
        // "Still doing something" is asked of the session, in the one place that defines it (2026-08-29,
        // plan §4.29). It was asked here as "not literally cancelled", which counted every finished
        // session as live - measured that day, 1088 of 1130. PlannedWorkRecoveryService reuses the
        // original task identity when it revives a failed task, so the previous attempt's closed_unmerged
        // review kept the project in BLOCKED_BY_REVIEW a minute after the new attempt was already running.
        Set<UUID> liveSessionIds = sessions.stream()
                .filter(session -> session.getTaskId() == null || !terminalTaskIds.contains(session.getTaskId()))
                .filter(JulesSessionEntity::isActive)
                .map(JulesSessionEntity::getId)
                .collect(Collectors.toSet());

        // Pass 4: Compute the 3 physical KPIs (FPY, Tokens per Merged Task, Post-Merge Refutation Rate)
        // and evaluate SPC line-stop bounds directly over post-redesign live entities.
        com.eneik.production.services.audit.SixSigmaAuditService.PhysicalKpis rawKpis =
                com.eneik.production.services.audit.SixSigmaAuditService.computePhysicalKpisFromData(
                        projectId, tasks, sessions, reviews, archivedBaselineTasksExcluded);
        com.eneik.production.services.quality.ProcessControlService.SpcLineControlDecision spcDecision =
                (processControlService != null)
                        ? processControlService.evaluatePhysicalKpiControlFromKpis(projectId, rawKpis, false)
                        : evaluateDefaultSpcControl(projectId, rawKpis);
        List<String> spcBreachMessages = spcDecision.breaches().stream()
                .map(com.eneik.production.services.quality.ProcessControlService.SpcBreach::explanation)
                .toList();
        OperationalTruthDto.PhysicalKpisSummary physicalKpisSummary = new OperationalTruthDto.PhysicalKpisSummary(
                rawKpis.fpy(),
                rawKpis.fpyPercent(),
                rawKpis.fpyMeasured(),
                rawKpis.firstPassSuccessCount(),
                rawKpis.terminalSampleSize(),
                rawKpis.tokensPerMergedTask(),
                rawKpis.tokensMeasured(),
                rawKpis.totalBillableTokens(),
                rawKpis.mergedTasksCount(),
                rawKpis.postMergeRefutationRate(),
                rawKpis.postMergeRefutationPercent(),
                rawKpis.refutationMeasured(),
                rawKpis.refutedMergedCount(),
                spcDecision.lineStopRequired(),
                spcBreachMessages,
                archivedBaselineTasksExcluded
        );

        OperationalTruthDto.Delivery delivery = delivery(readiness);
        OperationalTruthDto.ActiveFlow activeFlow = activeFlow(tasks, wishlist, sessions, carrierDeaths, namespaceRefusals);
        OperationalTruthDto.EvidenceSummary evidence = evidence(tasks, reviews, liveSessionIds);
        OperationalTruthDto.DefectSummary defects = defects(recentDefects);
        List<OperationalTruthDto.Blocker> blockers = new ArrayList<>(blockers(
                tasks, wishlist, reviews, systemStatus, duplicateContent, sessionsByTask, reviewsBySession, liveSessionIds, carrierDeaths, namespaceRefusals));
        if (spcDecision.lineStopRequired()) {
            blockers.add(new OperationalTruthDto.Blocker(
                    "spc_line_stop", "high", "spc", "SPC control limit breached (line stopped)",
                    spcDecision.summaryReason()));
        }
        List<OperationalTruthDto.InvariantStatus> invariants = new ArrayList<>(invariants(
                readiness, tasks, wishlist, reviews, systemStatus, duplicateContent, sessionsByTask,
                reviewsBySession, recentDefects, evidence));
        invariants.add(invariant(
                "spc_physical_kpi_in_control",
                spcDecision.lineStopRequired() ? "warn" : (rawKpis.fpyMeasured() ? "pass" : "observed"),
                "physical_kpis(FPY, tokens/merged, post_merge_refutation) within SPC bounds -> line_open",
                spcDecision.lineStopRequired()
                        ? spcDecision.summaryReason()
                        : String.format(Locale.US,
                                "FPY=%.1f%% (measured=%s), tokens/merged=%.0f (measured=%s), postMergeRefutation=%.1f%% (measured=%s), archivedBaseline=%d",
                                rawKpis.fpyPercent(), rawKpis.fpyMeasured(),
                                rawKpis.tokensPerMergedTask(), rawKpis.tokensMeasured(),
                                rawKpis.postMergeRefutationPercent(), rawKpis.refutationMeasured(),
                                archivedBaselineTasksExcluded)));
        OperationalTruthDto.Trust trust = trust(evidence, blockers, systemStatus, duplicateContent, recentDefects);
        OperationalTruthDto.BlockedValue blockedValue = blockedValue(blockers);
        OperationalTruthDto.LearningSummary learning = learning(recentDefects, invariants);

        return new OperationalTruthDto(
                Instant.now(),
                spcDecision.lineStopRequired() ? "spc_line_stop" : "observe_only",
                new OperationalTruthDto.ProjectRef(
                        project.getId(),
                        project.getName(),
                        project.getStatus() == null ? "unknown" : project.getStatus().name(),
                        project.getRepositoryName()),
                delivery,
                trust,
                activeFlow,
                blockedValue,
                evidence,
                defects,
                learning,
                sourceOfTruth(),
                invariants,
                promotionPolicy(),
                frontendTranslations(),
                recommendedNextAction(delivery, blockedValue, learning),
                physicalKpisSummary
        );
    }

    private static com.eneik.production.services.quality.ProcessControlService.SpcLineControlDecision evaluateDefaultSpcControl(
            UUID projectId, com.eneik.production.services.audit.SixSigmaAuditService.PhysicalKpis kpis) {
        List<com.eneik.production.services.quality.ProcessControlService.SpcBreach> breaches = new ArrayList<>();
        if (kpis.fpyMeasured() && kpis.terminalSampleSize() >= com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MIN_FPY_SAMPLE
                && kpis.fpy() < com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MIN_FPY) {
            breaches.add(new com.eneik.production.services.quality.ProcessControlService.SpcBreach(
                    com.eneik.production.services.quality.ProcessControlService.STREAM_PHYSICAL_FPY, "D010",
                    kpis.fpy(), com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MIN_FPY, "<",
                    String.format(Locale.US, "FPY %.1f%% below SPC limit %.1f%%", kpis.fpyPercent(),
                            com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MIN_FPY * 100.0)));
        }
        if (kpis.tokensMeasured() && kpis.mergedTasksCount() >= com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MIN_TOKENS_SAMPLE
                && kpis.tokensPerMergedTask() > com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MAX_TOKENS_PER_MERGED_TASK) {
            breaches.add(new com.eneik.production.services.quality.ProcessControlService.SpcBreach(
                    com.eneik.production.services.quality.ProcessControlService.STREAM_PHYSICAL_TOKENS, "D014",
                    kpis.tokensPerMergedTask(), com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MAX_TOKENS_PER_MERGED_TASK, ">",
                    String.format(Locale.US, "Tokens/merged %.0f exceeded SPC limit %.0f", kpis.tokensPerMergedTask(),
                            com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MAX_TOKENS_PER_MERGED_TASK)));
        }
        if (kpis.refutationMeasured() && kpis.mergedTasksCount() >= com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MIN_REFUTATION_SAMPLE
                && kpis.postMergeRefutationRate() > com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MAX_POST_MERGE_REFUTATION_RATE) {
            breaches.add(new com.eneik.production.services.quality.ProcessControlService.SpcBreach(
                    com.eneik.production.services.quality.ProcessControlService.STREAM_PHYSICAL_POST_MERGE_REFUTATION, "D008",
                    kpis.postMergeRefutationRate(), com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MAX_POST_MERGE_REFUTATION_RATE, ">",
                    String.format(Locale.US, "Post-merge refutation %.1f%% exceeded SPC limit %.1f%%", kpis.postMergeRefutationPercent(),
                            com.eneik.production.services.quality.ProcessControlService.DEFAULT_SPC_MAX_POST_MERGE_REFUTATION_RATE * 100.0)));
        }
        return new com.eneik.production.services.quality.ProcessControlService.SpcLineControlDecision(
                projectId, !breaches.isEmpty(), kpis, List.copyOf(breaches), Map.of(), Instant.now());
    }

    public static String deliveryStatus(ClientDeliverableReadinessService.Readiness readiness) {
        if (readiness.totalFeatures() == 0) {
            return "no_scope";
        }
        if (!readiness.decompositionComplete()) {
            return "decomposing";
        }
        if (readiness.completeFeatures() >= readiness.totalFeatures()) {
            if (!readiness.coherent()) {
                return "incoherent";
            }
            return "delivered";
        }
        return "building";
    }

    public static final int TRUST_EVIDENCE_THRESHOLD = 20;
    public static final int TRUST_PACKET_SIZE = 5;

    /**
     * Goldman process reliabilism and asymmetric trust dynamics (ELVIN_GOLDMAN_02_KNOWLEDGE_FIRST_GATE,
     * ELVIN_GOLDMAN_21_ASYMMETRIC_TRUST_DYNAMICS): trust is not given gratuitously at 1.0; it grows
     * slowly and in packets from positive delivery and verification evidence up to threshold.
     */
    static double computeBaseTrust(int positiveEvidenceCount) {
        if (positiveEvidenceCount <= 0) {
            return 0.0;
        }
        if (positiveEvidenceCount >= TRUST_EVIDENCE_THRESHOLD) {
            return 1.0;
        }
        int packets = positiveEvidenceCount / TRUST_PACKET_SIZE;
        return switch (packets) {
            case 0 -> 0.50;
            case 1 -> 0.65;
            case 2 -> 0.75;
            case 3 -> 0.85;
            default -> 1.00;
        };
    }

    static String trustLevel(double score) {
        return trustLevel(score, true);
    }

    static String trustLevel(double score, boolean hasPositiveEvidence) {
        if (!hasPositiveEvidence) {
            return "undetermined";
        }
        if (score >= 0.85) {
            return "trusted";
        }
        if (score >= 0.65) {
            return "watch";
        }
        if (score >= 0.40) {
            return "degraded";
        }
        return "blocked";
    }

    static boolean isTrustBlockingSystemStatus(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        String normalized = status.toLowerCase(Locale.ROOT);
        return !Set.of("ok", "idle_no_actionable_work", "busy_with_actionable_work", "undetermined").contains(normalized);
    }

    static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, Math.round(value * 100.0) / 100.0));
    }

    private List<JulesSessionEntity> sessionsForTasks(List<TaskEntity> tasks) {
        List<UUID> taskIds = tasks.stream().map(TaskEntity::getId).toList();
        return taskIds.isEmpty() ? List.of() : julesSessionRepository.findByTaskIdIn(taskIds);
    }

    private List<PrReviewEntity> reviewsForSessions(List<JulesSessionEntity> sessions) {
        List<UUID> sessionIds = sessions.stream().map(JulesSessionEntity::getId).toList();
        // Pushed into the query (2026-08-28): the filter below WAS the question, so asking for exactly
        // these sessions costs the answer instead of every review ever written.
        return sessionIds.isEmpty() ? List.of() : prReviewRepository.findByJulesSessionIdIn(sessionIds);
    }

    private OperationalTruthDto.Delivery delivery(ClientDeliverableReadinessService.Readiness readiness) {
        String status = deliveryStatus(readiness);
        double featureRatio = readiness.totalFeatures() == 0
                ? 0.0
                : (double) readiness.completeFeatures() / readiness.totalFeatures();
        double mergedRatio = readiness.totalDeliverables() == 0
                ? 0.0
                : (double) readiness.mergedDeliverables() / readiness.totalDeliverables();
        String headline = switch (status) {
            case "delivered" -> "All planned features have delivery evidence.";
            case "building" -> readiness.completeFeatures() + " of " + readiness.totalFeatures()
                    + " features have delivery evidence.";
            case "decomposing" -> "The client brief is still being decomposed into verifiable work.";
            case "incoherent" -> "Delivery withheld: evidence graph shows unresolved contradictions or negative coherence ("
                    + String.format(java.util.Locale.US, "%.2f", readiness.coherenceScore()) + ").";
            default -> "No measurable delivery scope is available yet.";
        };
        return new OperationalTruthDto.Delivery(
                readiness.totalFeatures(),
                readiness.completeFeatures(),
                readiness.totalDeliverables(),
                readiness.mergedDeliverables(),
                clamp(featureRatio),
                clamp(mergedRatio),
                readiness.decompositionComplete(),
                status,
                headline
        );
    }

    private OperationalTruthDto.ActiveFlow activeFlow(List<TaskEntity> tasks,
                                                      List<WishlistEntity> wishlist,
                                                      List<JulesSessionEntity> sessions) {
        return activeFlow(tasks, wishlist, sessions, 0L);
    }

    private OperationalTruthDto.ActiveFlow activeFlow(List<TaskEntity> tasks,
                                                      List<WishlistEntity> wishlist,
                                                      List<JulesSessionEntity> sessions,
                                                      long carrierDeaths) {
        return activeFlow(tasks, wishlist, sessions, carrierDeaths, 0L);
    }

    private OperationalTruthDto.ActiveFlow activeFlow(List<TaskEntity> tasks,
                                                      List<WishlistEntity> wishlist,
                                                      List<JulesSessionEntity> sessions,
                                                      long carrierDeaths,
                                                      long namespaceRefusals) {
        long queued = countStatus(tasks, TaskStatus.queued);
        long active = tasks.stream().filter(task -> Set.of(TaskStatus.claimed, TaskStatus.in_progress).contains(task.getStatus())).count();
        long review = tasks.stream().filter(task -> Set.of(TaskStatus.pending_review, TaskStatus.review).contains(task.getStatus())).count();
        long done = countStatus(tasks, TaskStatus.done) + countStatus(tasks, TaskStatus.spike_completed);
        long failed = countStatus(tasks, TaskStatus.failed);
        long pendingWishlist = wishlist.stream().filter(item -> item.getStatus() == WishlistStatus.pending).count();
        long compilingWishlist = wishlist.stream().filter(item -> item.getStatus() == WishlistStatus.compiling).count();
        long openSessions = sessions.stream().filter(session -> OPEN_SESSION_STATUSES.contains(normalize(session.getStatus()))).count();
        List<String> narrative = new ArrayList<>();
        if (queued > 0) {
            narrative.add(queued + " task(s) are waiting for agent capacity.");
        }
        if (active > 0 || review > 0) {
            narrative.add((active + review) + " task(s) are actively moving through implementation/review.");
        }
        if (pendingWishlist > 0 || compilingWishlist > 0) {
            narrative.add((pendingWishlist + compilingWishlist) + " wishlist item(s) still need decomposition.");
        }
        if (carrierDeaths > 0) {
            narrative.add(carrierDeaths + " carrier task(s) exhausted dispatch budget in the last 24h.");
        }
        if (namespaceRefusals > 0) {
            narrative.add(namespaceRefusals + " task(s) have refused file scope due to product namespace violations or unestablished namespace.");
        }
        if (narrative.isEmpty()) {
            narrative.add("No active flow is visible for this project.");
        }
        return new OperationalTruthDto.ActiveFlow(
                queued, active, review, done, failed, pendingWishlist, compilingWishlist, openSessions, narrative);
    }

    private OperationalTruthDto.EvidenceSummary evidence(List<TaskEntity> tasks, List<PrReviewEntity> reviews,
                                                          Set<UUID> liveSessionIds) {
        Instant cutoff = Instant.now().minus(TRUST_RECENCY_WINDOW);
        int mergedReviews = (int) reviews.stream()
                .filter(review -> Boolean.TRUE.equals(review.getMerged()))
                .filter(review -> review.getCreatedAt() == null || review.getCreatedAt().isAfter(cutoff))
                .count();
        int openReviews = (int) reviews.stream()
                .filter(review -> !Boolean.TRUE.equals(review.getMerged()))
                .filter(review -> liveSessionIds.contains(review.getJulesSessionId()))
                .count();
        int pendingReviews = (int) reviews.stream()
                .filter(review -> REVIEW_PENDING_STATUSES.contains(normalize(review.getCiStatus())))
                .filter(review -> liveSessionIds.contains(review.getJulesSessionId()))
                .count();
        int failingReviews = (int) reviews.stream()
                .filter(review -> REVIEW_FAILING_STATUSES.contains(normalize(review.getCiStatus())))
                .filter(review -> liveSessionIds.contains(review.getJulesSessionId()))
                .count();
        int qualityGatePassed = (int) tasks.stream()
                .filter(TaskEntity::isVerifiedForDelivery)
                .filter(task -> task.getCreatedAt() == null || task.getCreatedAt().isAfter(cutoff))
                .count();
        int qualityGateFailed = (int) tasks.stream()
                .filter(TaskEntity::isDeliveryVerificationFailed)
                .filter(task -> task.getCreatedAt() == null || task.getCreatedAt().isAfter(cutoff))
                .count();
        int qualityGateUnapplied = (int) tasks.stream()
                .filter(task -> task.getQualityGateReport() != null && task.isDeliveryVerificationAbsent())
                .filter(task -> task.getCreatedAt() == null || task.getCreatedAt().isAfter(cutoff))
                .count();
        int screenshots = (int) reviews.stream()
                .filter(review -> review.getScreenshotUrls() != null && !review.getScreenshotUrls().isBlank())
                .count();
        List<OperationalTruthDto.EvidenceSignal> strongest = new ArrayList<>();
        if (mergedReviews > 0) {
            strongest.add(new OperationalTruthDto.EvidenceSignal(
                    "merged_pr", 5, mergedReviews + " review(s)", "Strong delivery evidence."));
        }
        if (qualityGatePassed > 0) {
            strongest.add(new OperationalTruthDto.EvidenceSignal(
                    "quality_gate", 4, qualityGatePassed + " task(s)", "Implementation confidence evidence."));
        }
        if (screenshots > 0) {
            strongest.add(new OperationalTruthDto.EvidenceSignal(
                    "screenshot", 3, screenshots + " review(s)", "User-visible verification evidence."));
        }
        if (openReviews > 0) {
            strongest.add(new OperationalTruthDto.EvidenceSignal(
                    "open_review", 2, openReviews + " review(s)", "Activity evidence, not delivery by itself."));
        }
        return new OperationalTruthDto.EvidenceSummary(
                mergedReviews, openReviews, pendingReviews, failingReviews, qualityGatePassed, qualityGateFailed,
                qualityGateUnapplied, screenshots, strongest);
    }

    private OperationalTruthDto.DefectSummary defects(List<DefectJournalEntity> recentDefects) {
        List<OperationalTruthDto.DefectItem> items = recentDefects.stream()
                .sorted(Comparator.comparing(DefectJournalEntity::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(8)
                .map(defect -> new OperationalTruthDto.DefectItem(
                        text(defect.getSeverity()),
                        text(defect.getCategory()),
                        text(defect.getSourceComponent()),
                        text(defect.getDefectType()),
                        truncate(defect.getDescription(), 180)))
                .toList();
        return new OperationalTruthDto.DefectSummary(recentDefects.size(), items);
    }

    private List<OperationalTruthDto.Blocker> blockers(List<TaskEntity> tasks,
                                                       List<WishlistEntity> wishlist,
                                                       List<PrReviewEntity> reviews,
                                                       String systemStatus,
                                                       DuplicateContent duplicateContent,
                                                       Map<UUID, List<JulesSessionEntity>> sessionsByTask,
                                                       Map<UUID, List<PrReviewEntity>> reviewsBySession,
                                                       Set<UUID> liveSessionIds) {
        return blockers(tasks, wishlist, reviews, systemStatus, duplicateContent, sessionsByTask, reviewsBySession, liveSessionIds, 0L);
    }

    private List<OperationalTruthDto.Blocker> blockers(List<TaskEntity> tasks,
                                                       List<WishlistEntity> wishlist,
                                                       List<PrReviewEntity> reviews,
                                                       String systemStatus,
                                                       DuplicateContent duplicateContent,
                                                       Map<UUID, List<JulesSessionEntity>> sessionsByTask,
                                                       Map<UUID, List<PrReviewEntity>> reviewsBySession,
                                                       Set<UUID> liveSessionIds,
                                                       long carrierDeaths) {
        return blockers(tasks, wishlist, reviews, systemStatus, duplicateContent, sessionsByTask, reviewsBySession, liveSessionIds, carrierDeaths, 0L);
    }

    private List<OperationalTruthDto.Blocker> blockers(List<TaskEntity> tasks,
                                                       List<WishlistEntity> wishlist,
                                                       List<PrReviewEntity> reviews,
                                                       String systemStatus,
                                                       DuplicateContent duplicateContent,
                                                       Map<UUID, List<JulesSessionEntity>> sessionsByTask,
                                                       Map<UUID, List<PrReviewEntity>> reviewsBySession,
                                                       Set<UUID> liveSessionIds,
                                                       long carrierDeaths,
                                                       long namespaceRefusals) {
        List<OperationalTruthDto.Blocker> blockers = new ArrayList<>();
        if (carrierDeaths > 0) {
            blockers.add(new OperationalTruthDto.Blocker(
                    "carrier_deaths", "medium", "carrier", "Carrier tasks exhausted dispatch budget",
                    carrierDeaths + " carrier task(s) exhausted dispatch budget in the last 24h."));
        }
        if (namespaceRefusals > 0) {
            blockers.add(new OperationalTruthDto.Blocker(
                    "namespace_refusal", "high", "compiler", "Product namespace violation",
                    namespaceRefusals + " task(s) had file scope refused due to product namespace violations in the last 24h."));
        }
        if (isTrustBlockingSystemStatus(systemStatus)) {
            blockers.add(new OperationalTruthDto.Blocker(
                    "system_status", "high", "system", "System stop condition",
                    "System status is `" + systemStatus + "`, so throughput claims need investigation."));
        }
        if (duplicateContent.duplicated()) {
            blockers.add(new OperationalTruthDto.Blocker(
                    "duplicate_content", "high", "tasks", "Generated task duplication",
                    "The same task content appears " + duplicateContent.maxCount()
                            + " times in recent work; this is negative evidence for value flow."));
        }
        List<TaskEntity> blockedTasks = tasks.stream()
                .filter(task -> task.getStatus() == TaskStatus.blocked)
                .limit(5)
                .toList();
        for (TaskEntity task : blockedTasks) {
            blockers.add(new OperationalTruthDto.Blocker(
                    "blocked_task", "medium", task.getId().toString(), TaskTitleBuilder.displayTitle(task),
                    truncate(task.getJulesDispatchStatus() == null ? task.getDescription() : task.getJulesDispatchStatus(), 180)));
        }
        // 2026-08-09 (operator-flagged, test-forty-third: 5 "done" tasks permanently flagged
        // done_without_delivery_evidence despite real merged fixes landing - "точность подсчётов должна
        // быть 100% истинной"). Root-caused: 3 of 5 were the wishlist-compiler's own decomposition-planning
        // carrier tasks (each adds exactly one .eneik/records/task-plan-*.json record file, merged via
        // AutoMergeService.mergeRecordPullRequest's "classified as no-code" path, which never creates a
        // PrReviewEntity at all - there is nothing to review for a record file). taskHasMergedReview
        // structurally can never be true for these, by design, forever - they are not missing evidence,
        // they are not the kind of task delivery evidence applies to. Same exemption family as
        // ClientDeliverableReadinessService.hasRequiredMergeEvidence's spec-stage exemption, but keyed on
        // TASK TYPE here rather than role tag: these carrier tasks reuse ORCHESTRATOR_ROLE (BARCAN-TAG-09),
        // the same tag real BARCAN-TAG-09 philosophical work uses, so a role-tag exemption would wrongly
        // exempt real work too - isPersistentWorkerCarrierTask/isWishlistCompilerTask/isFalsificationAuditTask
        // identify the task by its actual payload marker, never by role.
        //
        // NOT covered by this fix (confirmed still open, not guessed away): a 5th flagged task whose real
        // evidence lived on a separate feature-closeout PR (FeatureThreadEntity.closeoutPrUrl is tracked at
        // the feature-thread level, not per-task) - reconciling that needs its own investigation, not
        // bundled in here without being sure it's correct.
        long doneWithoutMergeEvidence = tasks.stream()
                .filter(task -> task.getStatus() == TaskStatus.done)
                .filter(task -> !projectFlowService.isPersistentWorkerCarrierTask(task)
                        && !projectFlowService.isWishlistCompilerTask(task)
                        && !projectFlowService.isFalsificationAuditTask(task)
                        && !projectFlowService.isPhilosophicalAuditTask(task))
                .filter(task -> !taskHasMergedReview(task, sessionsByTask, reviewsBySession))
                .count();
        if (doneWithoutMergeEvidence > 0) {
            blockers.add(new OperationalTruthDto.Blocker(
                    "done_without_delivery_evidence", "medium", "tasks", "Done is not delivery",
                    doneWithoutMergeEvidence + " done task(s) have no merged PR evidence in the local review graph."));
        }
        long failingReviews = reviews.stream()
                .filter(review -> REVIEW_FAILING_STATUSES.contains(normalize(review.getCiStatus())))
                .filter(review -> liveSessionIds.contains(review.getJulesSessionId()))
                .count();
        if (failingReviews > 0) {
            blockers.add(new OperationalTruthDto.Blocker(
                    "review_not_mergeable", "high", "pr_reviews", "PR evidence blocked",
                    failingReviews + " review(s) have failing/conflict/terminal non-delivery status."));
        }
        long pendingWishlist = wishlist.stream().filter(item -> item.getStatus() == WishlistStatus.pending).count();
        long movingTasks = tasks.stream()
                .filter(task -> Set.of(TaskStatus.queued, TaskStatus.claimed, TaskStatus.in_progress, TaskStatus.review, TaskStatus.pending_review)
                        .contains(task.getStatus()))
                .count();
        if (pendingWishlist > 0 && movingTasks == 0) {
            blockers.add(new OperationalTruthDto.Blocker(
                    "wishlist_waiting", "medium", "wishlist", "Wishlist not flowing",
                    pendingWishlist + " pending wishlist item(s) exist but no visible task flow is active."));
        }
        return blockers;
    }

    private OperationalTruthDto.BlockedValue blockedValue(List<OperationalTruthDto.Blocker> blockers) {
        String headline = blockers.isEmpty()
                ? "No value blocker is visible in the read-only operational model."
                : blockers.size() + " blocker(s) currently degrade value delivery or trust.";
        return new OperationalTruthDto.BlockedValue(blockers.size(), headline, blockers);
    }

    OperationalTruthDto.Trust trust(OperationalTruthDto.EvidenceSummary evidence,
                                    List<OperationalTruthDto.Blocker> blockers,
                                    String systemStatus,
                                    DuplicateContent duplicateContent,
                                    List<DefectJournalEntity> recentDefects) {
        int positiveEvidenceCount = evidence.mergedReviews() + evidence.qualityGatePassed();
        double baseTrust = computeBaseTrust(positiveEvidenceCount);
        double score = baseTrust;
        List<String> warnings = new ArrayList<>();
        List<String> positives = new ArrayList<>();
        if (evidence.mergedReviews() > 0) {
            positives.add(evidence.mergedReviews() + " merged PR review(s) provide strong delivery evidence.");
        }
        if (evidence.qualityGatePassed() > 0) {
            positives.add(evidence.qualityGatePassed() + " task(s) passed quality gates.");
        }
        if (positiveEvidenceCount == 0) {
            positives.add("No delivery or quality-gate verification evidence accumulated yet.");
        }
        if (!isTrustBlockingSystemStatus(systemStatus)) {
            positives.add("System status is " + (systemStatus == null || systemStatus.isBlank() ? "not set" : systemStatus) + ".");
        } else {
            score -= "content_defect".equals(normalize(systemStatus)) ? 0.35 : 0.25;
            warnings.add("System status is " + systemStatus + ".");
        }
        if (duplicateContent.duplicated()) {
            score -= 0.30;
            warnings.add("Recent task content duplication is active.");
        }
        if (evidence.failingReviews() > 0) {
            score -= 0.20;
            warnings.add(evidence.failingReviews() + " PR review(s) are failing, conflicted, or terminal non-delivery.");
        }
        if (evidence.qualityGateFailed() > 0) {
            score -= 0.15;
            warnings.add(evidence.qualityGateFailed() + " task(s) have failed quality-gate evidence.");
        }
        long highBlockers = blockers.stream().filter(blocker -> "high".equals(blocker.severity())).count();
        if (highBlockers > 0) {
            score -= Math.min(0.25, highBlockers * 0.10);
        }
        if (!recentDefects.isEmpty()) {
            score -= Math.min(0.15, recentDefects.size() * 0.02);
            warnings.add(recentDefects.size() + " defect-journal item(s) were recorded in the last 24h.");
        }
        double clamped = positiveEvidenceCount > 0 ? clamp(score) : 0.0;
        return new OperationalTruthDto.Trust(clamped, trustLevel(clamped, positiveEvidenceCount > 0), positives, warnings);
    }

    private List<OperationalTruthDto.InvariantStatus> invariants(
            ClientDeliverableReadinessService.Readiness readiness,
            List<TaskEntity> tasks,
            List<WishlistEntity> wishlist,
            List<PrReviewEntity> reviews,
            String systemStatus,
            DuplicateContent duplicateContent,
            Map<UUID, List<JulesSessionEntity>> sessionsByTask,
            Map<UUID, List<PrReviewEntity>> reviewsBySession,
            List<DefectJournalEntity> recentDefects,
            OperationalTruthDto.EvidenceSummary evidence) {
        List<OperationalTruthDto.InvariantStatus> result = new ArrayList<>();
        boolean deliveryHasEvidence = readiness.completeFeatures() == 0 || readiness.mergedDeliverables() > 0;
        result.add(invariant("delivered_requires_evidence", deliveryHasEvidence ? "pass" : "warn",
                "delivered(x) requires checkable evidence(x)",
                deliveryHasEvidence ? "Readiness evidence is present or no feature is complete yet."
                        : "A complete feature is reported without merged deliverable evidence."));

        int positiveEvidenceCount = evidence.mergedReviews() + evidence.qualityGatePassed();
        result.add(invariant("trust_requires_positive_evidence", positiveEvidenceCount > 0 ? "pass" : "observed",
                "trusted(project) -> positive_evidence(project)",
                positiveEvidenceCount > 0
                        ? positiveEvidenceCount + " positive delivery/verification evidence item(s) support operational trust."
                        : "No positive delivery or verification evidence recorded; trust remains undetermined."));

        long doneWithoutMerge = tasks.stream()
                .filter(task -> task.getStatus() == TaskStatus.done)
                .filter(task -> !taskHasMergedReview(task, sessionsByTask, reviewsBySession))
                .count();
        result.add(invariant("done_is_not_delivery", doneWithoutMerge == 0 ? "pass" : "warn",
                "task_done(x) is not substitutable for delivered_value(x)",
                doneWithoutMerge + " done task(s) lack local merged PR evidence."));

        long closedUnmerged = reviews.stream().filter(review -> "closed_unmerged".equals(normalize(review.getCiStatus()))).count();
        result.add(invariant("closed_unmerged_is_not_delivery", closedUnmerged == 0 ? "pass" : "observed",
                "closed_unmerged(pr) is terminal non-delivery evidence",
                closedUnmerged + " closed-unmerged review(s) are visible."));

        result.add(invariant("runtime_status_affects_trust", isTrustBlockingSystemStatus(systemStatus) ? "warn" : "pass",
                "bad_runtime_status -> degraded_trust",
                "system_stall_status=" + (systemStatus == null || systemStatus.isBlank() ? "unset" : systemStatus)));

        result.add(invariant("duplicate_content_blocks_throughput_trust", duplicateContent.duplicated() ? "warn" : "pass",
                "duplicate_content >= threshold -> stop_the_line_quality_defect",
                duplicateContent.duplicated()
                        ? "Max duplicate count in recent task content is " + duplicateContent.maxCount() + "."
                        : "No duplicate-content threshold breach found in recent tasks."));

        result.add(invariant("agent_claims_are_weak_evidence", "pass",
                "agent_claim(x) and no_artifact(x) -> unverified(x)",
                "Evidence algebra ranks Jules/session activity below merged PR and gate evidence."));

        result.add(invariant("defect_requires_invariant_capture", recentDefects.isEmpty() ? "pass" : "observed",
                "defect_fixed(x) and no_invariant(x) -> not_learned(x)",
                recentDefects.size() + " recent defect(s) should be checked for invariant/test/RAG capture."));

        // 2026-08-29 (plan §4.31). The factory could not tell the difference between having no work and
        // working only on itself. Its state machine distinguishes WHAT it is busy with - DECOMPOSING,
        // QUEUED, BLOCKED_BY_* - and never WHOSE work that is. Measured that day on test-fiftieth: zero
        // client root briefs in the database, 197 of ~222 wishlists carrying source
        // delivery_never_reached_main (the factory's own complaint that its work never reached main), and
        // the client's actual brief - a Moodle/LMS integration - present in no wishlist and no epic at all,
        // surviving only frozen inside the text of three compiler carrier tasks from 26.08. The client
        // repository's own tree confirmed it independently: 407 files, not one whose name contains moodle,
        // oauth, oidc, lti or sso. Three days of work, none of it the client's, and nothing anywhere said
        // so.
        //
        // A root brief is one with no origin wishlist: everything else in the chain descends from one.
        long clientRootBriefs = wishlist.stream()
                .filter(item -> item.getSource() == com.eneik.production.models.persistence.WishlistSource.client)
                .filter(item -> item.getOriginWishlistId() == null)
                .count();
        result.add(invariant("factory_serves_a_client_brief", clientRootBriefs > 0 ? "pass" : "warn",
                "no_client_root_brief(project) -> factory_works_only_on_itself(project)",
                clientRootBriefs > 0
                        ? clientRootBriefs + " client root brief(s) are present."
                        : "No client root brief exists for this project; every open brief is self-generated."));
        return result;
    }

    private OperationalTruthDto.InvariantStatus invariant(String key, String status, String statement, String evidence) {
        return new OperationalTruthDto.InvariantStatus(key, status, statement, evidence);
    }

    private OperationalTruthDto.LearningSummary learning(List<DefectJournalEntity> recentDefects,
                                                         List<OperationalTruthDto.InvariantStatus> invariants) {
        List<String> unresolved = recentDefects.stream()
                .collect(Collectors.groupingBy(DefectJournalEntity::getDefectType, LinkedHashMap::new, Collectors.counting()))
                .entrySet()
                .stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(5)
                .map(entry -> entry.getValue() + "x " + entry.getKey() + " should be reviewed for invariant/test/RAG capture.")
                .toList();
        int observed = (int) invariants.stream().filter(item -> !"not_evaluated".equals(item.status())).count();
        return new OperationalTruthDto.LearningSummary(recentDefects.size(), observed, unresolved);
    }

    private String recommendedNextAction(OperationalTruthDto.Delivery delivery,
                                         OperationalTruthDto.BlockedValue blockedValue,
                                         OperationalTruthDto.LearningSummary learning) {
        if (!blockedValue.blockers().isEmpty()) {
            OperationalTruthDto.Blocker blocker = blockedValue.blockers().stream()
                    .filter(item -> "high".equals(item.severity()))
                    .findFirst()
                    .orElse(blockedValue.blockers().get(0));
            return "Investigate " + blocker.title() + ": " + blocker.reason();
        }
        if ("decomposing".equals(delivery.status())) {
            return "Let the compiler/orchestration path finish turning wishlist scope into verifiable work.";
        }
        if ("building".equals(delivery.status())) {
            return "Continue delivery on unfinished features; count progress only when evidence reaches merge/readiness.";
        }
        if (learning.candidateDefects() > 0) {
            return "Convert recent defect observations into invariants, regression tests, or RAG entries.";
        }
        return "Keep the operational math layer in observe-only mode and monitor value evidence.";
    }

    private List<OperationalTruthDto.SourceOfTruthEntry> sourceOfTruth() {
        return List.of(
                sot("Task lifecycle", "ProjectFlowService / ClaimService / JulesDispatchService",
                        "Normalize activity into active flow and blockers."),
                sot("Wishlist lifecycle", "ProjectFlowService / TechnicalLeadCompiler / OpsAuditorService",
                        "Explain decomposition state without changing wishlist status."),
                sot("PR and merge truth", "AutoMergeService / GitHubPullRequestService",
                        "Rank merged PRs as strong delivery evidence."),
                sot("Delivery readiness", "ClientDeliverableReadinessService",
                        "Use canonical feature and planned-work readiness."),
                sot("Quality evidence", "GateOrchestrator",
                        "Aggregate gate pass/fail evidence."),
                sot("Defect memory", "DefectJournalService / KaizenService",
                        "Expose defects that still need invariant capture."),
                sot("Operational trust dynamics", "OperationalTruthService",
                        "Accumulate trust packet-wise from positive delivery/gate evidence; penalize immediately on confirmed defects (ELVIN_GOLDMAN_21_ASYMMETRIC_TRUST_DYNAMICS).")
        );
    }

    private OperationalTruthDto.SourceOfTruthEntry sot(String fact, String owner, String use) {
        return new OperationalTruthDto.SourceOfTruthEntry(fact, owner, use);
    }

    private List<OperationalTruthDto.PromotionRule> promotionPolicy() {
        return List.of(
                new OperationalTruthDto.PromotionRule("observe_only", "Compute and display only; no side effects."),
                new OperationalTruthDto.PromotionRule("warn_only", "Warn the operator but do not block work."),
                new OperationalTruthDto.PromotionRule("soft_gate", "Block optional/new work with explicit bypass."),
                new OperationalTruthDto.PromotionRule("hard_gate", "Block unsafe flow automatically after tests and false-positive review."),
                new OperationalTruthDto.PromotionRule("auto_remediate", "Execute narrow precondition-checked repair only after promotion.")
        );
    }

    private List<OperationalTruthDto.FrontendTranslation> frontendTranslations() {
        return List.of(
                new OperationalTruthDto.FrontendTranslation("completeFeatures / totalFeatures",
                        "What product capability has been delivered."),
                new OperationalTruthDto.FrontendTranslation("mergedPlannedTasks / totalPlannedTasks",
                        "How much planned implementation has reached merge evidence."),
                new OperationalTruthDto.FrontendTranslation("queue / active / review",
                        "What is currently moving."),
                new OperationalTruthDto.FrontendTranslation("blockers",
                        "What prevents value delivery or lowers trust."),
                new OperationalTruthDto.FrontendTranslation("defect journal",
                        "What the system still needs to convert into learning.")
        );
    }

    private DuplicateContent duplicateContent(List<TaskEntity> tasks) {
        Map<String, Long> counts = tasks.stream()
                .limit(30)
                .map(this::duplicateKey)
                .filter(key -> key != null && !key.isBlank())
                .collect(Collectors.groupingBy(Function.identity(), HashMap::new, Collectors.counting()));
        long max = counts.values().stream().mapToLong(Long::longValue).max().orElse(0L);
        return new DuplicateContent(max >= 3, max);
    }

    private String duplicateKey(TaskEntity task) {
        if (task.getPayload() != null) {
            String sliceTitle = task.getPayload().path("slice_title").asText("");
            if (!sliceTitle.isBlank()) {
                return sliceTitle;
            }
        }
        return task.getDescription();
    }

    private boolean taskHasMergedReview(TaskEntity task,
                                        Map<UUID, List<JulesSessionEntity>> sessionsByTask,
                                        Map<UUID, List<PrReviewEntity>> reviewsBySession) {
        return sessionsByTask.getOrDefault(task.getId(), List.of()).stream()
                .flatMap(session -> reviewsBySession.getOrDefault(session.getId(), List.of()).stream())
                .anyMatch(review -> Boolean.TRUE.equals(review.getMerged()));
    }

    private long countStatus(List<TaskEntity> tasks, TaskStatus status) {
        return tasks.stream().filter(task -> task.getStatus() == status).count();
    }

    private String systemStallStatus(Map<String, Object> systemStatus) {
        Object systemHealth = systemStatus.get("systemHealth");
        Object data = dataSection(systemHealth);
        if (data instanceof Map<?, ?> map) {
            Object status = map.get("status");
            return status == null ? "" : status.toString();
        }
        return "";
    }

    private Object dataSection(Object value) {
        if (value instanceof Map<?, ?> map && map.containsKey("data")) {
            return map.get("data");
        }
        return value;
    }

    private String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private String text(String value) {
        return value == null ? "" : value;
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    record DuplicateContent(boolean duplicated, long maxCount) {
    }
}
