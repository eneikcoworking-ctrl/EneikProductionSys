package com.eneik.production.services.audit;

import com.eneik.production.models.persistence.OnboardingAuditFindingEntity;
import com.eneik.production.models.persistence.PrReviewEntity;
import com.eneik.production.models.persistence.TaskConflictEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.OnboardingAuditFindingRepository;
import com.eneik.production.repositories.PrReviewRepository;
import com.eneik.production.repositories.TaskConflictRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.lever.LeverAgreement;
import com.eneik.production.services.lever.LeverPromotionService;
import com.eneik.production.services.lever.LeverStage;
import com.eneik.production.toc.service.TocSentinelService;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Six Sigma & System Quality Audit Engine.
 * Calculates DPMO (Defects Per Million Opportunities), First Time Yield (FTY),
 * and Sigma Level (Z-score) across code delivery, quality gates, and runtime execution.
 */
@Service
public class SixSigmaAuditService {

    private static final Logger log = LoggerFactory.getLogger(SixSigmaAuditService.class);

    private final PrReviewRepository prReviewRepository;
    private final TaskConflictRepository taskConflictRepository;
    private final TaskRepository taskRepository;
    private final OnboardingAuditFindingRepository onboardingAuditFindingRepository;
    private final com.eneik.production.repositories.ProjectRepository projectRepository;
    private final com.eneik.production.repositories.JulesSessionRepository julesSessionRepository;
    private final TocSentinelService tocSentinelService;
    private final com.eneik.production.repositories.FeatureRepository featureRepository;
    private final com.eneik.production.repositories.CodeIntegrityFindingRepository codeIntegrityFindingRepository;
    private final com.eneik.production.repositories.CapabilityObservationRepository capabilityObservationRepository;
    private final com.eneik.production.repositories.FalsificationRunRepository falsificationRunRepository;
    private final LeverPromotionService leverPromotionService;

    public static final String P1_ROLE_DRIFT_EWMA = "P1_ROLE_DRIFT_EWMA";

    public SixSigmaAuditService(PrReviewRepository prReviewRepository,
                                TaskConflictRepository taskConflictRepository,
                                TaskRepository taskRepository,
                                OnboardingAuditFindingRepository onboardingAuditFindingRepository,
                                com.eneik.production.repositories.CapabilityObservationRepository capabilityObservationRepository,
                                com.eneik.production.repositories.ProjectRepository projectRepository,
                                com.eneik.production.repositories.JulesSessionRepository julesSessionRepository,
                                TocSentinelService tocSentinelService,
                                com.eneik.production.repositories.FeatureRepository featureRepository,
                                com.eneik.production.repositories.CodeIntegrityFindingRepository codeIntegrityFindingRepository,
                                com.eneik.production.repositories.FalsificationRunRepository falsificationRunRepository,
                                LeverPromotionService leverPromotionService) {
        this.prReviewRepository = prReviewRepository;
        this.taskConflictRepository = taskConflictRepository;
        this.taskRepository = taskRepository;
        this.onboardingAuditFindingRepository = onboardingAuditFindingRepository;
        this.capabilityObservationRepository = capabilityObservationRepository;
        this.projectRepository = projectRepository;
        this.julesSessionRepository = julesSessionRepository;
        this.tocSentinelService = tocSentinelService;
        this.featureRepository = featureRepository;
        this.codeIntegrityFindingRepository = codeIntegrityFindingRepository;
        this.falsificationRunRepository = falsificationRunRepository;
        this.leverPromotionService = leverPromotionService;
    }

    public record SixSigmaAuditReport(
            UUID projectId,
            String projectName,
            long totalOpportunities,
            long totalDefects,
            double dpmo,
            double yieldRatePercent,
            double sigmaLevel,
            String qualityTier,
            Map<String, Object> defectBreakdown,
            Map<String, Object> tocOperationalMetrics,
            Instant auditedAt
    ) {}

    /**
     * 2026-08-04 (3-layer Factory/Delivery/Product model, real bug fixed as part of building it): this
     * used to call calculateProjectSixSigmaAudit(getActiveProjectId()) - which, despite the method's own
     * name, is NOT factory-wide at all. calculateProjectSixSigmaAudit immediately coerces any null
     * projectId to a specific project via getActiveProjectId() before its own targetProjectId==null
     * branches (cross-project TOC anomalies, factory-wide opportunity floors) ever get a chance to run -
     * they were dead code, unreachable through any public call path. This is the genuine Layer 1
     * "Factory" number: cross-project, the only caller of calculateSixSigmaAuditInternal with a real null.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public SixSigmaAuditReport calculateFullSixSigmaAudit() {
        return calculateSixSigmaAuditInternal(null);
    }

    /**
     * Resolves the single active project ID for project-scoped quality audits.
     *
     * Invariants (Operator decision, 2026-09-11; NUEL_BELNAP_03_TRUTH_STATUS_TABLE / D012):
     * 1. Status strictly ProjectStatus.active (remove non-existent 'orchestrated').
     * 2. No fallback to arbitrary project in DB ("неизвестное не становится ответом"):
     *    if no active project exists, returns null (undetermined).
     * 3. Factory invariant: "Завод за 1 раз делает 1 проект" (ProcessControlService:131).
     *    If multiple active projects exist, logs a warning and returns null (undetermined),
     *    never picking an arbitrary project at random.
     * 4. Scoped query (ELVIN_GOLDMAN_01_RELIABILITY_CHAIN / D010):
     *    uses projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active),
     *    never projectRepository.findAll().
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public UUID getActiveProjectId() {
        List<com.eneik.production.models.persistence.ProjectEntity> activeProjects =
                projectRepository.findByStatusOrderByCreatedAtDesc(com.eneik.production.models.persistence.ProjectStatus.active);
        if (activeProjects == null || activeProjects.isEmpty()) {
            log.info("[SIX-SIGMA-AUDIT] No active project found with status active; active project is undetermined.");
            return null;
        }
        if (activeProjects.size() > 1) {
            log.warn("[SIX-SIGMA-AUDIT] Ambiguous active project: expected at most 1 active project ('Завод за 1 раз делает 1 проект'), but found {}: {}. Active project is undetermined.",
                    activeProjects.size(), activeProjects.stream().map(com.eneik.production.models.persistence.ProjectEntity::getId).toList());
            return null;
        }
        return activeProjects.get(0).getId();
    }

    /**
     * Layer 2 "Delivery" quality: full history for ONE project (including dismissed/duplicate/failed work
     * that ever went through PR review or a quality gate for it), excluding runtime platform anomalies.
     *
     * Disambiguation (2026-09-11, operator directive; ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK / D010):
     * Do not confuse Layer 2 Delivery Quality with Layer 1 Factory Quality (calculateFullSixSigmaAudit)
     * or Layer 3 Product Quality (calculateProductLayerSixSigmaAudit).
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public SixSigmaAuditReport calculateDeliverySixSigmaAudit(UUID projectId) {
        if (projectId == null) {
            projectId = getActiveProjectId();
        }
        if (projectId == null) {
            return new SixSigmaAuditReport(
                    null,
                    "NO_ACTIVE_PROJECT",
                    0L,
                    0L,
                    0.0,
                    0.0,
                    0.0,
                    "UNDETERMINED",
                    Map.of("status", "undetermined", "reason", "No active project exists to evaluate delivery quality"),
                    Map.of("deliveryEvaluation", "undetermined"),
                    Instant.now()
            );
        }
        return calculateSixSigmaAuditInternal(projectId);
    }

    /**
     * Alias for {@link #calculateDeliverySixSigmaAudit(UUID)}.
     * Kept for backward compatibility with existing callers.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public SixSigmaAuditReport calculateProjectSixSigmaAudit(UUID projectId) {
        return calculateDeliverySixSigmaAudit(projectId);
    }

    /**
     * Layer 3 "Product" number: one эпик's own shipped-work quality only (quality gates + PR conflicts,
     * no onboarding findings, no runtime anomalies - those are process/platform signals, not product
     * defects). Reuses the exact per-эпик category counts ProjectTreeService already computes for the
     * dashboard tree, so the tree's per-epic sigma and this endpoint's product-layer sigma can never
     * silently diverge into two different formulas for "the same" number.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public SixSigmaAuditReport calculateFeatureSixSigmaAudit(UUID projectId, UUID featureId) {
        DefectOpportunityCount qgCounts = computeQualityGateCounts(null, featureId);
        DefectOpportunityCount prCounts = computePrConflictCounts(null, featureId);
        DefectOpportunityCount ciCounts = computeCodeIntegrityFindingCounts(projectId, featureId);
        long totalOpportunities = qgCounts.opportunities() + prCounts.opportunities() + ciCounts.opportunities();
        long totalDefects = qgCounts.defects() + prCounts.defects() + ciCounts.defects();
        boolean measured = totalOpportunities > 0;
        double dpmo = measured ? calculateDpmo(totalDefects, totalOpportunities) : 0.0;
        double sigmaLevel = measured ? calculateHonestSigmaLevel(totalDefects, totalOpportunities) : 0.0;
        double yieldRatePercent = measured
                ? Math.max(0.0, Math.min(100.0, ((double) Math.max(0L, totalOpportunities - totalDefects) / totalOpportunities) * 100.0))
                : 0.0;
        String qualityTier = measured ? getQualityTier(sigmaLevel) : "UNMEASURED";

        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("measured", measured);
        breakdown.put("prConflicts", Map.of("opportunities", prCounts.opportunities(), "defects", prCounts.defects(),
                "dpmo", calculateDpmo(prCounts.defects(), prCounts.opportunities())));
        breakdown.put("qualityGateChecks", Map.of("opportunities", qgCounts.opportunities(), "defects", qgCounts.defects(),
                "dpmo", calculateDpmo(qgCounts.defects(), qgCounts.opportunities())));
        breakdown.put("codeIntegrityFindings", Map.of("opportunities", ciCounts.opportunities(), "defects", ciCounts.defects(),
                "dpmo", calculateDpmo(ciCounts.defects(), ciCounts.opportunities())));

        String projectName = projectId != null
                ? projectRepository.findById(projectId).map(com.eneik.production.models.persistence.ProjectEntity::getName)
                        .orElse("PROJECT_" + projectId.toString().substring(0, 8))
                : "UNKNOWN_PROJECT";

        return new SixSigmaAuditReport(
                projectId, projectName, totalOpportunities, totalDefects,
                Math.round(dpmo * 100.0) / 100.0, Math.round(yieldRatePercent * 100.0) / 100.0,
                Math.round(sigmaLevel * 100.0) / 100.0, qualityTier,
                breakdown, Map.of(), Instant.now());
    }

    /**
     * Layer 3 "Product" number for a whole project: sums {@link #calculateFeatureSixSigmaAudit} across
     * every one of the project's non-dismissed features - real shipped-epic quality only, no process
     * waste (dismissed/duplicate epics never counted, per {@code findByProjectIdAndDismissedAtIsNull})
     * and no platform noise (onboarding findings, runtime anomalies) mixed in, unlike the Layer 2 number.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public SixSigmaAuditReport calculateProductLayerSixSigmaAudit(UUID projectId) {
        if (projectId == null) {
            projectId = getActiveProjectId();
        }
        if (projectId == null) {
            return new SixSigmaAuditReport(
                    null,
                    "NO_ACTIVE_PROJECT",
                    0, 0, 0.0, 0.0, 0.0,
                    "UNDETERMINED",
                    Map.of("status", "undetermined", "reason", "No active project exists to evaluate product quality"),
                    Map.of("shippedEpicCount", 0),
                    Instant.now()
            );
        }
        var features = featureRepository.findByProjectIdAndDismissedAtIsNull(projectId);
        long totalOpportunities = 0;
        long totalDefects = 0;
        long prOpp = 0, prDef = 0, qgOpp = 0, qgDef = 0;
        for (var feature : features) {
            DefectOpportunityCount qg = computeQualityGateCounts(null, feature.getId());
            DefectOpportunityCount pr = computePrConflictCounts(null, feature.getId());
            qgOpp += qg.opportunities(); qgDef += qg.defects();
            prOpp += pr.opportunities(); prDef += pr.defects();
        }
        // Code-integrity findings are NOT summed per-feature here like the two categories above - see
        // computeCodeIntegrityFindingCounts's own javadoc: "opportunities" for this category is per-RUN,
        // and a single audit run's diff can span multiple features, so summing the per-feature call across
        // this loop would double-count any run whose findings landed in more than one feature. Called once,
        // directly, with featureId=null - this naturally includes every attributed finding (regardless of
        // which feature) plus every unattributed one, each counted against its own run exactly once.
        DefectOpportunityCount ciCounts = computeCodeIntegrityFindingCounts(projectId, null);
        // 2026-08-21: the fourth category, and the only one observed on the running product rather than
        // read out of the factory's own records. See computeCapabilityObservationCounts.
        DefectOpportunityCount capCounts = computeCapabilityObservationCounts(projectId);
        totalOpportunities = qgOpp + prOpp + ciCounts.opportunities() + capCounts.opportunities();
        totalDefects = qgDef + prDef + ciCounts.defects() + capCounts.defects();
        boolean measured = totalOpportunities > 0;
        double dpmo = measured ? calculateDpmo(totalDefects, totalOpportunities) : 0.0;
        double sigmaLevel = measured ? calculateHonestSigmaLevel(totalDefects, totalOpportunities) : 0.0;
        double yieldRatePercent = measured
                ? Math.max(0.0, Math.min(100.0, ((double) Math.max(0L, totalOpportunities - totalDefects) / totalOpportunities) * 100.0))
                : 0.0;
        String qualityTier = measured ? getQualityTier(sigmaLevel) : "UNMEASURED";

        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("measured", measured);
        breakdown.put("prConflicts", Map.of("opportunities", prOpp, "defects", prDef, "dpmo", calculateDpmo(prDef, prOpp)));
        breakdown.put("qualityGateChecks", Map.of("opportunities", qgOpp, "defects", qgDef, "dpmo", calculateDpmo(qgDef, qgOpp)));
        breakdown.put("codeIntegrityFindings", Map.of("opportunities", ciCounts.opportunities(), "defects", ciCounts.defects(),
                "dpmo", calculateDpmo(ciCounts.defects(), ciCounts.opportunities())));
        breakdown.put("capabilityObservations", Map.of("opportunities", capCounts.opportunities(), "defects", capCounts.defects(),
                "dpmo", calculateDpmo(capCounts.defects(), capCounts.opportunities())));

        String projectName = projectId != null
                ? projectRepository.findById(projectId).map(com.eneik.production.models.persistence.ProjectEntity::getName)
                        .orElse("PROJECT_" + projectId.toString().substring(0, 8))
                : "UNKNOWN_PROJECT";

        return new SixSigmaAuditReport(
                projectId, projectName, totalOpportunities, totalDefects,
                Math.round(dpmo * 100.0) / 100.0, Math.round(yieldRatePercent * 100.0) / 100.0,
                Math.round(sigmaLevel * 100.0) / 100.0, qualityTier,
                breakdown, Map.of("shippedEpicCount", features.size()), Instant.now());
    }

    private SixSigmaAuditReport calculateSixSigmaAuditInternal(UUID projectId) {
        final UUID targetProjectId = projectId;

        // 1. Category A: PR Merge & Conflict Opportunities
        DefectOpportunityCount prCounts = computePrConflictCounts(targetProjectId, null);
        long conflictDefects = prCounts.defects();
        long prOpportunities = prCounts.opportunities();

        // 2. Category B: Quality Gate Checks
        DefectOpportunityCount qgCounts = computeQualityGateCounts(targetProjectId, null);
        long qgDefects = qgCounts.defects();
        long qgOpportunities = qgCounts.opportunities();

        // 3. Category C: Onboarding Audit Findings — honest denominator (Pass 4: removed synthetic defects * 5L inflation & fake 20L/5L floors)
        long onboardingDefects = targetProjectId != null
                ? onboardingAuditFindingRepository.countByProjectId(targetProjectId)
                : onboardingAuditFindingRepository.count();
        long onboardingOpportunities = onboardingDefects;

        // 4. Category D: TOC Sentinel Runtime Execution Anomalies — Pass 4: never inflate quality DPMO
        // denominator with 500k+ idle scheduler ticks (category error D002). Only actual anomalies count as
        // opportunities/defects here; idle node completions are reported separately in tocOperationalMetrics.
        var tocAnomalies = tocSentinelService.getRecentAnomalies();
        long tocDefects = tocAnomalies.size();
        long tocOpportunities = tocDefects;

        // Totals (no synthetic floor=100; 0 opportunities => UNMEASURED, never fake 6.0 Sigma)
        long totalOpportunities = prOpportunities + qgOpportunities + onboardingOpportunities + (targetProjectId == null ? tocOpportunities : 0L);
        long totalDefects = conflictDefects + qgDefects + onboardingDefects + (targetProjectId == null ? tocDefects : 0L);

        boolean measured = totalOpportunities > 0;
        double dpmo = measured ? ((double) totalDefects / totalOpportunities) * 1_000_000.0 : 0.0;
        double yieldRatePercent = measured
                ? Math.max(0.0, Math.min(100.0, ((double) Math.max(0L, totalOpportunities - totalDefects) / totalOpportunities) * 100.0))
                : 0.0;
        double sigmaLevel = measured ? calculateHonestSigmaLevel(totalDefects, totalOpportunities) : 0.0;
        String qualityTier = measured ? getQualityTier(sigmaLevel) : "UNMEASURED";

        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("measured", measured);
        breakdown.put("prConflicts", Map.of("opportunities", prOpportunities, "defects", conflictDefects, "dpmo", calculateDpmo(conflictDefects, prOpportunities)));
        breakdown.put("qualityGateChecks", Map.of("opportunities", qgOpportunities, "defects", qgDefects, "dpmo", calculateDpmo(qgDefects, qgOpportunities)));
        breakdown.put("onboardingFindings", Map.of("opportunities", onboardingOpportunities, "defects", onboardingDefects, "dpmo", calculateDpmo(onboardingDefects, onboardingOpportunities)));
        if (targetProjectId == null) {
            breakdown.put("runtimeAnomalies", Map.of("opportunities", tocOpportunities, "defects", tocDefects, "dpmo", calculateDpmo(tocDefects, tocOpportunities)));
        }

        Map<String, Object> tocMetrics = new LinkedHashMap<>();
        var status = tocSentinelService.getDbrStatus();
        tocMetrics.put("primaryConstraint", status.primaryConstraintNode());
        tocMetrics.put("constraintQueueLength", status.constraintQueueLength());
        tocMetrics.put("constraintUtilizationPercent", Math.round(status.constraintUtilization() * 1000.0) / 10.0);
        tocMetrics.put("ropeThrottlingActive", status.ropeThrottlingActive());
        tocMetrics.put("anomaliesCount", tocAnomalies.size());
        tocMetrics.put("completedNodeTicks", tocSentinelService.getCompletedCountAllNodes());
        if (targetProjectId != null) {
            tocMetrics.put("physicalKpis", computePhysicalKpis(targetProjectId));
        }

        String projectName = "FACTORY_WIDE_ALL_PROJECTS";
        if (targetProjectId != null) {
            projectName = projectRepository.findById(targetProjectId)
                    .map(com.eneik.production.models.persistence.ProjectEntity::getName)
                    .orElse("PROJECT_" + targetProjectId.toString().substring(0, 8));
        }

        SixSigmaAuditReport report = new SixSigmaAuditReport(
                targetProjectId,
                projectName,
                totalOpportunities,
                totalDefects,
                Math.round(dpmo * 100.0) / 100.0,
                Math.round(yieldRatePercent * 100.0) / 100.0,
                Math.round(sigmaLevel * 100.0) / 100.0,
                qualityTier,
                breakdown,
                tocMetrics,
                Instant.now()
        );

        log.info("[SIX-SIGMA-AUDIT] Audit Completed | Scope: {} | DPMO: {} | Yield: {}% | Sigma Level: {} (Tier: {}) | Defects: {}/{}",
                projectName, report.dpmo(), report.yieldRatePercent(), report.sigmaLevel(), report.qualityTier(), report.totalDefects(), report.totalOpportunities());

        return report;
    }

    /**
     * u₁/u₂ raw counts (Layer 1 of the unified Lean/TOC/Six Sigma system, 2026-08-01). Shared by both
     * the project-wide audit above and ProcessControlService's per-эпик u-chart - same computation,
     * narrower scope, never duplicated. Exactly one of projectId/featureId should be non-null: featureId
     * takes priority (эпик is the u-chart subgroup - within one project, never mixed across projects).
     */
    public record DefectOpportunityCount(long defects, long opportunities) {}

    /**
     * The one defect category whose witness is outside the factory.
     *
     * 2026-08-21: the Layer 3 "Product" number already separates itself correctly from Layer 2 - it counts
     * only non-dismissed features and deliberately excludes onboarding findings and runtime anomalies as
     * platform noise. What it could not do was draw a defect from the product actually running: all three
     * of its categories - quality gates, PR conflicts, code-integrity findings - are records THIS FACTORY
     * created about its own work, inspected at build time. That is Charter invariant 12 at the level of the
     * measure itself: the entity producing the result was the only source confirming it.
     *
     * A capability observation is one probe of one route the product's own OpenAPI contract DECLARES,
     * performed by the launcher against the running instance. Opportunity = one such probe; defect = the
     * declared capability did not answer. Added as a fourth category here rather than as a second DPMO
     * elsewhere, so "the product's sigma" stays one number computed in one place.
     */
    public DefectOpportunityCount computeCapabilityObservationCounts(UUID projectId) {
        if (projectId == null) {
            return new DefectOpportunityCount(0, 0);
        }
        long opportunities = 0;
        long defects = 0;
        for (var row : capabilityObservationRepository.findByProjectIdOrderByObservedAtDesc(projectId)) {
            // TRUTH_STATUS_TABLE (D012): Instrument failures (401/403 unauthenticated or connection failure)
            // are not product defects. Excluded from opportunities and defects, consistent with ProductCapabilityService.
            if (row.isInstrumentFailure()) {
                continue;
            }
            opportunities++;
            if (!row.isSatisfied()) {
                defects++;
            }
        }
        return new DefectOpportunityCount(defects, opportunities);
    }

    public DefectOpportunityCount computeQualityGateCounts(UUID projectId, UUID featureId) {
        List<TaskEntity> tasks;
        if (featureId != null) {
            tasks = taskRepository.findByFeatureId(featureId);
        } else if (projectId != null) {
            tasks = taskRepository.findByProjectIdAndQualityGateReportIsNotNull(projectId);
        } else {
            tasks = taskRepository.findByQualityGateReportIsNotNull();
        }

        long opportunities = 0;
        long defects = 0;
        for (TaskEntity task : tasks) {
            if (task == null || task.isBaselineArchived()) {
                continue;
            }
            JsonNode report = task.getQualityGateReport();
            if (report != null && report.has("checks") && report.get("checks").isArray()) {
                JsonNode checks = report.get("checks");
                for (JsonNode check : checks) {
                    opportunities++;
                    if (check.hasNonNull("passed") && !check.get("passed").asBoolean()) {
                        defects++;
                    }
                }
            }
        }
        return new DefectOpportunityCount(defects, opportunities);
    }

    /** One quality-gate check type's own Pareto contribution - checkName is GateResult.checkName() (see GateOrchestrator). */
    public record CtqEntry(String checkName, long defects, long opportunities, long undetermined) {
        public CtqEntry(String checkName, long defects, long opportunities) {
            this(checkName, defects, opportunities, 0);
        }
    }

    /**
     * Per-check-name breakdown of quality-gate data.
     *
     * Antigravity L2 Alignment:
     * - Scoped acquisition via repository finder instead of full table scan and in-memory filtering.
     * - 3-way status per Belnap (NUEL_BELNAP_03_TRUTH_STATUS_TABLE / D012): missing passed is undetermined.
     */
    public List<CtqEntry> computeCtqBreakdown(UUID projectId) {
        List<TaskEntity> tasks = projectId != null
                ? taskRepository.findByProjectIdAndQualityGateReportIsNotNull(projectId)
                : taskRepository.findByQualityGateReportIsNotNull();

        Map<String, long[]> counts = new LinkedHashMap<>(); // checkName -> [defects, opportunities, undetermined]
        for (TaskEntity task : tasks) {
            if (task == null || task.isBaselineArchived()) {
                continue;
            }
            JsonNode report = task.getQualityGateReport();
            if (report == null || !report.has("checks") || !report.get("checks").isArray()) {
                continue;
            }
            for (JsonNode check : report.get("checks")) {
                String checkName = check.path("name").asText("unknown_check");
                long[] entry = counts.computeIfAbsent(checkName, k -> new long[3]);
                entry[1]++; // opportunities
                if (!check.hasNonNull("passed")) {
                    entry[2]++; // undetermined
                } else if (!check.get("passed").asBoolean()) {
                    entry[0]++; // defects
                }
            }
        }

        return counts.entrySet().stream()
                .map(e -> new CtqEntry(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]))
                .sorted((a, b) -> Long.compare(b.defects(), a.defects()))
                .toList();
    }

    /**
     * Unified computation of quality-gate defect rate and DPMO for QualityGateController and audits.
     *
     * Antigravity L2 Alignment:
     * - Single Source of Truth: shared calculation eliminates divergence between controller and audit service.
     * - Belnap truth table (NUEL_BELNAP_03_TRUTH_STATUS_TABLE / D012): missing passed field is explicitly
     *   counted as undetermined without throwing NullPointerException or silently pretending success.
     * - Scoped acquisition: queries only tasks with qualityGateReport, supporting both global and project scope.
     */
    public Map<String, Object> computeQualityGateDefectRate(UUID projectId) {
        List<TaskEntity> tasks = projectId != null
                ? taskRepository.findByProjectIdAndQualityGateReportIsNotNull(projectId)
                : taskRepository.findByQualityGateReportIsNotNull();

        long totalAttempts = 0;
        long totalOpportunities = 0;
        long defects = 0;
        long passedChecks = 0;
        long undetermined = 0;

        for (TaskEntity task : tasks) {
            if (task == null || task.isBaselineArchived()) {
                continue;
            }
            JsonNode report = task.getQualityGateReport();
            if (report != null && report.has("checks") && report.get("checks").isArray()) {
                totalAttempts++;
                for (JsonNode check : report.get("checks")) {
                    totalOpportunities++;
                    if (!check.hasNonNull("passed")) {
                        undetermined++;
                    } else if (check.get("passed").asBoolean()) {
                        passedChecks++;
                    } else {
                        defects++;
                    }
                }
            }
        }

        double dpmo = totalOpportunities > 0
                ? (double) defects / totalOpportunities * 1_000_000.0
                : 0.0;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("totalAttempts", totalAttempts);
        result.put("totalOpportunities", totalOpportunities);
        result.put("defects", defects);
        result.put("passedChecks", passedChecks);
        result.put("undetermined", undetermined);
        result.put("dpmo", dpmo);
        return result;
    }

    /**
     * Computes PR merge and conflict counts with scoped repository queries (ELVIN_GOLDMAN_01_RELIABILITY_CHAIN / D010).
     * Eliminates full-table scans of pr_reviews and task_conflicts.
     */
    public DefectOpportunityCount computePrConflictCounts(UUID projectId, UUID featureId) {
        if (projectId == null && featureId == null) {
            long mergedPrs = prReviewRepository.countByMergedTrue();
            long conflictDefects = taskConflictRepository.count();
            return new DefectOpportunityCount(conflictDefects, mergedPrs + conflictDefects);
        }

        List<TaskEntity> scopedTasks = (featureId != null
                ? taskRepository.findByFeatureId(featureId)
                : taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId)).stream()
                .filter(t -> t != null && !t.isBaselineArchived())
                .toList();

        if (scopedTasks.isEmpty()) {
            return new DefectOpportunityCount(0, 0);
        }

        List<UUID> taskIds = scopedTasks.stream().map(TaskEntity::getId).toList();
        List<com.eneik.production.models.persistence.JulesSessionEntity> sessions = julesSessionRepository.findByTaskIdIn(taskIds);
        List<UUID> sessionIds = sessions.stream().map(com.eneik.production.models.persistence.JulesSessionEntity::getId).toList();

        long mergedPrs = sessionIds.isEmpty() ? 0L : prReviewRepository.findByJulesSessionIdInAndMergedTrue(sessionIds).size();
        long conflictDefects = taskConflictRepository.findByTaskIdIn(taskIds).size();

        return new DefectOpportunityCount(conflictDefects, mergedPrs + conflictDefects);
    }

    /**
     * The same counting, over evidence the caller has already read (2026-08-29, plan §4.25 once more).
     *
     * <p>ProcessControlService.recomputeForProject asks this question once per completed epic, and the two
     * reads it used to do inside depend on no epic at all - measured that day, 41 epics against 565 pr_review
     * rows, so one recompute materialised the same table tens of times over. The scope filter below is per
     * epic; the evidence is not.
     */
    public DefectOpportunityCount computePrConflictCounts(UUID projectId, UUID featureId,
            List<PrReviewEntity> allReviews, List<TaskConflictEntity> allConflicts) {
        List<PrReviewEntity> reviews = allReviews;
        List<TaskConflictEntity> conflicts = allConflicts;

        // Membership is decided by identity, not by dereference (2026-08-29, plan §4.26). `c.getTask()` is
        // a LAZY proxy and is never null: testing it for null tests that a REFERENCE is present, not that
        // its REFERENT exists, and reading any field other than getId() loads the row - which throws
        // EntityNotFoundException once that row is gone. Measured that day: the Kaizen 2-hour cycle died
        // here on every single run, against 92 conflict rows whose tasks no longer exist. This codebase
        // already writes the distinction down in AutoMergeService and GeminiObserverActionService
        // ("getId() is always safe, a real field needs a session") and honoured it in exactly those two
        // places. A conflict whose task is not in the scope's id set belongs to no scope - which is also
        // the right answer for a conflict whose task cannot be found at all.
        if (featureId != null) {
            Set<UUID> scopedTaskIds = idsOf(taskRepository.findByFeatureId(featureId));
            reviews = reviews.stream().filter(r -> scopedTaskIds.contains(taskIdOfReview(r))).toList();
            conflicts = conflicts.stream().filter(c -> c.getTask() != null && scopedTaskIds.contains(c.getTask().getId())).toList();
        } else if (projectId != null) {
            Set<UUID> scopedTaskIds = idsOf(taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId));
            reviews = reviews.stream().filter(r -> scopedTaskIds.contains(taskIdOfReview(r))).toList();
            conflicts = conflicts.stream().filter(c -> c.getTask() != null && scopedTaskIds.contains(c.getTask().getId())).toList();
        }

        long mergedPrs = reviews.stream().filter(r -> Boolean.TRUE.equals(r.getMerged())).count();
        long conflictDefects = conflicts.size();
        return new DefectOpportunityCount(conflictDefects, mergedPrs + conflictDefects);
    }

    private static Set<UUID> idsOf(List<TaskEntity> tasks) {
        return tasks.stream().map(TaskEntity::getId).collect(java.util.stream.Collectors.toSet());
    }

    /** The task a review belongs to, or null when the chain review -> session -> task is broken. */
    private UUID taskIdOfReview(PrReviewEntity review) {
        if (review.getJulesSessionId() == null) {
            return null;
        }
        return julesSessionRepository.findById(review.getJulesSessionId())
                .map(com.eneik.production.models.persistence.JulesSessionEntity::getTaskId)
                .orElse(null);
    }

    /**
     * Code-integrity defect category (2026-08-05): stub code / architectural layer violations found by
     * the methodological falsification audit ({@link com.eneik.production.services.FalsificationCycleService
     * #applyAuditViolations}), attributed to the real feature a finding's cited PR belongs to. Unlike
     * {@link #computeQualityGateCounts} / {@link #computePrConflictCounts} above - both inherently
     * per-task/per-feature quantities with no cross-feature overlap - "opportunities" here is a PER-RUN
     * quantity (one audit invocation checks every active role charter at once, not per feature). Summed
     * once per DISTINCT falsification run referenced by these findings, never once per finding, so a run
     * whose findings landed in two different roles/features never has its own roles-checked count counted
     * twice. Callers must NOT sum this method's per-feature result across a feature loop to get a
     * project-wide total (that would double-count any run spanning multiple features) - call with
     * featureId=null directly instead, as {@link #calculateProductLayerSixSigmaAudit} does.
     */
    public DefectOpportunityCount computeCodeIntegrityFindingCounts(UUID projectId, UUID featureId) {
        List<com.eneik.production.models.persistence.CodeIntegrityFindingEntity> findings = featureId != null
                ? codeIntegrityFindingRepository.findByFeatureId(featureId)
                : (projectId != null ? codeIntegrityFindingRepository.findByProjectId(projectId) : List.of());
        long defects = findings.size();
        Set<UUID> runIds = findings.stream()
                .map(com.eneik.production.models.persistence.CodeIntegrityFindingEntity::getFalsificationRunId)
                .collect(java.util.stream.Collectors.toSet());
        long opportunities = falsificationRunRepository.findAllById(runIds).stream()
                .mapToLong(com.eneik.production.models.persistence.FalsificationRunEntity::getRolesCheckedCount)
                .sum();
        return new DefectOpportunityCount(defects, opportunities);
    }

    /** One role's ems_defect_weight trend within a single project's own history - see detectRoleDefectWeightDrift. */
    public record RoleQualityDrift(String roleTag, double historicalAverage, double recentAverage,
                                    int historicalSampleSize, int recentSampleSize) {
    }

    private static final int DRIFT_MIN_SAMPLES_PER_SIDE = 3;
    // Recent-half average must be at least 50% higher than the earlier-half average to count as a real
    // trend, not sampling noise - deliberately a ratio, not an absolute delta, since defectWeight's own
    // scale (TechnicalLeadCompiler.defectWeight) already varies by role/cynefin.
    private static final double DRIFT_RATIO_THRESHOLD = 1.5;

    // 2026-08-08 (ML-update patch, Phase 6 / lever P1_ROLE_DRIFT_EWMA): standard Six Sigma EWMA control-
    // chart parameters - lambda=0.2 (smoothing weight on the newest sample) and L=3 (3-sigma control limit),
    // both textbook defaults, not tuned for this project specifically. Sellars' "myth of the given"
    // (BARCAN-TAG-09 philosopher 5): the raw ems_defect_weight numbers don't self-interpret - a control
    // limit is a constructed inferential frame, documented explicitly here rather than treated as objectively
    // self-evident, same as the ratio threshold above.
    private static final double EWMA_LAMBDA = 0.2;
    private static final double EWMA_L_FACTOR = 3.0;

    /**
     * 2026-08-07 (Kaizen/DMAIC Control-phase wiring): ems_defect_weight has been computed per-task at
     * compile time (TechnicalLeadCompiler.criticalityScore) and persisted into every task's own payload
     * since the EMS metadata framework was built - but the persisted field itself was never read back
     * anywhere (confirmed live audit, 2026-08-07): real effort spent computing and storing a genuine
     * quality signal, then never actually looked at again. This is the "Measure" half of DMAIC without a
     * "Control" half - a control chart nobody reads. Splits each role's own DONE/failed task history for
     * one project into an older and a newer half (both already ordered by createdAt) and flags a role whose
     * recent average is meaningfully higher than its own earlier average - a leading indicator that
     * something about how that role is being executed has gotten worse, not a one-off failure. Deliberately
     * scoped to ONE project's own history, not cross-project: a role's inherent difficulty varies by domain,
     * comparing against ITS OWN past is the only fair baseline.
     */
    public List<RoleQualityDrift> detectRoleDefectWeightDrift(UUID projectId) {
        List<TaskEntity> terminalTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId).stream()
                .filter(t -> t != null && !t.isBaselineArchived())
                .filter(t -> t.getStatus() == com.eneik.production.models.persistence.TaskStatus.done
                        || t.getStatus() == com.eneik.production.models.persistence.TaskStatus.failed)
                .filter(t -> t.getRole() != null && t.getPayload() != null)
                .toList();

        Map<String, List<Double>> weightsByRoleNewestFirst = new LinkedHashMap<>();
        for (TaskEntity task : terminalTasks) {
            JsonNode weightNode = task.getPayload().path("ems_defect_weight");
            if (!weightNode.isNumber()) {
                continue;
            }
            weightsByRoleNewestFirst.computeIfAbsent(task.getRole().getTag(), k -> new ArrayList<>()).add(weightNode.asDouble());
        }

        boolean useEwma = leverPromotionService.currentStage(P1_ROLE_DRIFT_EWMA).atLeast(LeverStage.SOFT_GATE);

        List<RoleQualityDrift> drifts = new ArrayList<>();
        for (Map.Entry<String, List<Double>> entry : weightsByRoleNewestFirst.entrySet()) {
            List<Double> weightsNewestFirst = entry.getValue();
            if (weightsNewestFirst.size() < DRIFT_MIN_SAMPLES_PER_SIDE * 2) {
                continue;
            }
            int half = weightsNewestFirst.size() / 2;
            List<Double> recent = weightsNewestFirst.subList(0, half);
            List<Double> historical = weightsNewestFirst.subList(half, weightsNewestFirst.size());
            double recentAvg = recent.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double historicalAvg = historical.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            boolean incumbentFlag = historicalAvg > 0.0 && recentAvg >= historicalAvg * DRIFT_RATIO_THRESHOLD;

            boolean candidateFlag = ewmaExceedsUpperControlLimit(historical, recent);
            String subjectId = projectId + ":" + entry.getKey();
            LeverAgreement agreement = incumbentFlag == candidateFlag ? LeverAgreement.TRUE : LeverAgreement.FALSE;
            leverPromotionService.recordObservation(P1_ROLE_DRIFT_EWMA, subjectId,
                    incumbentFlag ? "drift" : "no_drift", candidateFlag ? "drift" : "no_drift",
                    agreement, incumbentFlag ? "ratio_flagged_drift" : "ratio_flagged_no_drift");

            boolean effectiveFlag = useEwma ? candidateFlag : incumbentFlag;
            if (effectiveFlag) {
                drifts.add(new RoleQualityDrift(entry.getKey(), historicalAvg, recentAvg, historical.size(), recent.size()));
            }
        }
        return drifts;
    }

    /**
     * EWMA control-chart candidate (see EWMA_LAMBDA/EWMA_L_FACTOR above). Uses the historical half as the
     * reference distribution (center = its mean, sigma = its own std dev) and walks the recent half in
     * chronological order (oldest first - both input lists are newest-first, so iterated in reverse) to
     * build the smoothed statistic; flags only an UPPER breach, since a defect-weight DECREASE is not the
     * failure mode this control chart exists to catch. Uses the asymptotic (steady-state) control limit -
     * a standard, well-established simplification, not a per-sample time-varying limit - since this
     * project's sample sizes are small enough that the two are practically indistinguishable.
     */
    private boolean ewmaExceedsUpperControlLimit(List<Double> historicalNewestFirst, List<Double> recentNewestFirst) {
        double mean = historicalNewestFirst.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double variance = historicalNewestFirst.stream()
                .mapToDouble(v -> Math.pow(v - mean, 2))
                .average().orElse(0.0);
        double sigma = Math.sqrt(variance);
        if (sigma <= 0.0) {
            return false; // no dispersion in the reference distribution - a control limit is not meaningful
        }
        double upperControlLimit = mean + EWMA_L_FACTOR * sigma * Math.sqrt(EWMA_LAMBDA / (2 - EWMA_LAMBDA));

        double z = mean;
        List<Double> recentOldestFirst = new ArrayList<>(recentNewestFirst);
        java.util.Collections.reverse(recentOldestFirst);
        for (double x : recentOldestFirst) {
            z = EWMA_LAMBDA * x + (1 - EWMA_LAMBDA) * z;
        }
        return z > upperControlLimit;
    }

    /**
     * Pass 4: The 3 physical KPIs that govern SPC line-stop control and OperationalTruth.
     * Excludes archived {@code pre-redesign} baseline cohorts so post-redesign performance is measured cleanly.
     */
    public record PhysicalKpis(
            UUID projectId,
            double fpy,
            double fpyPercent,
            long firstPassSuccessCount,
            long terminalSampleSize,
            boolean fpyMeasured,
            double tokensPerMergedTask,
            long totalBillableTokens,
            long totalCachedTokens,
            long mergedTasksCount,
            boolean tokensMeasured,
            double postMergeRefutationRate,
            double postMergeRefutationPercent,
            long refutedMergedCount,
            boolean refutationMeasured,
            long archivedBaselineTasksExcluded
    ) {}

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public PhysicalKpis computePhysicalKpis(UUID projectId) {
        if (projectId == null) {
            projectId = getActiveProjectId();
        }
        if (projectId == null) {
            return new PhysicalKpis(null, 0.0, 0.0, 0L, 0L, false,
                    0.0, 0L, 0L, 0L, false,
                    0.0, 0.0, 0L, false, 0L);
        }
        List<TaskEntity> allProjectTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId);
        if (allProjectTasks == null) {
            allProjectTasks = List.of();
        }
        long archivedExcluded = allProjectTasks.stream().filter(t -> t != null && t.isBaselineArchived()).count();
        List<TaskEntity> liveTasks = allProjectTasks.stream()
                .filter(t -> t != null && !t.isBaselineArchived())
                .toList();
        return computePhysicalKpisFromEntities(projectId, liveTasks, archivedExcluded);
    }

    public PhysicalKpis computePhysicalKpisFromEntities(UUID projectId,
                                                        List<TaskEntity> liveTasks,
                                                        long archivedExcluded) {
        if (liveTasks == null || liveTasks.isEmpty()) {
            return new PhysicalKpis(projectId, 0.0, 0.0, 0L, 0L, false,
                    0.0, 0L, 0L, 0L, false,
                    0.0, 0.0, 0L, false, archivedExcluded);
        }
        List<UUID> liveTaskIds = liveTasks.stream().map(TaskEntity::getId).filter(Objects::nonNull).toList();
        List<com.eneik.production.models.persistence.JulesSessionEntity> sessions = liveTaskIds.isEmpty()
                ? List.of()
                : julesSessionRepository.findByTaskIdIn(liveTaskIds);
        if (sessions == null) {
            sessions = List.of();
        }
        List<UUID> sessionIds = sessions.stream()
                .map(com.eneik.production.models.persistence.JulesSessionEntity::getId)
                .filter(Objects::nonNull)
                .toList();
        List<PrReviewEntity> mergedReviews = sessionIds.isEmpty()
                ? List.of()
                : prReviewRepository.findByJulesSessionIdInAndMergedTrue(sessionIds);
        if (mergedReviews == null) {
            mergedReviews = List.of();
        }
        return computePhysicalKpisFromData(projectId, liveTasks, sessions, mergedReviews, archivedExcluded);
    }

    public static PhysicalKpis computePhysicalKpisFromData(
            UUID projectId,
            List<TaskEntity> liveTasks,
            List<com.eneik.production.models.persistence.JulesSessionEntity> sessions,
            List<PrReviewEntity> reviews,
            long archivedExcluded) {
        if (liveTasks == null || liveTasks.isEmpty()) {
            return new PhysicalKpis(projectId, 0.0, 0.0, 0L, 0L, false,
                    0.0, 0L, 0L, 0L, false,
                    0.0, 0.0, 0L, false, archivedExcluded);
        }
        List<com.eneik.production.models.persistence.JulesSessionEntity> safeSessions = sessions == null ? List.of() : sessions;
        List<PrReviewEntity> safeReviews = reviews == null ? List.of() : reviews;

        Map<UUID, UUID> taskBySessionId = new HashMap<>();
        Map<UUID, Long> failedSessionsByTask = new HashMap<>();
        long totalBillableTokens = 0L;
        long totalCachedTokens = 0L;
        for (var s : safeSessions) {
            if (s == null) continue;
            if (s.getId() != null && s.getTaskId() != null) {
                taskBySessionId.put(s.getId(), s.getTaskId());
            }
            if (s.getTaskId() != null && "failed".equalsIgnoreCase(s.getStatus())) {
                failedSessionsByTask.merge(s.getTaskId(), 1L, Long::sum);
            }
            int prompt = s.getPromptTokens() != null ? Math.max(0, s.getPromptTokens()) : 0;
            int completion = s.getCompletionTokens() != null ? Math.max(0, s.getCompletionTokens()) : 0;
            int cached = s.getCachedTokens() != null ? Math.max(0, s.getCachedTokens()) : 0;
            totalBillableTokens += (long) prompt + completion;
            totalCachedTokens += cached;
        }

        Set<UUID> mergedTaskIds = new LinkedHashSet<>();
        for (PrReviewEntity r : safeReviews) {
            if (r != null && Boolean.TRUE.equals(r.getMerged()) && r.getJulesSessionId() != null) {
                UUID tid = taskBySessionId.get(r.getJulesSessionId());
                if (tid != null) {
                    mergedTaskIds.add(tid);
                }
            }
        }

        long terminalCount = 0L;
        long firstPassSuccess = 0L;
        long doneCount = 0L;
        long refutedMerged = 0L;
        for (TaskEntity task : liveTasks) {
            if (task == null) continue;
            var st = task.getStatus();
            boolean isDone = st == com.eneik.production.models.persistence.TaskStatus.done
                    || st == com.eneik.production.models.persistence.TaskStatus.spike_completed;
            boolean isFailed = st == com.eneik.production.models.persistence.TaskStatus.failed;
            if (isDone || isFailed) {
                terminalCount++;
            }
            if (isDone) {
                doneCount++;
                boolean firstAttempt = task.getRetryCount() == 0
                        && failedSessionsByTask.getOrDefault(task.getId(), 0L) == 0L
                        && !task.deliveryRefuted();
                if (firstAttempt) {
                    firstPassSuccess++;
                }
            }
            boolean isMergedOrDelivered = (task.getId() != null && mergedTaskIds.contains(task.getId())) || isDone;
            if (isMergedOrDelivered && task.deliveryRefuted()) {
                refutedMerged++;
            }
        }

        long effectiveMergedCount = !mergedTaskIds.isEmpty() ? mergedTaskIds.size() : doneCount;

        boolean fpyMeasured = terminalCount > 0;
        double fpy = fpyMeasured ? (double) firstPassSuccess / terminalCount : 0.0;
        double fpyPercent = Math.round(fpy * 10000.0) / 100.0;

        boolean tokensMeasured = effectiveMergedCount > 0 && totalBillableTokens > 0;
        double tokensPerMerged = tokensMeasured
                ? Math.round(((double) totalBillableTokens / effectiveMergedCount) * 100.0) / 100.0
                : 0.0;

        boolean refutationMeasured = effectiveMergedCount > 0;
        double refutationRate = refutationMeasured
                ? Math.min(1.0, (double) refutedMerged / effectiveMergedCount)
                : 0.0;
        double refutationPercent = Math.round(refutationRate * 10000.0) / 100.0;

        return new PhysicalKpis(
                projectId,
                Math.round(fpy * 10000.0) / 10000.0,
                fpyPercent,
                firstPassSuccess,
                terminalCount,
                fpyMeasured,
                tokensPerMerged,
                totalBillableTokens,
                totalCachedTokens,
                effectiveMergedCount,
                tokensMeasured,
                Math.round(refutationRate * 10000.0) / 10000.0,
                refutationPercent,
                refutedMerged,
                refutationMeasured,
                archivedExcluded
        );
    }

    // Public static (2026-08-02): reused as-is by ProjectTreeService for per-feature DPMO - same
    // formula, not duplicated.
    public static double calculateDpmo(long defects, long opportunities) {
        if (opportunities <= 0) return 0.0;
        return Math.round((((double) defects / opportunities) * 1_000_000.0) * 100.0) / 100.0;
    }

    /**
     * Pass 4 honest Sigma calculation:
     * <ul>
     *   <li>0 opportunities => {@code 0.0} (UNMEASURED, never fake 6.0 Sigma).</li>
     *   <li>0 observed defects on a finite sample {@code N < 294,118} => Jeffreys half-defect upper bound
     *       {@code (0.5 / N) * 1_000_000}, preventing 10 clean checks from claiming World-Class 6.0 Sigma.</li>
     *   <li>Positive defects => standard DPMO-to-Z conversion with 1.5 sigma shift.</li>
     * </ul>
     */
    public static double calculateHonestSigmaLevel(long defects, long opportunities) {
        if (opportunities <= 0) {
            return 0.0;
        }
        if (defects <= 0) {
            if (opportunities >= 294_118L) {
                return 6.0;
            }
            double upperBoundDpmo = (0.5 / opportunities) * 1_000_000.0;
            return calculateSigmaLevel(upperBoundDpmo);
        }
        return calculateSigmaLevel(calculateDpmo(defects, opportunities));
    }

    /**
     * Converts DPMO to 6 Sigma scale (with standard 1.5 sigma process shift).
     */
    public static double calculateSigmaLevel(double dpmo) {
        if (dpmo <= 3.4) return 6.0;
        if (dpmo <= 233) return 5.0 + (1.0 - (dpmo - 3.4) / (233 - 3.4));
        if (dpmo <= 6210) return 4.0 + (1.0 - (dpmo - 233) / (6210 - 233));
        if (dpmo <= 66807) return 3.0 + (1.0 - (dpmo - 6210) / (66807 - 6210));
        if (dpmo <= 308537) return 2.0 + (1.0 - (dpmo - 66807) / (308537 - 66807));
        if (dpmo <= 691462) return 1.0 + (1.0 - (dpmo - 308537) / (691462 - 308537));
        return Math.max(0.0, 1.0 - (dpmo - 691462) / 308538.0);
    }

    private String getQualityTier(double sigmaLevel) {
        if (sigmaLevel >= 6.0) return "WORLD_CLASS_SIX_SIGMA";
        if (sigmaLevel >= 5.0) return "EXCELLENT_FIVE_SIGMA";
        if (sigmaLevel >= 4.0) return "GOOD_FOUR_SIGMA";
        if (sigmaLevel >= 3.0) return "AVERAGE_THREE_SIGMA";
        if (sigmaLevel >= 2.0) return "NEEDS_IMPROVEMENT_TWO_SIGMA";
        return "CRITICAL_DEFECT_RATE";
    }
}
