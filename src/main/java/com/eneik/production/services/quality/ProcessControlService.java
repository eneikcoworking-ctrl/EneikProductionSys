package com.eneik.production.services.quality;

import com.eneik.production.kaizen.model.DefectJournalEntity;
import com.eneik.production.kaizen.repository.DefectJournalRepository;
import com.eneik.production.kaizen.service.KaizenService;
import com.eneik.production.models.persistence.FeatureEntity;
import com.eneik.production.models.persistence.ProcessControlSnapshotEntity;
import com.eneik.production.models.persistence.ReviewConcernEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.PrReviewEntity;
import com.eneik.production.models.persistence.TaskConflictEntity;
import com.eneik.production.repositories.FeatureRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.ProcessControlSnapshotRepository;
import com.eneik.production.repositories.PrReviewRepository;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.repositories.ReviewConcernRepository;
import com.eneik.production.repositories.TaskConflictRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.audit.SixSigmaAuditService;
import com.eneik.production.services.audit.SixSigmaAuditService.DefectOpportunityCount;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Layer 1 (Six Sigma / Measure) of the unified Lean-TOC-Six-Sigma system - see
 * docs/ENGINEERING_INVARIANTS_CHARTER.md and the plan this implements. Computes classical u-charts:
 * subgroup = epic (FeatureEntity), sequenced ONLY by completion order WITHIN one project - never by
 * calendar date, never across projects (operator's explicit "полная чистота эксперимента" constraint).
 *
 * Phase 1/Phase 2 discipline: the center line and control limits are computed ONCE, pooled from the
 * project's own first {@code baselineEpicCount} completed epics (in completion order), then held FIXED
 * forever - every later epic is checked against that fixed baseline, never against a recomputed running
 * average (a recomputed average would let drift silently renormalize itself, defeating the whole point).
 */
@Service
public class ProcessControlService {

    private static final Logger log = LoggerFactory.getLogger(ProcessControlService.class);

    public static final String STREAM_QUALITY_GATE = "qualityGate";
    public static final String STREAM_PR_CONFLICTS = "prConflicts";
    public static final String STREAM_TASK_REVIVAL = "taskRevival";
    public static final String STREAM_REVIEW_CONCERNS = "reviewConcerns";
    public static final String STREAM_PHYSICAL_FPY = "physicalFpy";
    public static final String STREAM_PHYSICAL_TOKENS = "physicalTokensPerMerged";
    public static final String STREAM_PHYSICAL_POST_MERGE_REFUTATION = "physicalPostMergeRefutation";

    // Pass 4: Physical KPI SPC control bounds (trigger automatic SPC line stop when breached)
    public static final double DEFAULT_SPC_MIN_FPY = 0.50;
    public static final double DEFAULT_SPC_MAX_TOKENS_PER_MERGED_TASK = 350_000.0;
    public static final double DEFAULT_SPC_MAX_POST_MERGE_REFUTATION_RATE = 0.25;
    public static final long DEFAULT_SPC_MIN_FPY_SAMPLE = 5L;
    public static final long DEFAULT_SPC_MIN_TOKENS_SAMPLE = 3L;
    public static final long DEFAULT_SPC_MIN_REFUTATION_SAMPLE = 4L;

    // Pass 6.3: SCOPE Conformal Risk Control (ALONZO_CHERCH_21_DERIVED_CUTOFF)
    public static final double DEFAULT_CONFORMAL_ALPHA = 0.10;
    public static final int DEFAULT_CONFORMAL_MIN_SAMPLE = 10;
    public static final double DEFAULT_CONFORMAL_FALLBACK_CUTOFF = 0.75;
    public static final double DEFAULT_CONFORMAL_FLOOR = 0.55;
    public static final double DEFAULT_CONFORMAL_CEILING = 0.95;

    @Value("${spc.conformal.alpha:0.10}")
    private double conformalAlpha = DEFAULT_CONFORMAL_ALPHA;

    @Value("${spc.conformal.min-sample:10}")
    private int conformalMinSample = DEFAULT_CONFORMAL_MIN_SAMPLE;

    @Value("${spc.conformal.fallback-cutoff:0.75}")
    private double conformalFallbackCutoff = DEFAULT_CONFORMAL_FALLBACK_CUTOFF;

    @Value("${spc.conformal.floor:0.55}")
    private double conformalFloor = DEFAULT_CONFORMAL_FLOOR;

    @Value("${spc.conformal.ceiling:0.95}")
    private double conformalCeiling = DEFAULT_CONFORMAL_CEILING;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.services.verification.FactoryRecordService factoryRecordService;

    public void setFactoryRecordService(com.eneik.production.services.verification.FactoryRecordService factoryRecordService) {
        this.factoryRecordService = factoryRecordService;
    }

    @Value("${spc.min-fpy:0.50}")
    private double spcMinFpy = DEFAULT_SPC_MIN_FPY;

    @Value("${spc.max-tokens-per-merged-task:350000.0}")
    private double spcMaxTokensPerMergedTask = DEFAULT_SPC_MAX_TOKENS_PER_MERGED_TASK;

    @Value("${spc.max-post-merge-refutation-rate:0.25}")
    private double spcMaxPostMergeRefutationRate = DEFAULT_SPC_MAX_POST_MERGE_REFUTATION_RATE;

    @Value("${spc.min-fpy-sample:5}")
    private long spcMinFpySample = DEFAULT_SPC_MIN_FPY_SAMPLE;

    @Value("${spc.min-tokens-sample:3}")
    private long spcMinTokensSample = DEFAULT_SPC_MIN_TOKENS_SAMPLE;

    @Value("${spc.min-refutation-sample:4}")
    private long spcMinRefutationSample = DEFAULT_SPC_MIN_REFUTATION_SAMPLE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.kaizen.service.DefectJournalService defectJournalService;

    private static final String RESUME_COUNT_KEY = "ems_bounded_plan_resume_count";

    private static final Set<TaskStatus> TERMINAL_STATUSES =
            EnumSet.of(TaskStatus.done, TaskStatus.spike_completed, TaskStatus.failed);

    // Layer 0 taxonomy names (docs/ENGINEERING_INVARIANTS_CHARTER.md #1-16) - used to make a
    // KNOWN_PATTERN_VIOLATION Kaizen proposal cite the exact charter rule, not a bare number.
    public static final Map<Integer, String> CHARTER_PATTERN_NAMES = Map.ofEntries(
            Map.entry(1, "CAS vs read-then-write"),
            Map.entry(2, "Critical sections"),
            Map.entry(3, "Absorbing automaton states"),
            Map.entry(4, "Idempotency"),
            Map.entry(5, "Referential transparency"),
            Map.entry(6, "Category errors at serialization boundaries"),
            Map.entry(7, "Monotonic watermarks"),
            Map.entry(8, "Exact denominator scoping"),
            Map.entry(9, "Correlated entity consistency"),
            Map.entry(10, "Single choke point for a shared invariant"),
            Map.entry(11, "Gate granularity must match causal dependency"),
            Map.entry(12, "Independent verification, not self-attestation"),
            Map.entry(13, "Rigid designation on duplicate entities"),
            Map.entry(14, "Unified belief revision for external reality"),
            Map.entry(15, "External capacity is revisable belief not constant"),
            Map.entry(16, "Local extraction vs subscribed judgment")
    );

    private final FeatureRepository featureRepository;
    private final TaskRepository taskRepository;
    private final ProcessControlSnapshotRepository snapshotRepository;
    private final SixSigmaAuditService sixSigmaAuditService;
    private final ReviewConcernRepository reviewConcernRepository;
    private final PrReviewRepository prReviewRepository;
    private final com.eneik.production.repositories.TaskConflictRepository taskConflictRepository;
    private final com.eneik.production.repositories.JulesSessionRepository julesSessionRepository;
    private final DefectJournalRepository defectJournalRepository;
    private final KaizenService kaizenService;
    private final ProjectRepository projectRepository;

    // Self-injected proxy reference (2026-08-01, live incident: periodicRecompute -> recomputeForProject
    // was a plain self-invocation, which bypasses the Spring AOP proxy entirely - @Transactional on
    // recomputeForProject silently never activated when called this way. The first stream (qualityGate)
    // happened to survive anyway (plain @Column reads only); the second (prConflicts) hit a genuinely
    // lazy @ManyToOne with no Hibernate session open and threw LazyInitializationException. @Lazy breaks
    // the constructor circular-dependency this would otherwise create.
    private final ProcessControlService self;

    @Value("${process-control.baseline-epic-count:2}")
    private int baselineEpicCount;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    public void setTransactionTemplate(org.springframework.transaction.support.TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    public ProcessControlService(FeatureRepository featureRepository,
                                  TaskRepository taskRepository,
                                  ProcessControlSnapshotRepository snapshotRepository,
                                  SixSigmaAuditService sixSigmaAuditService,
                                  ReviewConcernRepository reviewConcernRepository,
                                  PrReviewRepository prReviewRepository,
                                  TaskConflictRepository taskConflictRepository,
                                  JulesSessionRepository julesSessionRepository,
                                  DefectJournalRepository defectJournalRepository,
                                  KaizenService kaizenService,
                                  ProjectRepository projectRepository,
                                  @org.springframework.context.annotation.Lazy ProcessControlService self) {
        this.featureRepository = featureRepository;
        this.taskRepository = taskRepository;
        this.snapshotRepository = snapshotRepository;
        this.sixSigmaAuditService = sixSigmaAuditService;
        this.reviewConcernRepository = reviewConcernRepository;
        this.prReviewRepository = prReviewRepository;
        this.taskConflictRepository = taskConflictRepository;
        this.julesSessionRepository = julesSessionRepository;
        this.defectJournalRepository = defectJournalRepository;
        this.kaizenService = kaizenService;
        this.projectRepository = projectRepository;
        this.self = self;
    }

    private record EpicPoint(UUID featureId, Instant completedAt, String sixSigmaMetricLabel, List<UUID> memberIds) {}

    /**
     * Project/epic-scoped evidence packet (Section VII, ELVIN_GOLDMAN_01_RELIABILITY_CHAIN / D010, Goldman;
     * ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK / D010, Goldman).
     * Enforces the boundary: u-chart evidence must cover only the target project's completed epics,
     * eliminating factory-wide findAll() on pr_reviews and task_conflicts without cross-project data leakage.
     */
    private record ScopedEvidencePacket(
            List<PrReviewEntity> reviews,
            List<TaskConflictEntity> conflicts,
            Map<UUID, UUID> taskBySessionId,
            Map<UUID, UUID> featureByTaskId,
            Map<UUID, List<TaskEntity>> tasksByCanonicalFeatureId
    ) {}

    /**
     * Gathers project-scoped review and conflict evidence covering completed epic IDs under this project.
     * Preserves review→session→task lineage and lazy-reference safety without full table scans.
     */
    private ScopedEvidencePacket acquireEvidencePacket(List<EpicPoint> completedEpics) {
        if (completedEpics == null || completedEpics.isEmpty()) {
            return new ScopedEvidencePacket(List.of(), List.of(), Map.of(), Map.of(), Map.of());
        }

        List<UUID> allFeatureIds = completedEpics.stream()
                .flatMap(ep -> ep.memberIds().stream())
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();

        List<TaskEntity> scopedTasks = allFeatureIds.isEmpty()
                ? List.of()
                : taskRepository.findByFeatureIdIn(allFeatureIds).stream()
                        .filter(java.util.Objects::nonNull)
                        .toList();

        if (scopedTasks.isEmpty()) {
            return new ScopedEvidencePacket(List.of(), List.of(), Map.of(), Map.of(), Map.of());
        }

        Map<UUID, UUID> canonicalByMemberFeatureId = new java.util.HashMap<>();
        for (EpicPoint ep : completedEpics) {
            for (UUID mId : ep.memberIds()) {
                canonicalByMemberFeatureId.put(mId, ep.featureId());
            }
        }

        Map<UUID, UUID> featureByTaskId = new java.util.HashMap<>();
        Map<UUID, List<TaskEntity>> tasksByCanonicalFeatureId = new java.util.HashMap<>();
        List<UUID> taskIds = new ArrayList<>();
        for (TaskEntity task : scopedTasks) {
            if (task.getId() != null) {
                taskIds.add(task.getId());
                if (task.getFeatureId() != null) {
                    UUID canonical = canonicalByMemberFeatureId.getOrDefault(task.getFeatureId(), task.getFeatureId());
                    featureByTaskId.put(task.getId(), canonical);
                    tasksByCanonicalFeatureId.computeIfAbsent(canonical, k -> new ArrayList<>()).add(task);
                }
            }
        }

        List<JulesSessionEntity> sessions = taskIds.isEmpty()
                ? List.of()
                : julesSessionRepository.findByTaskIdIn(taskIds);

        Map<UUID, UUID> taskBySessionId = new java.util.HashMap<>();
        List<UUID> sessionIds = new ArrayList<>();
        for (JulesSessionEntity session : sessions) {
            if (session.getId() != null) {
                sessionIds.add(session.getId());
                if (session.getTaskId() != null) {
                    taskBySessionId.put(session.getId(), session.getTaskId());
                }
            }
        }

        List<PrReviewEntity> reviews = sessionIds.isEmpty()
                ? List.of()
                : prReviewRepository.findByJulesSessionIdIn(sessionIds);

        List<TaskConflictEntity> conflicts = taskIds.isEmpty()
                ? List.of()
                : taskConflictRepository.findByTaskIdIn(taskIds);

        return new ScopedEvidencePacket(reviews, conflicts, taskBySessionId, featureByTaskId, tasksByCanonicalFeatureId);
    }

    /**
     * Periodic entry point (2026-08-01) - without this, ProcessControlService's u-chart math has no live
     * call site at all (same class of gap as the ReviewConcernRepository field-declaration miss caught
     * earlier this session: code that compiles and even has tests, but nothing in the running system ever
     * calls it). "Завод за 1 раз делает 1 проект" (operator) - always the CURRENT active project, never a
     * cross-project batch.
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedRate = 7200000, initialDelay = 120000)
    public void periodicRecompute() {
        try {
            UUID activeProjectId = sixSigmaAuditService.getActiveProjectId();
            if (activeProjectId != null) {
                self.recomputeForProject(activeProjectId);
            }
        } catch (Exception e) {
            log.error("[PROCESS-CONTROL] periodic recompute failed: ", e);
        }
    }

    /**
     * Recomputes and persists every u-chart snapshot for one project, one stream at a time. Idempotent:
     * wipes this project's existing snapshots for the stream and rewrites from scratch, since epic
     * completion order within a project never changes retroactively (only grows).
     *
     * Mechanism #9 (2026-11-24, D013/HikariPool): deliberately NOT @Transactional at the outer level so
     * read/computation passes never pin a Hikari connection past the 30s leak threshold; only the per-stream
     * snapshot replacement runs in a short TransactionTemplate boundary.
     */
    public List<ProcessControlSnapshotEntity> recomputeForProject(UUID projectId) {
        List<EpicPoint> completedEpics = completedEpicsInOrder(projectId);
        List<ProcessControlSnapshotEntity> all = new ArrayList<>();

        // Project/epic-scoped evidence packet (Section VII, ELVIN_GOLDMAN_01_RELIABILITY_CHAIN / D010, Goldman;
        // ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK / D010, Goldman).
        // Eliminates factory-wide findAll() on pr_reviews and task_conflicts. The packet strictly scopes
        // reviews and conflicts to task IDs under this project's completed epics, eliminating cross-project
        // data lineage contamination while preserving batch efficiency.
        ScopedEvidencePacket packet = acquireEvidencePacket(completedEpics);

        all.addAll(recomputeStream(projectId, completedEpics, STREAM_QUALITY_GATE,
                featureId -> sixSigmaAuditService.computeQualityGateCounts(null, featureId)));
        all.addAll(recomputeStream(projectId, completedEpics, STREAM_PR_CONFLICTS,
                featureId -> sixSigmaAuditService.computePrConflictCounts(null, featureId,
                        packet.reviews(), packet.conflicts())));
        all.addAll(recomputeStream(projectId, completedEpics, STREAM_TASK_REVIVAL,
                featureId -> taskRevivalCounts(featureId, packet)));
        all.addAll(recomputeStream(projectId, completedEpics, STREAM_REVIEW_CONCERNS,
                featureId -> reviewConcernCounts(featureId, packet)));
        // Pass 4: Evaluate the 3 physical KPIs (FPY, Tokens per Merged Task, Post-Merge Refutation Rate)
        // and emit structured D001..D015 defects + Kaizen escalation on any SPC control breach.
        evaluatePhysicalKpiControl(projectId, true);
        return all;
    }

    public record SpcBreach(
            String kpi,
            String defectCode,
            double observedValue,
            double controlLimit,
            String comparator,
            String explanation
    ) {}

    public record SpcLineControlDecision(
            UUID projectId,
            boolean lineStopRequired,
            SixSigmaAuditService.PhysicalKpis physicalKpis,
            List<SpcBreach> breaches,
            Map<String, Object> controlLimits,
            Instant evaluatedAt
    ) {
        public String summaryReason() {
            if (!lineStopRequired || breaches == null || breaches.isEmpty()) {
                return "SPC physical KPIs within control limits.";
            }
            return "SPC_LINE_STOP: " + breaches.stream()
                    .map(SpcBreach::explanation)
                    .collect(java.util.stream.Collectors.joining("; "));
        }
    }

    /**
     * Read-only evaluation of the 3 physical KPIs against SPC control limits (safe for policy/API checks).
     */
    public SpcLineControlDecision evaluatePhysicalKpiControl(UUID projectId) {
        return evaluatePhysicalKpiControl(projectId, false);
    }

    /**
     * Evaluates the 3 physical KPIs (FPY, Tokens per Merged Task, Post-Merge Refutation Rate) against
     * SPC control limits. When {@code recordBreaches} is true, logs D001..D015 defects into
     * {@code DefectJournalService} and notifies {@code KaizenService}.
     */
    public SpcLineControlDecision evaluatePhysicalKpiControl(UUID projectId, boolean recordBreaches) {
        SixSigmaAuditService.PhysicalKpis kpis = sixSigmaAuditService != null
                ? sixSigmaAuditService.computePhysicalKpis(projectId)
                : new SixSigmaAuditService.PhysicalKpis(projectId, 0.0, 0.0, 0L, 0L, false,
                        0.0, 0L, 0L, 0L, false, 0.0, 0.0, 0L, false, 0L);
        return evaluatePhysicalKpiControlFromKpis(projectId, kpis, recordBreaches);
    }

    public SpcLineControlDecision evaluatePhysicalKpiControlFromKpis(
            UUID projectId,
            SixSigmaAuditService.PhysicalKpis kpis,
            boolean recordBreaches) {
        List<SpcBreach> breaches = new ArrayList<>();
        if (kpis != null) {
            if (kpis.fpyMeasured() && kpis.terminalSampleSize() >= spcMinFpySample && kpis.fpy() < spcMinFpy) {
                breaches.add(new SpcBreach(
                        STREAM_PHYSICAL_FPY,
                        "D010",
                        kpis.fpy(),
                        spcMinFpy,
                        "<",
                        String.format(java.util.Locale.US,
                                "FPY %.1f%% (%d/%d) fell below SPC lower control limit %.1f%%",
                                kpis.fpyPercent(), kpis.firstPassSuccessCount(), kpis.terminalSampleSize(), spcMinFpy * 100.0)
                ));
            }
            if (kpis.tokensMeasured() && kpis.mergedTasksCount() >= spcMinTokensSample
                    && kpis.tokensPerMergedTask() > spcMaxTokensPerMergedTask) {
                breaches.add(new SpcBreach(
                        STREAM_PHYSICAL_TOKENS,
                        "D014",
                        kpis.tokensPerMergedTask(),
                        spcMaxTokensPerMergedTask,
                        ">",
                        String.format(java.util.Locale.US,
                                "Tokens per merged task %.0f (%d merged) exceeded SPC upper control limit %.0f",
                                kpis.tokensPerMergedTask(), kpis.mergedTasksCount(), spcMaxTokensPerMergedTask)
                ));
            }
            if (kpis.refutationMeasured() && kpis.mergedTasksCount() >= spcMinRefutationSample
                    && kpis.postMergeRefutationRate() > spcMaxPostMergeRefutationRate) {
                breaches.add(new SpcBreach(
                        STREAM_PHYSICAL_POST_MERGE_REFUTATION,
                        "D008",
                        kpis.postMergeRefutationRate(),
                        spcMaxPostMergeRefutationRate,
                        ">",
                        String.format(java.util.Locale.US,
                                "Post-merge refutation rate %.1f%% (%d/%d) exceeded SPC upper control limit %.1f%%",
                                kpis.postMergeRefutationPercent(), kpis.refutedMergedCount(), kpis.mergedTasksCount(),
                                spcMaxPostMergeRefutationRate * 100.0)
                ));
            }
        }

        boolean stopLine = !breaches.isEmpty();
        if (stopLine && recordBreaches) {
            log.warn("[SPC-LINE-STOP] project={} breaches={}", projectId, breaches.size());
            for (SpcBreach breach : breaches) {
                if (defectJournalService != null) {
                    defectJournalService.recordDefect(
                            projectId, null, null, breach.defectCode(),
                            "CRITICAL", "DEFECT_ELIMINATION", breach.kpi(),
                            "SPC_LINE_STOP_" + breach.kpi().toUpperCase(java.util.Locale.ROOT),
                            breach.explanation(), breach.observedValue()
                    );
                }
            }
        }

        Map<String, Object> limits = new java.util.LinkedHashMap<>();
        limits.put("minFpy", spcMinFpy);
        limits.put("minFpySample", spcMinFpySample);
        limits.put("maxTokensPerMergedTask", spcMaxTokensPerMergedTask);
        limits.put("minTokensSample", spcMinTokensSample);
        limits.put("maxPostMergeRefutationRate", spcMaxPostMergeRefutationRate);
        limits.put("minRefutationSample", spcMinRefutationSample);
        ConformalCutoffResult conformal = computeDerivedConformalCutoff(projectId);
        limits.put("conformalCutoff", conformal.cutoff());
        limits.put("conformalMode", conformal.mode());
        limits.put("conformalDerived", conformal.derived());

        return new SpcLineControlDecision(
                projectId,
                stopLine,
                kpis,
                List.copyOf(breaches),
                limits,
                Instant.now()
        );
    }

    public boolean isLineStopActive(UUID projectId) {
        return evaluatePhysicalKpiControl(projectId, false).lineStopRequired();
    }

    /**
     * Pass 6.3 (SCOPE Conformal Risk Control / ALONZO_CHERCH_21_DERIVED_CUTOFF):
     * Single historical blind-judge calibration observation belonging strictly to one project.
     */
    public record ConformalObservation(double confidence, boolean adverse, String verdict) {}

    /**
     * Pass 6.3: Result of Church's derived cutoff derivation from the project's own score distribution.
     * Explicitly distinguishes empirical derivation (N >= minSample & spread > 0) from declared cold-start
     * or zero-spread fallbacks so no cutoff ever masquerades as empirical without data.
     */
    public record ConformalCutoffResult(
            UUID projectId,
            double cutoff,
            double alpha,
            int sampleSize,
            int minSampleSize,
            boolean derived,
            String mode,
            double spread,
            String explanation
    ) {}

    public static ConformalCutoffResult coldStartFallbackCutoff(UUID projectId) {
        return new ConformalCutoffResult(
                projectId,
                DEFAULT_CONFORMAL_FALLBACK_CUTOFF,
                DEFAULT_CONFORMAL_ALPHA,
                0,
                DEFAULT_CONFORMAL_MIN_SAMPLE,
                false,
                "DECLARED_COLD_START",
                0.0,
                "Declared fallback cutoff (0.75) used because calibration sample size 0 < 10 (ALONZO_CHERCH_21_DERIVED_CUTOFF)."
        );
    }

    /**
     * Computes the project-scoped SCOPE conformal cutoff from persisted blind-judge verdicts in factory_records.
     * Strictly scoped to {@code projectId} — never mixes calibration distributions across projects.
     */
    public ConformalCutoffResult computeDerivedConformalCutoff(UUID projectId) {
        if (projectId == null || factoryRecordService == null) {
            return computeDerivedConformalCutoffFromObservations(projectId, List.of());
        }
        var records = factoryRecordService.findByProjectAndType(
                projectId, com.eneik.production.services.verification.FactoryRecordService.TYPE_BLIND_JUDGE);
        java.util.Set<UUID> postMergeRefutedTaskIds = new java.util.HashSet<>();
        if (taskRepository != null) {
            var projectTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId);
            if (projectTasks != null) {
                for (var t : projectTasks) {
                    if (t != null && t.getId() != null && !t.isBaselineArchived() && t.deliveryRefuted()) {
                        postMergeRefutedTaskIds.add(t.getId());
                    }
                }
            }
        }
        List<ConformalObservation> observations = new ArrayList<>();
        for (var rec : records) {
            if (rec == null || rec.getPayloadJson() == null) continue;
            var payload = rec.getPayloadJson();
            if (!payload.has("confidence") || !payload.get("confidence").isNumber()) continue;
            double conf = payload.get("confidence").asDouble();
            if (!Double.isFinite(conf) || conf < 0.0 || conf > 1.0) continue;
            String belnap = payload.path("belnapStatus").asText("").trim().toUpperCase(java.util.Locale.ROOT);
            String verdict = payload.path("verdict").asText("").trim().toUpperCase(java.util.Locale.ROOT);
            // Pass 6.6: Exclude pre-merge REFUTED (confidence in rejection, not false approval) and
            // SCOPE conformal abstentions (NEITHER/UNDECIDABLE) to prevent cutoff self-erosion.
            boolean isCorroborated = "TRUE".equals(belnap) || "CORROBORATED".equals(verdict);
            if (!isCorroborated) {
                continue;
            }
            boolean postMergeRefuted = payload.path("postMergeRefuted").asBoolean(false)
                    || (rec.getTaskId() != null && postMergeRefutedTaskIds.contains(rec.getTaskId()));
            observations.add(new ConformalObservation(conf, postMergeRefuted, "CORROBORATED"));
        }
        return computeDerivedConformalCutoffFromObservations(projectId, observations);
    }

    /**
     * Pure deterministic SCOPE Split Conformal cutoff derivation (ALONZO_CHERCH_21_DERIVED_CUTOFF):
     * - Calibrates strictly on CORROBORATED verdicts (excluding pre-merge REFUTED and NEITHER/UNDECIDABLE
     *   abstentions to prevent self-erosion).
     * - When N < minSample (default 10): returns declared fallback cutoff with mode=DECLARED_COLD_START.
     * - When empirical spread == 0 (all scores identical): returns declared fallback cutoff with mode=DECLARED_ZERO_SPREAD.
     * - When N >= minSample and spread > 0:
     *     * If confirmed post-merge false approvals (adverse CORROBORATED) >= 3, derives the finite-sample
     *       (1 - alpha) split-conformal upper quantile of false-approval confidences (bounded below by fallback).
     *     * If 1..2 confirmed post-merge false approvals exist, raises the risk barrier to max(fallback, maxFalseConf).
     *     * If 0 false approvals exist, keeps the risk barrier at fallback for consistently high confidence
     *       (no penalty for stable high accuracy) and tightens UPWARD only when judge uncertainty
     *       q_{1-alpha}(1 - C) exceeds (1 - fallback) (eliminating the inverted lower-quantile bug).
     */
    public ConformalCutoffResult computeDerivedConformalCutoffFromObservations(
            UUID projectId, List<ConformalObservation> observations) {
        double alpha = Math.max(0.01, Math.min(0.49, conformalAlpha));
        int minSample = Math.max(2, conformalMinSample);
        double fallback = clampConformal(conformalFallbackCutoff);

        List<ConformalObservation> valid = observations == null ? List.of() : observations.stream()
                .filter(o -> o != null && Double.isFinite(o.confidence()) && o.confidence() >= 0.0 && o.confidence() <= 1.0)
                .filter(o -> {
                    String v = o.verdict() == null ? "" : o.verdict().trim().toUpperCase(java.util.Locale.ROOT);
                    // Exclude pre-merge REFUTED and UNDECIDABLE/NEITHER conformal abstentions
                    return !"REFUTED".equals(v) && !"UNDECIDABLE".equals(v) && !"NEITHER".equals(v);
                })
                .toList();
        int n = valid.size();

        if (n < minSample) {
            return new ConformalCutoffResult(
                    projectId,
                    fallback,
                    alpha,
                    n,
                    minSample,
                    false,
                    "DECLARED_COLD_START",
                    0.0,
                    String.format(java.util.Locale.US,
                            "Declared fallback cutoff %.2f used because project calibration sample %d < minSample %d (ALONZO_CHERCH_21_DERIVED_CUTOFF).",
                            fallback, n, minSample)
            );
        }

        double minConf = valid.stream().mapToDouble(ConformalObservation::confidence).min().orElse(0.0);
        double maxConf = valid.stream().mapToDouble(ConformalObservation::confidence).max().orElse(0.0);
        double spread = Math.max(0.0, maxConf - minConf);

        if (spread < 1e-6) {
            return new ConformalCutoffResult(
                    projectId,
                    fallback,
                    alpha,
                    n,
                    minSample,
                    false,
                    "DECLARED_ZERO_SPREAD",
                    0.0,
                    String.format(java.util.Locale.US,
                            "Declared fallback cutoff %.2f used because calibration scores have zero spread (all %.4f across N=%d; ALONZO_CHERCH_21_DERIVED_CUTOFF).",
                            fallback, minConf, n)
            );
        }

        List<Double> falseApprovalConfs = valid.stream()
                .filter(ConformalObservation::adverse)
                .map(ConformalObservation::confidence)
                .sorted()
                .toList();

        double rawCutoff;
        String derivationBasis;
        if (falseApprovalConfs.size() >= 3) {
            double qFalseApproval = splitConformalUpperQuantile(falseApprovalConfs, alpha);
            rawCutoff = Math.max(fallback, qFalseApproval);
            derivationBasis = String.format(java.util.Locale.US,
                    "post-merge false-approval split-conformal (1-alpha=%.2f) quantile over %d refuted approvals (N=%d, spread=%.4f)",
                    1.0 - alpha, falseApprovalConfs.size(), n, spread);
        } else if (!falseApprovalConfs.isEmpty()) {
            double maxFalseApproval = falseApprovalConfs.get(falseApprovalConfs.size() - 1);
            rawCutoff = Math.max(fallback, maxFalseApproval);
            derivationBasis = String.format(java.util.Locale.US,
                    "post-merge false-approval upper risk barrier over %d refuted approval(s) (max=%.4f, N=%d, spread=%.4f)",
                    falseApprovalConfs.size(), maxFalseApproval, n, spread);
        } else {
            List<Double> nonconformitySorted = valid.stream()
                    .map(o -> 1.0 - o.confidence())
                    .sorted()
                    .toList();
            double qNonconformity = splitConformalUpperQuantile(nonconformitySorted, alpha);
            double allowedUncertainty = 1.0 - fallback;
            double excessUncertainty = Math.max(0.0, qNonconformity - allowedUncertainty);
            rawCutoff = fallback + 0.5 * excessUncertainty;
            derivationBasis = String.format(java.util.Locale.US,
                    "zero-refutation upper risk barrier (1-alpha=%.2f, q_nonconf=%.4f, N=%d, spread=%.4f, range=[%.2f, %.2f])",
                    1.0 - alpha, qNonconformity, n, spread, minConf, maxConf);
        }

        double bounded = round4(clampConformal(rawCutoff));
        return new ConformalCutoffResult(
                projectId,
                bounded,
                alpha,
                n,
                minSample,
                true,
                "EMPIRICAL_CONFORMAL",
                round4(spread),
                String.format(java.util.Locale.US,
                        "Derived SCOPE conformal cutoff %.4f from %s (raw=%.4f, bounds=[%.2f, %.2f]).",
                        bounded, derivationBasis, rawCutoff, conformalFloor, conformalCeiling)
        );
    }

    static double splitConformalUpperQuantile(List<Double> sortedAsc, double alpha) {
        if (sortedAsc == null || sortedAsc.isEmpty()) {
            return DEFAULT_CONFORMAL_FALLBACK_CUTOFF;
        }
        int n = sortedAsc.size();
        int rank = (int) Math.ceil((n + 1) * (1.0 - alpha));
        int idx = Math.max(0, Math.min(n - 1, rank - 1));
        return sortedAsc.get(idx);
    }

    private double clampConformal(double value) {
        double floor = Math.max(0.0, Math.min(0.99, conformalFloor));
        double ceiling = Math.max(floor, Math.min(1.0, conformalCeiling));
        return Math.max(floor, Math.min(ceiling, value));
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    // Engineering invariant #13 (docs/ENGINEERING_INVARIANTS_CHARTER.md, Frege substitutivity salva
    // veritate): this used to query dismissedAt-filtered epics directly, with no knowledge at all of
    // ClientDeliverableReadinessService's duplicate-epic tie-break - a duplicate pair (one "winner", one
    // "loser", same real epic) read as TWO separate u-chart subgroups here, while /epics and productReadiness
    // saw only one. Reading FeatureEntity.canonicalFeatureId directly (set once, rigidly, by
    // ClientDeliverableReadinessService.unionDuplicateFeature) instead of calling into that service avoids
    // adding a new bean dependency here - the pointer itself, once persisted, is the single source of truth
    // every consumer can read independently and still agree (that agreement IS the invariant).
    private List<EpicPoint> completedEpicsInOrder(UUID projectId) {
        List<FeatureEntity> epics = featureRepository.findByProjectIdAndDismissedAtIsNull(projectId);
        Map<UUID, List<UUID>> memberIdsByCanonical = new java.util.HashMap<>();
        for (FeatureEntity epic : epics) {
            UUID canonical = epic.getCanonicalFeatureId() != null ? epic.getCanonicalFeatureId() : epic.getId();
            memberIdsByCanonical.computeIfAbsent(canonical, k -> new ArrayList<>()).add(epic.getId());
        }
        List<UUID> allEpicIds = epics.stream()
                .map(FeatureEntity::getId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        Map<UUID, List<TaskEntity>> tasksByFeatureId = allEpicIds.isEmpty()
                ? Map.of()
                : taskRepository.findByFeatureIdIn(allEpicIds).stream()
                        .filter(t -> t != null && t.getFeatureId() != null)
                        .collect(java.util.stream.Collectors.groupingBy(TaskEntity::getFeatureId));

        List<EpicPoint> points = new ArrayList<>();
        for (FeatureEntity epic : epics) {
            if (epic.getCanonicalFeatureId() != null) {
                continue; // a duplicate's own real work is rolled into its canonical epic's point below
            }
            List<UUID> memberIds = memberIdsByCanonical.getOrDefault(epic.getId(), List.of(epic.getId()));
            List<TaskEntity> tasks = memberIds.stream()
                    .flatMap(id -> tasksByFeatureId.getOrDefault(id, List.of()).stream())
                    .toList();
            if (tasks.isEmpty()) continue;
            boolean allTerminal = tasks.stream().allMatch(t -> TERMINAL_STATUSES.contains(t.getStatus()));
            if (!allTerminal) continue;
            Instant completedAt = tasks.stream()
                    .map(TaskEntity::getUpdatedAt)
                    .filter(java.util.Objects::nonNull)
                    .max(Comparator.naturalOrder())
                    .orElse(epic.getCreatedAt());
            points.add(new EpicPoint(epic.getId(), completedAt, epic.getSixSigmaMetric(), memberIds));
        }
        points.sort(Comparator.comparing(EpicPoint::completedAt));
        return points;
    }

    @FunctionalInterface
    private interface CountFn {
        DefectOpportunityCount apply(UUID featureId);
    }

    private List<ProcessControlSnapshotEntity> recomputeStream(UUID projectId, List<EpicPoint> completedEpics,
                                                                 String stream, CountFn countFn) {
        int total = completedEpics.size();
        int locked = Math.min(baselineEpicCount, total);

        List<DefectOpportunityCount> counts = new ArrayList<>();
        for (EpicPoint ep : completedEpics) {
            DefectOpportunityCount c = countFn.apply(ep.featureId());
            counts.add(c != null ? c : new DefectOpportunityCount(0, 0));
        }

        // Pooled baseline centerline from exactly the first `locked` epics, by completion order - a
        // stable set that never changes as later epics complete (Phase 1/Phase 2 discipline).
        long baselineDefects = 0;
        long baselineOpportunities = 0;
        for (int i = 0; i < locked; i++) {
            baselineDefects += counts.get(i).defects();
            baselineOpportunities += counts.get(i).opportunities();
        }
        boolean baselineLocked = total >= baselineEpicCount && baselineOpportunities > 0;
        double centerLine = baselineOpportunities > 0 ? (double) baselineDefects / baselineOpportunities : 0.0;

        List<Double> monitoringUValues = new ArrayList<>();
        List<ProcessControlSnapshotEntity> snapshots = new ArrayList<>();

        for (int i = 0; i < total; i++) {
            EpicPoint ep = completedEpics.get(i);
            DefectOpportunityCount c = counts.get(i);
            double u = c.opportunities() > 0 ? (double) c.defects() / c.opportunities() : 0.0;
            boolean isMonitoring = baselineLocked && i >= locked;

            double ucl = 0.0;
            double lcl = 0.0;
            boolean outOfControl = false;
            String weSignal = null;

            if (baselineLocked) {
                double spread = c.opportunities() > 0 ? 3.0 * Math.sqrt(centerLine / c.opportunities()) : 0.0;
                ucl = centerLine + spread;
                lcl = Math.max(0.0, centerLine - spread);
            }

            if (isMonitoring) {
                monitoringUValues.add(u);
                if (u > ucl || u < lcl) {
                    outOfControl = true;
                }
                weSignal = detectWesternElectricSignal(monitoringUValues, centerLine);
                if (weSignal != null) {
                    outOfControl = true;
                }
            }

            ProcessControlSnapshotEntity snap = new ProcessControlSnapshotEntity();
            snap.setProjectId(projectId);
            snap.setFeatureId(ep.featureId());
            snap.setStream(stream);
            snap.setSequenceIndex(i);
            snap.setU(u);
            snap.setN(c.opportunities());
            snap.setDefects(c.defects());
            snap.setCenterLine(centerLine);
            snap.setUpperControlLimit(ucl);
            snap.setLowerControlLimit(lcl);
            snap.setPhase(isMonitoring ? "MONITORING" : "BASELINE");
            snap.setOutOfControl(outOfControl);
            snap.setWesternElectricSignal(weSignal);
            snap.setSixSigmaMetricLabel(ep.sixSigmaMetricLabel());
            snap.setComputedAt(Instant.now());
            snapshots.add(snap);
        }

        List<ProcessControlSnapshotEntity> saved = replaceStreamSnapshotsInShortTx(projectId, stream, snapshots);
        long outOfControlCount = saved.stream().filter(ProcessControlSnapshotEntity::isOutOfControl).count();
        if (outOfControlCount > 0) {
            log.warn("[PROCESS-CONTROL] project={} stream={} {} out-of-control point(s) of {} monitoring point(s)",
                    projectId, stream, outOfControlCount, Math.max(0, total - locked));
        }

        // Layer 4 loop-closing: react only to the CURRENT state (latest epic), not a replay of every
        // historical excursion on every recompute - a u-chart's job is "is the process out of control
        // right now", and each past excursion already had its moment when it was the latest point.
        if (!saved.isEmpty()) {
            ProcessControlSnapshotEntity latest = saved.get(saved.size() - 1);
            if (latest.isOutOfControl()) {
                closeLoop(projectId, stream, latest);
            }
        }
        return saved;
    }

    private List<ProcessControlSnapshotEntity> replaceStreamSnapshotsInShortTx(
            UUID projectId, String stream, List<ProcessControlSnapshotEntity> snapshots) {
        if (transactionTemplate != null) {
            List<ProcessControlSnapshotEntity> result = transactionTemplate.execute(status -> {
                snapshotRepository.deleteAll(snapshotRepository.findByProjectIdAndStreamOrderBySequenceIndexAsc(projectId, stream));
                return snapshotRepository.saveAll(snapshots);
            });
            return result != null ? result : List.of();
        }
        snapshotRepository.deleteAll(snapshotRepository.findByProjectIdAndStreamOrderBySequenceIndexAsc(projectId, stream));
        return snapshotRepository.saveAll(snapshots);
    }

    /**
     * Layer 4 (Analyze -> Improve): a u-chart out-of-control signal is diagnosed by looking at the
     * underlying defect events already recorded for this epic. If they carry a consistent
     * rootCausePatternId (Layer 0), this is a KNOWN fix shape - raise a KNOWN_PATTERN_VIOLATION proposal
     * citing the exact charter rule. If uncategorized, raise a SYSTEMIC_DEFECT proposal flagged as a
     * candidate new invariant pattern - the taxonomy itself is meant to grow from real incidents.
     */
    private void closeLoop(UUID projectId, String stream, ProcessControlSnapshotEntity signal) {
        List<Integer> patternIds;
        if (STREAM_REVIEW_CONCERNS.equals(stream)) {
            patternIds = reviewConcernRepository.findByFeatureId(signal.getFeatureId()).stream()
                    .map(ReviewConcernEntity::getRootCausePatternId)
                    .filter(java.util.Objects::nonNull)
                    .toList();
        } else {
            patternIds = defectJournalRepository.findByFeatureId(signal.getFeatureId()).stream()
                    .map(DefectJournalEntity::getRootCausePatternId)
                    .filter(java.util.Objects::nonNull)
                    .toList();
        }

        String projectName = projectRepository.findById(projectId)
                .map(com.eneik.production.models.persistence.ProjectEntity::getName)
                .orElse(null);
        String title = String.format("u-chart out of control: %s (epic %s)", stream, signal.getFeatureId());
        String description = String.format(
                "Stream '%s' u=%.4f outside [%.4f, %.4f] (centerline %.4f)%s at epic sequence #%d.%s",
                stream, signal.getU(), signal.getLowerControlLimit(), signal.getUpperControlLimit(),
                signal.getCenterLine(),
                signal.getWesternElectricSignal() != null ? " [Western Electric: " + signal.getWesternElectricSignal() + "]" : "",
                signal.getSequenceIndex(),
                // 2026-08-07: the epic owner's own operational definition of what quality means here
                // (FeatureEntity.sixSigmaMetric, carried onto the snapshot in recomputeStream) - gives a
                // human reviewer the actual business meaning of this excursion, not just a raw stream name.
                signal.getSixSigmaMetricLabel() != null && !signal.getSixSigmaMetricLabel().isBlank()
                        ? " The epic's own quality target: \"" + signal.getSixSigmaMetricLabel() + "\"." : "");

        if (!patternIds.isEmpty()) {
            int dominant = patternIds.stream()
                    .collect(java.util.stream.Collectors.groupingBy(p -> p, java.util.stream.Collectors.counting()))
                    .entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .orElse(patternIds.get(0));
            String patternName = CHARTER_PATTERN_NAMES.getOrDefault(dominant, "uncatalogued");
            kaizenService.recordKnownPatternViolationProposal(projectId, projectName, dominant, patternName, title, description);
        } else {
            // Uncategorized / missing rootCausePatternId on defect events is a defect in the factory's own classifier/workshops,
            // NOT product deliverable work. Per Operator Dmitry Efremov's directive and GEMINI.md Sovereign Boundary:
            // Route to factory / engineer proposal (projectId = null, projectName = "Factory"), never product project.
            kaizenService.recordSystemicDefectProposal(null, "Factory", title,
                    description + " No underlying defect event carries a rootCausePatternId yet - candidate new invariant pattern, uncategorized.");
        }
    }

    /**
     * Western Electric rules beyond a simple 3σ excursion - catches slow drift, not just sudden spikes.
     * Evaluated only against the MONITORING-phase sequence so far (baseline points are the reference,
     * never flagged against themselves).
     */
    private String detectWesternElectricSignal(List<Double> monitoringUValues, double centerLine) {
        int n = monitoringUValues.size();
        if (n >= 8) {
            List<Double> last8 = monitoringUValues.subList(n - 8, n);
            boolean allAbove = last8.stream().allMatch(v -> v > centerLine);
            boolean allBelow = last8.stream().allMatch(v -> v < centerLine);
            if (allAbove || allBelow) {
                return "8_CONSECUTIVE_SAME_SIDE";
            }
        }
        if (n >= 6) {
            List<Double> last6 = monitoringUValues.subList(n - 6, n);
            boolean increasing = true;
            boolean decreasing = true;
            for (int i = 1; i < last6.size(); i++) {
                if (last6.get(i) <= last6.get(i - 1)) increasing = false;
                if (last6.get(i) >= last6.get(i - 1)) decreasing = false;
            }
            if (increasing || decreasing) {
                return "6_POINT_TREND";
            }
        }
        return null;
    }

    private DefectOpportunityCount taskRevivalCounts(UUID featureId, ScopedEvidencePacket packet) {
        List<TaskEntity> tasks = packet.tasksByCanonicalFeatureId().getOrDefault(featureId, List.of());
        long defects = tasks.stream()
                .filter(t -> t.getPayload() != null && t.getPayload().path(RESUME_COUNT_KEY).asInt(0) > 0)
                .count();
        return new DefectOpportunityCount(defects, tasks.size());
    }

    /**
     * Takes the evidence already read for this recompute (Section VII, ELVIN_GOLDMAN_01_RELIABILITY_CHAIN / D010).
     * Leverages pre-indexed taskBySessionId and featureByTaskId from the scoped evidence packet to avoid
     * N+1 findById lookups, falling back to repository queries if an entry is unindexed.
     */
    private DefectOpportunityCount reviewConcernCounts(UUID featureId,
            ScopedEvidencePacket evidencePacket) {
        long defects = reviewConcernRepository.findByFeatureId(featureId).size();
        long reviewPasses = evidencePacket.reviews().stream()
                .filter(r -> {
                    if (r.getJulesSessionId() == null) return false;
                    UUID taskId = evidencePacket.taskBySessionId().get(r.getJulesSessionId());
                    UUID taskFeatureId = taskId != null ? evidencePacket.featureByTaskId().get(taskId) : null;
                    if (taskFeatureId != null) {
                        return featureId.equals(taskFeatureId);
                    }
                    var sessionOpt = julesSessionRepository.findById(r.getJulesSessionId());
                    if (sessionOpt.isEmpty()) return false;
                    var taskOpt = taskRepository.findById(sessionOpt.get().getTaskId());
                    return taskOpt.isPresent() && featureId.equals(taskOpt.get().getFeatureId());
                })
                .count();
        return new DefectOpportunityCount(defects, reviewPasses);
    }

    private DefectOpportunityCount reviewConcernCounts(UUID featureId,
            List<PrReviewEntity> reviewEvidence) {
        return reviewConcernCounts(featureId, new ScopedEvidencePacket(reviewEvidence, List.of(), Map.of(), Map.of(), Map.of()));
    }
}
