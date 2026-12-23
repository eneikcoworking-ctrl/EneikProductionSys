package com.eneik.production.kaizen.service;

import com.eneik.production.kaizen.model.DefectJournalEntity;
import com.eneik.production.kaizen.model.KaizenExperienceCapsuleEntity;
import com.eneik.production.kaizen.model.KaizenPolicyAdjustmentEntity;
import com.eneik.production.kaizen.model.KaizenProposal;
import com.eneik.production.kaizen.model.KaizenProposalEntity;
import com.eneik.production.kaizen.repository.KaizenExperienceCapsuleRepository;
import com.eneik.production.kaizen.repository.KaizenPolicyAdjustmentRepository;
import com.eneik.production.kaizen.repository.KaizenProposalRepository;
import com.eneik.production.models.persistence.EvidenceNodeEntity;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.PrReviewEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.repositories.EvidenceNodeRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.audit.SixSigmaAuditService;
import com.eneik.production.services.lever.LeverAgreement;
import com.eneik.production.services.lever.LeverPromotionService;
import com.eneik.production.services.lever.LeverStage;
import com.eneik.production.services.toc.ConstraintIdentificationService;
import com.eneik.production.toc.service.TocSentinelService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Kaizen Service - 2-Hour Window Aggregated Micro-Improvement Engine.
 * High-frequency telemetry (anomalies, stalls, DPMO spikes) is recorded silently into the under-the-hood
 * Defect Journal database table. Once every 2 hours, defects are mathematically aggregated, de-duplicated,
 * and presented as human-understandable, action-oriented micro-improvements on the user interface without spam.
 *
 * 2026-08-05: proposals moved off an in-memory ConcurrentHashMap onto {@link KaizenProposalRepository} - the
 * map was wiped on every backend restart (confirmed live: ~10 restarts in one night erased every
 * accumulated proposal with no trace beyond a log line). The public API (KaizenController,
 * ProjectTreeService) still works with the plain {@link KaizenProposal} domain object; conversion to/from
 * {@link KaizenProposalEntity} happens only inside this class.
 */
@Service
public class KaizenService {

    private static final Logger log = LoggerFactory.getLogger(KaizenService.class);

    private final TocSentinelService tocSentinelService;
    private final SixSigmaAuditService sixSigmaAuditService;
    private final TaskRepository taskRepository;
    private final DefectJournalService defectJournalService;
    private final ConstraintIdentificationService constraintIdentificationService;
    private final KaizenProposalRepository kaizenProposalRepository;
    private final EvidenceNodeRepository evidenceNodeRepository;
    private final LeverPromotionService leverPromotionService;
    private final com.eneik.production.repositories.WishlistRepository wishlistRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private KaizenPolicyAdjustmentRepository policyAdjustmentRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private KaizenExperienceCapsuleRepository experienceCapsuleRepository;

    public static final String F1_KAIZEN_CTQ_TARGETING = "F1_KAIZEN_CTQ_TARGETING";
    public static final int DEFAULT_CONFIRMATION_TASKS = 3;
    public static final long MAX_WIP_BUFFER_CAP = 3L;
    public static final int MAX_INJECTED_CAPSULES = 2;
    public static final int MAX_INJECTED_CAPSULE_TOKENS = 180;
    public static final int MAX_ACTIVE_CAPSULES_PER_BUCKET = 2;
    private static final double PARETO_EPSILON = 1e-6;

    public record CapsulePromptBundle(
            List<UUID> capsuleIds,
            String formattedBlock,
            int estimatedTokens
    ) {
        public static CapsulePromptBundle empty() {
            return new CapsulePromptBundle(List.of(), "", 0);
        }
    }

    public record ParetoEvaluationSummary(
            int evaluatedCount,
            int confirmedCount,
            int revertedCount,
            int pendingCount
    ) {}

    public void setPolicyAdjustmentRepository(KaizenPolicyAdjustmentRepository policyAdjustmentRepository) {
        this.policyAdjustmentRepository = policyAdjustmentRepository;
    }

    public void setExperienceCapsuleRepository(KaizenExperienceCapsuleRepository experienceCapsuleRepository) {
        this.experienceCapsuleRepository = experienceCapsuleRepository;
    }

    public List<KaizenPolicyAdjustmentEntity> getPolicyAdjustments(UUID projectId) {
        if (policyAdjustmentRepository == null) {
            return List.of();
        }
        return projectId != null
                ? policyAdjustmentRepository.findByProjectIdAndStatusOrderByAppliedAtDesc(
                        projectId, KaizenPolicyAdjustmentEntity.STATUS_ACTIVE)
                : policyAdjustmentRepository.findAll();
    }

    public Optional<String> activePolicyValue(UUID projectId, String ruleKey) {
        if (policyAdjustmentRepository == null || ruleKey == null || ruleKey.isBlank()) {
            return Optional.empty();
        }
        List<String> effectiveStatuses = List.of(
                KaizenPolicyAdjustmentEntity.STATUS_ACTIVE,
                KaizenPolicyAdjustmentEntity.STATUS_STANDARDIZED);
        Optional<KaizenPolicyAdjustmentEntity> scoped = projectId != null
                ? policyAdjustmentRepository.findFirstByProjectIdAndRuleKeyAndStatusInOrderByAppliedAtDesc(
                        projectId, ruleKey, effectiveStatuses)
                : Optional.empty();
        if (scoped != null && scoped.isPresent()) {
            return Optional.ofNullable(scoped.get().getAppliedValue());
        }
        Optional<KaizenPolicyAdjustmentEntity> global = policyAdjustmentRepository
                .findFirstByRuleKeyAndStatusInOrderByAppliedAtDesc(ruleKey, effectiveStatuses);
        return global != null ? global.map(KaizenPolicyAdjustmentEntity::getAppliedValue) : Optional.empty();
    }

    public KaizenService(TocSentinelService tocSentinelService,
                          SixSigmaAuditService sixSigmaAuditService,
                          TaskRepository taskRepository,
                          DefectJournalService defectJournalService,
                          ConstraintIdentificationService constraintIdentificationService,
                          KaizenProposalRepository kaizenProposalRepository,
                          EvidenceNodeRepository evidenceNodeRepository,
                          LeverPromotionService leverPromotionService,
                          com.eneik.production.repositories.WishlistRepository wishlistRepository) {
        this.tocSentinelService = tocSentinelService;
        this.sixSigmaAuditService = sixSigmaAuditService;
        this.taskRepository = taskRepository;
        this.defectJournalService = defectJournalService;
        this.constraintIdentificationService = constraintIdentificationService;
        this.kaizenProposalRepository = kaizenProposalRepository;
        this.evidenceNodeRepository = evidenceNodeRepository;
        this.leverPromotionService = leverPromotionService;
        this.wishlistRepository = wishlistRepository;
        log.info("[KAIZEN-INIT] 2-Hour Aggregated Kaizen Micro-Improvement Service initialized.");
    }

    // ---- Persistence helpers (replace the old ConcurrentHashMap's role) ----

    private List<KaizenProposal> allProposals() {
        List<KaizenProposalEntity> list = null;
        try {
            list = kaizenProposalRepository.findAllByOrderByCreatedAtDesc();
        } catch (Exception ignored) {
        }
        if (list == null || list.isEmpty()) {
            list = kaizenProposalRepository.findAll();
        }
        return list.stream().map(KaizenProposalEntity::toDomain).toList();
    }

    /**
     * 2026-08-20: identity moved from the read side to the write side.
     *
     * Measured the same day: 347 rows carrying **10** distinct (category, target_component) pairs.
     * {@link #getDeduplicatedProposals} already keyed on exactly that pair, so the operator's view was
     * correct while the table was not - every cycle inserted another row for a condition already open,
     * and those rows are part of the store growth this factory keeps rediscovering. Charter invariant 4,
     * idempotency, belongs at the write: a recurring finding revises its row rather than adding one.
     *
     * The count is not bookkeeping. It is what makes an applied improvement **refutable**: after a
     * micro-step is applied, a counter that keeps rising says the improvement did not hold, and today
     * that cannot be known because a recurrence is indistinguishable from a new problem. A non-refutable
     * improvement is not an improvement. It is also what SDCA needs to prove a gain was held.
     *
     * A proposal that has already left PROPOSED is never revived by a recurrence - APPLIED and
     * STANDARDIZED are conclusions about a specific act, and a new occurrence after them is genuinely
     * new information that deserves its own row.
     */
    /**
     * Returns the id that is actually in the database after this write, which is not always the id the
     * caller handed in.
     *
     * 2026-08-23 (F2): on recurrence this method persists the SIBLING and leaves `incoming` unwritten,
     * while the caller went on to write an evidence node against `incoming.getId()` - a foreign key onto a
     * row that was never created. Measured live on test-fiftieth: three violations of
     * FK_EVIDENCE_NODES_KAIZEN_PROPOSAL in two hours, every one of them a `kz-systemic-` proposal. The
     * consequence inverts the evidence algebra: the finding that recurs most often is the one left with no
     * evidence at all, because only recurrences take this path. An identifier must designate the same
     * object in every context it is used in, and after deduplication the caller's id designates nothing.
     */
    private String saveProposal(KaizenProposal p) {
        KaizenProposalEntity incoming = KaizenProposalEntity.fromDomain(p);
        // 2026-08-20, caught by testScanAndApplyPdcaCycle before this ever ran live: saveProposal is the
        // write path for BOTH a new finding and every subsequent state change of an existing one
        // (applyMicroStep, evaluateAndStandardize). Treating an update as a possible recurrence made it
        // hijack a sibling row and leave the proposal under test unchanged. Recurrence is a question only
        // about a row that does not exist yet.
        if (kaizenProposalRepository.existsById(incoming.getId())) {
            kaizenProposalRepository.save(incoming);
            return incoming.getId();
        }
        KaizenProposalEntity existing = findOpenSibling(incoming);
        if (existing == null) {
            incoming.setRecurrenceCount(1);
            incoming.setLastSeenAt(java.time.Instant.now());
            kaizenProposalRepository.save(incoming);
            return incoming.getId();
        }
        existing.setRecurrenceCount(existing.getRecurrenceCount() + 1);
        existing.setLastSeenAt(java.time.Instant.now());
        // Keep the newest description - the condition is the same, its evidence may have moved on.
        existing.setActionDescription(incoming.getActionDescription());
        existing.setBaselineMetric(incoming.getBaselineMetric());
        kaizenProposalRepository.save(existing);
        log.info("Kaizen: recurrence {} of '{}' ({} / {}) - revised in place, not duplicated",
                existing.getRecurrenceCount(), existing.getTitle(), existing.getCategory(),
                existing.getTargetComponent());
        return existing.getId();
    }

    /** The one already-open proposal this finding is a recurrence OF, or null if it is genuinely new. */
    private KaizenProposalEntity findOpenSibling(KaizenProposalEntity incoming) {
        try {
            java.util.Optional<KaizenProposalEntity> sibling;
            if (incoming.getProjectId() != null) {
                sibling = kaizenProposalRepository.findFirstByStatusAndCategoryAndTargetComponentAndProjectId(
                        "PROPOSED", incoming.getCategory(), incoming.getTargetComponent(), incoming.getProjectId());
            } else {
                sibling = kaizenProposalRepository.findFirstByStatusAndCategoryAndTargetComponentAndProjectIdIsNull(
                        "PROPOSED", incoming.getCategory(), incoming.getTargetComponent());
            }
            if (sibling != null && sibling.isPresent() && !Objects.equals(sibling.get().getId(), incoming.getId())) {
                return sibling.get();
            }
        } catch (Exception ignored) {
        }
        // Fallback for mockito or memory-backed test doubles
        List<KaizenProposalEntity> pool = null;
        if (incoming.getProjectId() != null) {
            try {
                pool = kaizenProposalRepository.findByProjectId(incoming.getProjectId());
            } catch (Exception ignored) {
            }
        }
        if (pool == null || pool.isEmpty()) {
            pool = kaizenProposalRepository.findAll();
        }
        return pool.stream()
                .filter(e -> !Objects.equals(e.getId(), incoming.getId()))
                .filter(e -> "PROPOSED".equals(e.getStatus()))
                .filter(e -> Objects.equals(e.getCategory(), incoming.getCategory()))
                .filter(e -> Objects.equals(e.getTargetComponent(), incoming.getTargetComponent()))
                .filter(e -> Objects.equals(e.getProjectId(), incoming.getProjectId()))
                .findFirst()
                .orElse(null);
    }

    private Optional<KaizenProposal> findProposal(String id) {
        return kaizenProposalRepository.findById(id).map(KaizenProposalEntity::toDomain);
    }

    private void deleteMatching(KaizenProposal.KaizenCategory category, String targetComponent, String excludeId) {
        deleteMatching(category, targetComponent, excludeId, null);
    }

    private void deleteMatching(KaizenProposal.KaizenCategory category, String targetComponent, String excludeId, UUID projectId) {
        List<KaizenProposalEntity> pool = null;
        if (projectId != null) {
            try {
                pool = kaizenProposalRepository.findByProjectId(projectId);
            } catch (Exception ignored) {
            }
        }
        if (pool == null || pool.isEmpty()) {
            pool = kaizenProposalRepository.findAll();
        }
        pool.stream()
                .filter(e -> category.name().equals(e.getCategory())
                        && Objects.equals(e.getTargetComponent(), targetComponent)
                        && !Objects.equals(e.getId(), excludeId)
                        && Objects.equals(e.getProjectId(), projectId)
                        && "PROPOSED".equals(e.getStatus()))
                .forEach(e -> kaizenProposalRepository.deleteById(e.getId()));
    }

    /**
     * Additive write to the shared evidence graph feeding EvidenceCoherenceService (Thagard/ECHO) - never
     * replaces the KaizenProposal write it accompanies. Polarity for SYSTEMIC_DEFECT/KNOWN_PATTERN_VIOLATION
     * is always NEGATIVE_FINDING regardless of status - these categories never go through automatic
     * applyMicroStep/evaluateAndStandardize (review-only, expectedGainPercent=0), so a status-based rule
     * would leave them permanently NEUTRAL even though they represent a confirmed problem by definition.
     * Other categories are asserted as evidence only once evaluateAndStandardize resolves them
     * (STANDARDIZED -> POSITIVE_CONFIRMATION, REVERTED -> NEGATIVE_FINDING) - a still-PROPOSED/APPLIED
     * micro-tuning proposal is speculative, not yet real evidence.
     */
    private void writeEvidenceNode(String persistedProposalId, KaizenProposal p,
                                   EvidenceNodeEntity.Polarity polarity) {
        writeEvidenceNode(persistedProposalId, p, polarity, null);
    }

    /**
     * When {@code geminiFindingId} is present the node is typed by PROVENANCE rather than by the channel
     * that stored the finding: the evidence is that an agent asserted something, and the Kaizen proposal is
     * the uptake of that assertion, not independent support for it.
     *
     * evidence_nodes enforces exactly one source (chk_evidence_nodes_exactly_one_source, re-added in V82),
     * so this is a choice, not an addition - and provenance is the truthful side of it. Charter invariant 12
     * requires independent verification rather than self-attestation, and the evidence algebra puts agent
     * prose at strength 1, "intent or claim, not delivery". While her assertions were typed KAIZEN_PROPOSAL
     * they inherited the reliability of measurement-derived proposals and, worse, counted as a distinct
     * corroborating sourceType for the very position she was arguing - measured 2026-08-17 at 10 of the 26
     * KAIZEN_PROPOSAL nodes in her own 24-hour read window.
     *
     * The proposal itself is unaffected: it is still recorded, still review-only, still reaches
     * GET /api/kaizen/factory. Only what the evidence graph believes the fact IS has changed.
     */
    private void writeEvidenceNode(String persistedProposalId, KaizenProposal p,
                                   EvidenceNodeEntity.Polarity polarity,
                                   java.util.UUID geminiFindingId) {
        EvidenceNodeEntity node = new EvidenceNodeEntity();
        node.setProjectId(p.getProjectId());
        node.setPolarity(polarity);
        node.setSummaryText(p.getTitle() + ": " + p.getActionDescription());
        if (geminiFindingId != null) {
            node.setGeminiFindingId(geminiFindingId);
        } else {
            node.setKaizenProposalId(persistedProposalId);
        }
        evidenceNodeRepository.save(node);
    }

    /**
     * Silent Telemetry Ingestion: Records under-the-hood defect observations without spamming UI.
     */
    public void recordUnderTheHoodDefects(UUID projectId) {
        final UUID targetProjectId = (projectId != null) ? projectId : sixSigmaAuditService.getActiveProjectId();

        // 1. Check for stale tasks waiting > 1 hour (Muda waste)
        Instant oneHourAgo = Instant.now().minus(1, ChronoUnit.HOURS);
        // Counted in the database (2026-08-28). This loaded every task ever created as a JPA entity in
        // order to produce a single number, on a path that runs on a schedule. A count is the one question
        // that never needs the rows.
        long staleQueuedCount = (targetProjectId == null)
                ? taskRepository.countByCreatedAtBefore(oneHourAgo)
                : taskRepository.countByProjectIdAndCreatedAtBefore(targetProjectId, oneHourAgo);

        if (staleQueuedCount > 0) {
            defectJournalService.recordDefect(
                    targetProjectId,
                    "MEDIUM",
                    "WASTE_REDUCTION",
                    "TaskQueue",
                    "STALE_QUEUE_WAITING",
                    String.format("Found %d tasks queued > 1h", staleQueuedCount),
                    (double) staleQueuedCount
            );
        }

        // 2. Check DBR buffer status
        var dbrStatus = tocSentinelService.getDbrStatus();
        if (dbrStatus.ropeThrottlingActive()) {
            defectJournalService.recordDefect(
                    targetProjectId,
                    "HIGH",
                    "BUFFER_TUNING",
                    dbrStatus.primaryConstraintNode(),
                    "DBR_BUFFER_FULL",
                    String.format("Constraint '%s' buffer full (%d/%d)", dbrStatus.primaryConstraintNode(), dbrStatus.bufferSize(), dbrStatus.maxBufferCapacity()),
                    (double) dbrStatus.bufferSize()
            );
        }

        // 3. Check Six Sigma DPMO
        var sixSigma = (targetProjectId != null)
                ? sixSigmaAuditService.calculateProjectSixSigmaAudit(targetProjectId)
                : sixSigmaAuditService.calculateFullSixSigmaAudit();

        if (sixSigma.dpmo() > 1000.0) {
            defectJournalService.recordDefect(
                    targetProjectId,
                    "HIGH",
                    "DEFECT_ELIMINATION",
                    resolveQualityGateComponent(targetProjectId),
                    "HIGH_DPMO_DEFECT",
                    String.format("DPMO spike detected: %.2f", sixSigma.dpmo()),
                    sixSigma.dpmo()
            );
        }
    }

    /**
     * 2026-08-08 (ML-update patch, Phase 1): incumbent is the old hardcoded "QualityGate" bucket - real
     * defects concentrate overwhelmingly in a small number of specific checks (Sober's parsimony/AIC-BIC,
     * BARCAN-TAG-04 philosopher 6), so the candidate targets the single dominant checkName instead. Records
     * one lever observation per cycle: ground truth here is self-contained (does the top check actually
     * account for a dominant share of this cycle's real defects, Mackie's INUS conditions, BARCAN-TAG-05
     * philosopher 2) rather than waiting on a full proposal-resolution round-trip, since DEFECT_ELIMINATION
     * proposals share one stable id per project and can't otherwise supply a fresh ground-truth sample every
     * cycle. Below soft_gate, returns the unchanged incumbent value - zero live behavior change.
     */
    private String resolveQualityGateComponent(UUID targetProjectId) {
        List<SixSigmaAuditService.CtqEntry> breakdown = sixSigmaAuditService.computeCtqBreakdown(targetProjectId);
        String incumbent = "QualityGate";
        if (breakdown.isEmpty()) {
            return incumbent;
        }
        SixSigmaAuditService.CtqEntry top = breakdown.get(0);
        long totalDefects = breakdown.stream().mapToLong(SixSigmaAuditService.CtqEntry::defects).sum();
        String candidate = top.checkName();

        LeverAgreement agreement = totalDefects > 0 && top.defects() / (double) totalDefects >= 0.5
                ? LeverAgreement.TRUE : LeverAgreement.FALSE;
        String subjectId = targetProjectId != null ? targetProjectId.toString() : "GLOBAL";
        leverPromotionService.recordObservation(F1_KAIZEN_CTQ_TARGETING, subjectId, incumbent, candidate,
                agreement, agreement == LeverAgreement.TRUE ? "dominant_ctq" : "no_dominant_ctq");

        boolean promoted = leverPromotionService.currentStage(F1_KAIZEN_CTQ_TARGETING).atLeast(LeverStage.SOFT_GATE);
        return promoted ? candidate : incumbent;
    }

    /**
     * Mathematical Aggregation & De-duplication: Generates human-understandable 2-hour Kaizen proposals.
     */
    public List<KaizenProposal> scanForOpportunities() {
        return scanForOpportunities(null);
    }

    public List<KaizenProposal> scanForOpportunities(UUID projectId) {
        final UUID targetProjectId = (projectId != null) ? projectId : sixSigmaAuditService.getActiveProjectId();

        // 1. Record latest telemetry silently under the hood
        recordUnderTheHoodDefects(targetProjectId);

        // 2. Retrieve defects from the last 2 hours (2-hour window)
        List<DefectJournalEntity> recentDefects = defectJournalService.getDefectsInWindow(targetProjectId, 2);

        String projectName = "Global";
        if (targetProjectId != null) {
            // Asked by id (2026-08-28) instead of reading every task in the database to find one name.
            var projectOpt = taskRepository.findFirstByProjectId(targetProjectId)
                    .map(t -> t.getProject().getName());
            if (projectOpt.isPresent()) projectName = projectOpt.get();
        }

        final String finalProjectName = projectName;
        List<KaizenProposal> newProposals = new ArrayList<>();
        List<KaizenProposal> current;
        if (targetProjectId != null) {
            List<KaizenProposalEntity> projectRows = null;
            try {
                projectRows = kaizenProposalRepository.findByProjectId(targetProjectId);
            } catch (Exception ignored) {
            }
            if (projectRows != null && !projectRows.isEmpty()) {
                current = projectRows.stream().map(KaizenProposalEntity::toDomain).toList();
            } else {
                current = allProposals();
            }
        } else {
            current = allProposals();
        }

        // Group recent defects by category and component
        Map<String, List<DefectJournalEntity>> groupedDefects = new HashMap<>();
        for (DefectJournalEntity d : recentDefects) {
            String key = d.getCategory() + ":" + d.getSourceComponent();
            groupedDefects.computeIfAbsent(key, k -> new ArrayList<>()).add(d);
        }

        // Deduplication helper check for active proposal
        java.util.function.BiFunction<KaizenProposal.KaizenCategory, String, Boolean> hasActiveProposal = (cat, comp) ->
                current.stream().anyMatch(p ->
                        Objects.equals(p.getProjectId(), targetProjectId) &&
                        p.getCategory() == cat &&
                        Objects.equals(p.getTargetComponent(), comp) &&
                        (p.getStatus() == KaizenProposal.ProposalStatus.PROPOSED || p.getStatus() == KaizenProposal.ProposalStatus.APPLIED)
                );

        // Process Waste Reduction Group (TaskQueue)
        List<DefectJournalEntity> wasteGroup = groupedDefects.get("WASTE_REDUCTION:TaskQueue");
        if (wasteGroup != null && !wasteGroup.isEmpty() && !hasActiveProposal.apply(KaizenProposal.KaizenCategory.WASTE_REDUCTION, "TaskQueue")) {
            double avgStale = wasteGroup.stream().mapToDouble(d -> d.getMetricValue() != null ? d.getMetricValue() : 1.0).average().orElse(1.0);
            String propId = "kz-2h-muda-" + targetProjectId;

            KaizenProposal p = new KaizenProposal(
                    propId,
                    "Queue waste elimination (Muda)",
                    KaizenProposal.KaizenCategory.WASTE_REDUCTION,
                    "TaskQueue",
                    String.format("Over the last 2 hours %d queue-stall signals were recorded (on average %.1f tasks "
                            + "waiting longer than 1h). Proposal: recompute and optimise task priorities "
                            + "automatically.",
                            wasteGroup.size(), avgStale),
                    6.5,
                    targetProjectId,
                    finalProjectName
            );
            p.setBaselineMetric(avgStale);
            deleteMatching(p.getCategory(), p.getTargetComponent(), propId, p.getProjectId());
            saveProposal(p);
            newProposals.add(p);
        }

        // Process Buffer Tuning Group (DBR Bottleneck)
        for (Map.Entry<String, List<DefectJournalEntity>> entry : groupedDefects.entrySet()) {
            if (entry.getKey().startsWith("BUFFER_TUNING:")) {
                String component = entry.getKey().substring("BUFFER_TUNING:".length());
                if (!hasActiveProposal.apply(KaizenProposal.KaizenCategory.BUFFER_TUNING, component)) {
                    List<DefectJournalEntity> bufList = entry.getValue();
                    double avgBuf = bufList.stream().mapToDouble(d -> d.getMetricValue() != null ? d.getMetricValue() : 0.0).average().orElse(0.0);
                    String propId = "kz-2h-dbr-" + component.replaceAll("[^a-zA-Z0-9-]", "");

                    KaizenProposal p = new KaizenProposal(
                            propId,
                            String.format("Targeted DBR buffer tuning: %s", component),
                            KaizenProposal.KaizenCategory.BUFFER_TUNING,
                            component,
                            String.format("The constraint node '%s' recorded %d buffer overloads in 2 hours. Proposal: a "
                                    + "careful targeted increase of buffer capacity by +2 units to level the flow.",
                                    component, bufList.size()),
                            8.5,
                            targetProjectId,
                            finalProjectName
                    );
                    p.setBaselineMetric(avgBuf);
                    deleteMatching(p.getCategory(), p.getTargetComponent(), propId, p.getProjectId());
                    saveProposal(p);
                    newProposals.add(p);
                }
            }
        }

        // Process Defect Elimination Group (QualityGate). 2026-08-08 (ML-update patch, Phase 1): grouped by
        // CATEGORY alone, not "DEFECT_ELIMINATION:QualityGate" - resolveQualityGateComponent's candidate
        // path writes a specific checkName as sourceComponent once F1_KAIZEN_CTQ_TARGETING is promoted past
        // soft_gate, so an exact "QualityGate" key match would silently stop finding these entries the
        // moment that happens.
        List<DefectJournalEntity> defectGroup = recentDefects.stream()
                .filter(d -> "DEFECT_ELIMINATION".equals(d.getCategory()))
                .toList();
        if (!defectGroup.isEmpty()) {
            String resolvedComponent = defectGroup.get(defectGroup.size() - 1).getSourceComponent();
            if (!hasActiveProposal.apply(KaizenProposal.KaizenCategory.DEFECT_ELIMINATION, resolvedComponent)) {
                double avgDpmo = defectGroup.stream().mapToDouble(d -> d.getMetricValue() != null ? d.getMetricValue() : 1000.0).average().orElse(1000.0);
                String propId = "kz-2h-sixsigma-" + targetProjectId;
                boolean targeted = !"QualityGate".equals(resolvedComponent);

                KaizenProposal p = new KaizenProposal(
                        propId,
                        targeted ? "Defect-rate reduction for check '" + resolvedComponent + "' (Six Sigma)"
                                : "Quality Gate defect-rate reduction (Six Sigma)",
                        KaizenProposal.KaizenCategory.DEFECT_ELIMINATION,
                        resolvedComponent,
                        targeted
                                ? String.format("Over the 2-hour window mean DPMO was %.2f across %d spikes. Dominant check: "
                                        + "'%s'. Proposal: address the cause of that specific check.",
                                        avgDpmo, defectGroup.size(), resolvedComponent)
                                : String.format("Over the 2-hour window mean DPMO was %.2f across %d spikes. Proposal: "
                                        + "strengthen automatic cleanup of transient quality-check errors.",
                                        avgDpmo, defectGroup.size()),
                        12.0,
                        targetProjectId,
                        finalProjectName
                );
                p.setBaselineMetric(avgDpmo);
                deleteMatching(p.getCategory(), p.getTargetComponent(), propId, p.getProjectId());
                saveProposal(p);
                newProposals.add(p);
            }
        }

        // Process Role Quality Drift Group (2026-08-07, DMAIC Control-phase wiring) - scoped to one real
        // project's own history (targetProjectId != null), unlike the 3 groups above which can aggregate
        // globally from DefectJournalEntity: a role's inherent difficulty varies by domain, so drift is
        // only meaningful against that SAME project's own past, not a cross-project average.
        if (targetProjectId != null) {
            for (var drift : sixSigmaAuditService.detectRoleDefectWeightDrift(targetProjectId)) {
                String component = drift.roleTag();
                if (hasActiveProposal.apply(KaizenProposal.KaizenCategory.ROLE_QUALITY_DRIFT, component)) {
                    continue;
                }
                newProposals.add(recordRoleQualityDriftProposal(targetProjectId, finalProjectName, drift));
            }
        }

        log.info("[KAIZEN-PDCA][PLAN-2H] 2-Hour window analysis completed for {}. Generated {} clean deduplicated proposal(s).", finalProjectName, newProposals.size());
        return newProposals;
    }

    /**
     * External entry point (2026-08-01) for a finding about the orchestrator/factory's OWN code, not the
     * client project - GeminiProjectObserverService routes any self-referential finding here instead of
     * the normal wishlist pipeline (which would otherwise dispatch Jules against the CLIENT project's repo
     * to "fix" something that only exists in EneikProductionSys' own source - confirmed live, several
     * gemini_observer wishlists like "Fix pending_review state transition logic" were unfixable no-ops for
     * exactly this reason). expectedGainPercent is fixed at 0 so periodicKaizenCycle's auto-apply loop
     * (">= 5.0" threshold) never fires for this category. The boundary being kept here is ontological, not
     * procedural: a defect in EneikProductionSys' own source is not work for the client's product pipeline,
     * so it never becomes a client task. The finding stands as recorded evidence about the factory - it is
     * not parked awaiting anyone, because there is no one here to park it for (plan §4.34).
     */
    public KaizenProposal recordSystemicDefectProposal(java.util.UUID projectId, String projectName,
                                                         String title, String actionDescription) {
        return recordSystemicDefectProposal(projectId, projectName, "EneikProductionSys", title, actionDescription);
    }

    /**
     * Same finding, with the component it is actually about (F69).
     *
     * {@link #getDeduplicatedProposals} keys on {@code category + ":" + targetComponent}. That key
     * discriminates correctly wherever the component is specific - ROLE_QUALITY_DRIFT passes the role tag,
     * so BARCAN-TAG-02, -05 and -06 coexist as three findings. It fails wherever the component is the whole
     * system: every SYSTEMIC_DEFECT hardcoded "EneikProductionSys", so all of them collapsed to the single
     * key SYSTEMIC_DEFECT:EneikProductionSys and each new finding silently displaced the last.
     *
     * Measured 2026-08-17: two proposals recorded four seconds apart - a 12.9x database bloat and 21 lock
     * timeouts - and GET /api/kaizen/factory returned one. The factory backlog was structurally capped at
     * one item no matter how many distinct defects existed.
     *
     * The key is left alone deliberately: it is correct, and it is shared with categories that rely on it.
     * What was wrong is the designator - "the whole system" cannot pick out which finding is meant. Callers
     * that know what their finding is about pass it; the 4-argument overload above keeps the old value for
     * callers that do not, so nothing existing changes behaviour.
     */
    public KaizenProposal recordSystemicDefectProposal(java.util.UUID projectId, String projectName,
                                                         String targetComponent,
                                                         String title, String actionDescription) {
        return recordSystemicDefectProposal(projectId, projectName, targetComponent, title, actionDescription, null);
    }

    /**
     * Same, for a finding that originates in an agent's assertion rather than in a measurement.
     *
     * {@code geminiFindingId} points at the persisted assertion, so the evidence node this writes is typed
     * GEMINI_FINDING - what the fact IS - instead of KAIZEN_PROPOSAL - where the fact was filed. See
     * {@link #writeEvidenceNode(String, KaizenProposal, EvidenceNodeEntity.Polarity, java.util.UUID)} for why that
     * distinction changes what the coherence graph concludes.
     */
    public KaizenProposal recordSystemicDefectProposal(java.util.UUID projectId, String projectName,
                                                         String targetComponent,
                                                         String title, String actionDescription,
                                                         java.util.UUID geminiFindingId) {
        String propId = "kz-systemic-" + java.util.UUID.randomUUID();
        KaizenProposal proposal = new KaizenProposal(
                propId,
                title,
                KaizenProposal.KaizenCategory.SYSTEMIC_DEFECT,
                targetComponent == null || targetComponent.isBlank() ? "EneikProductionSys" : targetComponent,
                actionDescription,
                0.0,
                projectId,
                projectName == null ? "Global" : projectName
        );
        writeEvidenceNode(saveProposal(proposal), proposal, EvidenceNodeEntity.Polarity.NEGATIVE_FINDING, geminiFindingId);
        log.info("[KAIZEN-SYSTEMIC] Recorded review-only systemic defect proposal '{}' from project {} (evidence typed {}): {}",
                propId, projectId, geminiFindingId != null ? "GEMINI_FINDING" : "KAIZEN_PROPOSAL", title);
        return proposal;
    }

    /**
     * Phase 3 of docs/reports/PLAN_client_runtime_observability_2026-08-09.md - the direct entry point
     * for a RuntimeHealthShiftDetector-confirmed real shift in the active product's own runtime
     * behavior. Deliberately parallel to, not merged with, recordSystemicDefectProposal above: that one
     * is about THIS codebase's own defects, this one is about the delivered PRODUCT's - see
     * KaizenProposal.KaizenCategory.PRODUCT_RUNTIME_DEFECT's own javadoc for why they must stay visibly
     * separate. Same safety shape: expectedGainPercent fixed at 0.0, review-only, never auto-applied.
     */
    public KaizenProposal recordProductRuntimeDefectProposal(java.util.UUID projectId, String projectName,
                                                               String title, String actionDescription) {
        // Idempotency guard: an ongoing anomaly (still PROPOSED, not yet reviewed) must not spawn a fresh
        // duplicate proposal every time a later observation confirms it's still shifted - same class of
        // fix as the philosophical-audit/formal-audit dedup guards elsewhere in this codebase tonight.
        boolean alreadyOpen = kaizenProposalRepository.findByProjectId(projectId).stream()
                .anyMatch(p -> "PRODUCT_RUNTIME_DEFECT".equals(p.getCategory()) && "PROPOSED".equals(p.getStatus()));
        if (alreadyOpen) {
            log.info("[KAIZEN-PRODUCT-RUNTIME] Project {} already has an open product runtime defect proposal; not duplicating", projectId);
            return null;
        }
        String propId = "kz-product-runtime-" + java.util.UUID.randomUUID();
        KaizenProposal proposal = new KaizenProposal(
                propId,
                title,
                KaizenProposal.KaizenCategory.PRODUCT_RUNTIME_DEFECT,
                projectName == null ? "active product" : projectName,
                actionDescription,
                0.0,
                projectId,
                projectName == null ? "Global" : projectName
        );
        writeEvidenceNode(saveProposal(proposal), proposal, EvidenceNodeEntity.Polarity.NEGATIVE_FINDING);
        log.info("[KAIZEN-PRODUCT-RUNTIME] Recorded review-only product runtime defect proposal '{}' from project {}: {}",
                propId, projectId, title);
        return proposal;
    }

    /**
     * External entry point (2026-08-01, Layer 4 loop-closing) for a u-chart out-of-control signal
     * (ProcessControlService) whose underlying defect events already carry a rootCausePatternId matching
     * one of the 12 documented patterns in docs/ENGINEERING_INVARIANTS_CHARTER.md - review-only, same
     * boundary as recordSystemicDefectProposal (expectedGainPercent fixed at 0, never auto-applied).
     */
    public KaizenProposal recordKnownPatternViolationProposal(java.util.UUID projectId, String projectName,
                                                                int rootCausePatternId, String patternName,
                                                                String title, String actionDescription) {
        String propId = "kz-pattern-" + java.util.UUID.randomUUID();
        String fullDescription = String.format(
                "Charter pattern #%d (%s, docs/ENGINEERING_INVARIANTS_CHARTER.md): %s",
                rootCausePatternId, patternName, actionDescription);
        KaizenProposal proposal = new KaizenProposal(
                propId,
                title,
                KaizenProposal.KaizenCategory.KNOWN_PATTERN_VIOLATION,
                "EneikProductionSys",
                fullDescription,
                0.0,
                projectId,
                projectName == null ? "Global" : projectName
        );
        writeEvidenceNode(saveProposal(proposal), proposal, EvidenceNodeEntity.Polarity.NEGATIVE_FINDING);
        log.info("[KAIZEN-KNOWN-PATTERN] Recorded review-only known-pattern-violation proposal '{}' from project {}: charter #{} ({})",
                propId, projectId, rootCausePatternId, patternName);
        return proposal;
    }

    /**
     * External entry point (2026-08-07, DMAIC Control-phase wiring) for a role's own ems_defect_weight
     * trending upward within one project's history (SixSigmaAuditService.detectRoleDefectWeightDrift) -
     * evidence-only, same boundary as recordSystemicDefectProposal/recordKnownPatternViolationProposal
     * (expectedGainPercent fixed at 0, never auto-applied): a real quality trend is a finding about cause,
     * and turning it into an automatic runtime-parameter tweak would be acting on a correlation. It stands
     * as recorded evidence and is never marked applied - there is no one here to apply it (plan §4.34).
     */
    public KaizenProposal recordRoleQualityDriftProposal(UUID projectId, String projectName,
                                                            com.eneik.production.services.audit.SixSigmaAuditService.RoleQualityDrift drift) {
        String propId = "kz-drift-" + projectId + "-" + drift.roleTag();
        String description = String.format(
                "Role %s's own defect-weight average rose from %.2f (%d earlier task%s) to %.2f (%d recent task%s) "
                        + "within this project's own history - a %.0f%% increase, not a one-off failure. "
                        + "Worth checking whether something about how this role is being briefed/executed has degraded.",
                drift.roleTag(), drift.historicalAverage(), drift.historicalSampleSize(),
                drift.historicalSampleSize() == 1 ? "" : "s", drift.recentAverage(), drift.recentSampleSize(),
                drift.recentSampleSize() == 1 ? "" : "s",
                (drift.recentAverage() / drift.historicalAverage() - 1.0) * 100.0);
        KaizenProposal proposal = new KaizenProposal(
                propId,
                "Role quality drift: " + drift.roleTag(),
                KaizenProposal.KaizenCategory.ROLE_QUALITY_DRIFT,
                drift.roleTag(),
                description,
                0.0,
                projectId,
                projectName == null ? "Global" : projectName
        );
        writeEvidenceNode(saveProposal(proposal), proposal, EvidenceNodeEntity.Polarity.NEGATIVE_FINDING);
        log.info("[KAIZEN-ROLE-DRIFT] Recorded review-only role-quality-drift proposal '{}' for project {}: role {} {} -> {}",
                propId, projectId, drift.roleTag(), drift.historicalAverage(), drift.recentAverage());
        return proposal;
    }

    /**
     * Do Phase: Executes a single, safe micro-improvement step.
     */
    public boolean applyMicroStep(String proposalId) {
        KaizenProposal proposal = findProposal(proposalId).orElse(null);
        if (proposal == null || proposal.getStatus() != KaizenProposal.ProposalStatus.PROPOSED) {
            return false;
        }

        log.info("[KAIZEN-PDCA][DO] Executing 2-hour micro-step for proposal '{}': {}", proposal.getId(), proposal.getTitle());

        switch (proposal.getCategory()) {
            case BUFFER_TUNING -> {
                long currentCap = tocSentinelService.getMaxBufferCapacity();
                UUID targetProjectId = proposal.getProjectId() != null
                        ? proposal.getProjectId() : sixSigmaAuditService.getActiveProjectId();
                long candidateCap = currentCap + 1;
                if (targetProjectId != null) {
                    var recommendation = constraintIdentificationService.recommendedBufferCapacity(targetProjectId, 3.0);
                    candidateCap = Math.max(currentCap + 1, recommendation.bufferCapacity());
                    log.info("[KAIZEN-ACTION] project={} measured task-cycle-time stdDev={}s over {} samples, throughput={}/s -> recommended buffer={}",
                            targetProjectId, String.format("%.1f", recommendation.stdDevCycleTimeSeconds()),
                            recommendation.sampleSize(), String.format("%.4f", recommendation.throughputPerSecond()),
                            recommendation.bufferCapacity());
                }
                // Pass 1 + Pass 4 invariant: never inflate buffer past end-to-end WIP cap (3)
                long newCap = Math.min(MAX_WIP_BUFFER_CAP, Math.max(1L, candidateCap));
                tocSentinelService.setMaxBufferCapacity(newCap);
                defectJournalService.recordDefect(
                        targetProjectId, null, null, "D011",
                        "MEDIUM", "BUFFER_TUNING", proposal.getTargetComponent(),
                        "KAIZEN_PDCA_DO_BUFFER_TUNING",
                        "Tuned DBR Max Buffer Capacity from " + currentCap + " to " + newCap,
                        (double) newCap);
                recordPolicyAdjustment(proposal, targetProjectId, "D011", "toc.max_buffer_capacity",
                        String.valueOf(currentCap), String.valueOf(newCap));
                log.info("[KAIZEN-ACTION] Micro-tuned DBR Max Buffer Capacity from {} to {} (capped at WIP<=3).", currentCap, newCap);
            }
            case WASTE_REDUCTION -> {
                UUID targetProjectId = proposal.getProjectId() != null
                        ? proposal.getProjectId() : sixSigmaAuditService.getActiveProjectId();
                Instant oneHourAgo = Instant.now().minus(1, ChronoUnit.HOURS);
                List<TaskEntity> queued = targetProjectId != null
                        ? taskRepository.findByProjectIdAndStatus(targetProjectId, TaskStatus.queued)
                        : taskRepository.findByStatus(TaskStatus.queued);
                int boosted = 0;
                List<TaskEntity> updated = new ArrayList<>();
                if (queued != null) {
                    for (TaskEntity t : queued) {
                        if (t == null || t.isBaselineArchived()) {
                            continue;
                        }
                        if (t.getCreatedAt() != null && t.getCreatedAt().isBefore(oneHourAgo)) {
                            t.setPriority(Math.min(100, t.getPriority() + 10));
                            updated.add(t);
                            boosted++;
                        }
                    }
                    if (!updated.isEmpty()) {
                        taskRepository.saveAll(updated);
                    }
                }
                String prevVal = activePolicyValue(targetProjectId, "queue.aging_priority_boost").orElse("0");
                String appliedVal = "boost_10_applied_to_" + boosted + "_stale_tasks";
                defectJournalService.recordDefect(
                        targetProjectId, null, null, "D014",
                        "MEDIUM", "WASTE_REDUCTION", "TaskQueue",
                        "KAIZEN_PDCA_DO_WASTE_REDUCTION",
                        "Reprioritized " + boosted + " stale queued task(s) older than 1h (+10 priority)",
                        (double) boosted);
                recordPolicyAdjustment(proposal, targetProjectId, "D014", "queue.aging_priority_boost",
                        prevVal, appliedVal);
                log.info("[KAIZEN-ACTION] Real PDCA DO (D014): boosted priority on {} stale queued task(s).", boosted);
            }
            case DEFECT_ELIMINATION -> {
                UUID targetProjectId = proposal.getProjectId() != null
                        ? proposal.getProjectId() : sixSigmaAuditService.getActiveProjectId();
                String componentKey = sanitizeRuleSegment(proposal.getTargetComponent());
                String ruleKey = "gate.strict_enforcement." + componentKey;
                String prevVal = activePolicyValue(targetProjectId, ruleKey).orElse("STANDARD");
                String appliedVal = "STRICT_BLOCK_AND_POPPER_REQUIRED";
                if (appliedVal.equalsIgnoreCase(prevVal)) {
                    log.info("[KAIZEN-ACTION] Real PDCA DO (D008): rule '{}' is already '{}'; skipping idempotent no-op.",
                            ruleKey, appliedVal);
                    return false;
                }
                defectJournalService.recordDefect(
                        targetProjectId, null, null, "D008",
                        "HIGH", "DEFECT_ELIMINATION", proposal.getTargetComponent(),
                        "KAIZEN_PDCA_DO_GATE_HARDENING",
                        "Hardened gate rule '" + ruleKey + "' from " + prevVal + " to " + appliedVal,
                        proposal.getBaselineMetric());
                recordPolicyAdjustment(proposal, targetProjectId, "D008", ruleKey, prevVal, appliedVal);
                log.info("[KAIZEN-ACTION] Real PDCA DO (D008): hardened rule '{}' ({} -> {}).", ruleKey, prevVal, appliedVal);
            }
            case SPEED_OPTIMIZATION -> {
                UUID targetProjectId = proposal.getProjectId() != null
                        ? proposal.getProjectId() : sixSigmaAuditService.getActiveProjectId();
                String ruleKey = "worker.token_budget_ceiling";
                String prevVal = activePolicyValue(targetProjectId, ruleKey).orElse("350000");
                long prevBudget = parseLongSafe(prevVal, 350_000L);
                long tightenedBudget = Math.max(150_000L, Math.round(prevBudget * 0.85));
                defectJournalService.recordDefect(
                        targetProjectId, null, null, "D014",
                        "MEDIUM", "SPEED_OPTIMIZATION", proposal.getTargetComponent(),
                        "KAIZEN_PDCA_DO_TOKEN_BUDGET_TIGHTEN",
                        "Tightened worker token budget ceiling from " + prevBudget + " to " + tightenedBudget,
                        (double) tightenedBudget);
                recordPolicyAdjustment(proposal, targetProjectId, "D014", ruleKey,
                        String.valueOf(prevBudget), String.valueOf(tightenedBudget));
                log.info("[KAIZEN-ACTION] Real PDCA DO (D014): tightened '{}' {} -> {}.", ruleKey, prevBudget, tightenedBudget);
            }
            // 2026-08-11 (design shop Stage 2.5): the reviewConcerns u-chart stream is the ONE
            // SYSTEMIC_DEFECT source with a real, bounded, autonomous next step already built - see
            // ProjectFlowService.dispatchDesignConcernTriage. A statistically confirmed pattern of design
            // review concerns becomes real backlog work, same as any other already-verified fact in this
            // codebase (runtime_observability_gap's own precedent). Every OTHER SYSTEMIC_DEFECT source
            // still has no autonomous action - deliberately not widening this beyond the one gate that
            // actually has a real, tested consumer for its output.
            case SYSTEMIC_DEFECT -> {
                if (proposal.getTitle() != null
                        && proposal.getTitle().contains(com.eneik.production.services.quality.ProcessControlService.STREAM_REVIEW_CONCERNS)
                        && proposal.getProjectId() != null) {
                    if (!isProductQualityScope(proposal)) {
                        log.warn("[KAIZEN-SCOPE-GUARD] Systemic defect proposal '{}' is not in product quality scope (factory/workshop issue). "
                                + "Routing to engineer/factory scope and refusing product wishlist creation.", proposal.getId());
                        KaizenProposal factoryScope = new KaizenProposal(
                                proposal.getId(),
                                proposal.getTitle(),
                                proposal.getCategory(),
                                proposal.getTargetComponent() != null ? proposal.getTargetComponent() : "Factory",
                                proposal.getActionDescription(),
                                proposal.getExpectedGainPercent(),
                                null,
                                "Factory"
                        );
                        saveProposal(factoryScope);
                        return false;
                    }
                    com.eneik.production.models.persistence.WishlistEntity wishlist =
                            new com.eneik.production.models.persistence.WishlistEntity();
                    wishlist.setProjectId(proposal.getProjectId());
                    wishlist.setSource(com.eneik.production.models.persistence.WishlistSource.design_review_concern_pattern);
                    wishlist.setStatus(com.eneik.production.models.persistence.WishlistStatus.pending);
                    wishlist.setLeanValue(com.eneik.production.models.persistence.LeanValue.valuable);
                    wishlist.setTargetContext(com.eneik.production.models.persistence.TargetContext.PRODUCT_CODEBASE);
                    wishlist.setContent(sanitizeProductWishlistContent(proposal.getActionDescription(), proposal.getProjectName()));
                    wishlist.setJtbd("When design review concerns keep recurring for "
                            + proposal.getProjectName() + ", address the underlying design pattern so that "
                            + "future reviews stop flagging the same class of issue");
                    wishlist.setSixSigmaMetric(com.eneik.production.services.quality.ProcessControlService.STREAM_REVIEW_CONCERNS);
                    wishlistRepository.save(wishlist);
                    log.info("[KAIZEN-ACTION] Systemic defect proposal '{}' (reviewConcerns) escalated to a real "
                            + "wishlist item for project {} with targetContext=PRODUCT_CODEBASE - no human action required.",
                            proposal.getId(), proposal.getProjectId());
                } else {
                    // No human applies anything here (operator, standing directive; plan §4.34). This
                    // factory is autonomous, so a state whose only exit is a person is a state with no
                    // exit: measured 2026-08-29, three SYSTEMIC_DEFECT proposals stood in PROPOSED with
                    // recurrences of 20, 7 and 1, and not one proposal of any category had ever been
                    // applied. The finding itself is sound and deduplicated - it stands as evidence, which
                    // is what it is - and saying it was "applied" would be a false record of an action
                    // nobody took (Charter invariant 12: the record must not assert more than happened).
                    log.info("[KAIZEN-ACTION] Systemic defect proposal '{}' has no autonomous action in this "
                            + "factory; it stands as recorded evidence rather than being marked applied.", proposal.getId());
                    return false;
                }
            }
            case KNOWN_PATTERN_VIOLATION -> {
                log.info("[KAIZEN-ACTION] Known-pattern-violation proposal '{}' has no autonomous action in this "
                        + "factory; it stands as recorded evidence rather than being marked applied.", proposal.getId());
                return false;
            }
        }

        proposal.setStatus(KaizenProposal.ProposalStatus.APPLIED);
        proposal.setAppliedAt(Instant.now());
        saveProposal(proposal);
        return true;
    }

    private void recordPolicyAdjustment(KaizenProposal proposal, UUID targetProjectId,
                                        String defectCode, String ruleKey,
                                        String previousValue, String appliedValue) {
        if (policyAdjustmentRepository == null) {
            return;
        }
        KaizenPolicyAdjustmentEntity adj = new KaizenPolicyAdjustmentEntity();
        adj.setProposalId(proposal.getId());
        adj.setProjectId(targetProjectId);
        adj.setDefectCode(defectCode);
        adj.setRuleKey(ruleKey);
        adj.setPreviousValue(previousValue);
        adj.setAppliedValue(appliedValue);
        adj.setBaselineMetric(proposal.getBaselineMetric());
        adj.setRequiredConfirmationTasks(DEFAULT_CONFIRMATION_TASKS);
        adj.setTasksObservedAfterApply(0);
        adj.setStatus(KaizenPolicyAdjustmentEntity.STATUS_ACTIVE);
        adj.setAppliedAt(Instant.now());
        policyAdjustmentRepository.save(adj);
    }

    private static String sanitizeRuleSegment(String component) {
        if (component == null || component.isBlank()) {
            return "quality_gate";
        }
        return component.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]+", "_");
    }

    private static long parseLongSafe(String raw, long fallback) {
        try {
            return Long.parseLong(raw.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private int countPostApplyTerminalTasks(UUID projectId, Instant appliedAt) {
        if (appliedAt == null) {
            return 0;
        }
        List<TaskEntity> candidates = projectId != null
                ? taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId)
                : taskRepository.findByStatusIn(List.of(TaskStatus.done, TaskStatus.failed, TaskStatus.spike_completed));
        if (candidates == null || candidates.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (TaskEntity t : candidates) {
            if (t == null || t.isBaselineArchived()) {
                continue;
            }
            if (!t.isTerminal()) {
                continue;
            }
            Instant ts = t.getUpdatedAt() != null ? t.getUpdatedAt() : t.getCreatedAt();
            if (ts != null && !ts.isBefore(appliedAt)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Check & Act Phase (Pass 4 Real PDCA): evaluates metric impact ONLY after real follow-up tasks
     * have executed when a persisted {@link KaizenPolicyAdjustmentEntity} is tracked; otherwise
     * standardizes on verified improvement or reverts the policy adjustment back to {@code previousValue}.
     */
    public KaizenProposal evaluateAndStandardize(String proposalId) {
        KaizenProposal proposal = findProposal(proposalId).orElse(null);
        if (proposal == null || proposal.getStatus() != KaizenProposal.ProposalStatus.APPLIED) {
            return proposal;
        }

        KaizenPolicyAdjustmentEntity adjustment = policyAdjustmentRepository != null
                ? policyAdjustmentRepository.findFirstByProposalIdOrderByAppliedAtDesc(proposalId).orElse(null)
                : null;

        if (adjustment != null && KaizenPolicyAdjustmentEntity.STATUS_ACTIVE.equals(adjustment.getStatus())) {
            int observed = countPostApplyTerminalTasks(
                    proposal.getProjectId() != null ? proposal.getProjectId() : adjustment.getProjectId(),
                    proposal.getAppliedAt() != null ? proposal.getAppliedAt() : adjustment.getAppliedAt());
            adjustment.setTasksObservedAfterApply(observed);
            if (observed < adjustment.getRequiredConfirmationTasks()) {
                policyAdjustmentRepository.save(adjustment);
                log.info("[KAIZEN-PDCA][CHECK-PENDING] Proposal '{}' awaits follow-up confirmation ({}/{} post-apply tasks observed); keeping APPLIED.",
                        proposal.getId(), observed, adjustment.getRequiredConfirmationTasks());
                return proposal;
            }
        }

        UUID targetProjectId = proposal.getProjectId() != null
                ? proposal.getProjectId() : sixSigmaAuditService.getActiveProjectId();
        double postMetric = 0.0;
        boolean improved = false;

        switch (proposal.getCategory()) {
            case BUFFER_TUNING -> {
                postMetric = (double) tocSentinelService.getDbrStatus().bufferSize();
                double baseline = proposal.getBaselineMetric() != null ? proposal.getBaselineMetric() : 100.0;
                improved = postMetric <= baseline;
            }
            case DEFECT_ELIMINATION -> {
                var audit = targetProjectId != null
                        ? sixSigmaAuditService.calculateProjectSixSigmaAudit(targetProjectId)
                        : sixSigmaAuditService.calculateFullSixSigmaAudit();
                postMetric = audit != null ? audit.dpmo() : 0.0;
                double baseline = proposal.getBaselineMetric() != null ? proposal.getBaselineMetric() : 1000.0;
                improved = postMetric <= baseline;
            }
            case WASTE_REDUCTION -> {
                Instant oneHourAgo = Instant.now().minus(1, ChronoUnit.HOURS);
                long staleNow = targetProjectId == null
                        ? taskRepository.countByCreatedAtBefore(oneHourAgo)
                        : taskRepository.countByProjectIdAndCreatedAtBefore(targetProjectId, oneHourAgo);
                postMetric = (double) staleNow;
                double baseline = proposal.getBaselineMetric() != null ? proposal.getBaselineMetric() : 0.0;
                improved = postMetric <= baseline;
            }
            case SPEED_OPTIMIZATION -> {
                var kpis = sixSigmaAuditService.computePhysicalKpis(targetProjectId);
                postMetric = kpis != null ? kpis.tokensPerMergedTask() : 0.0;
                double baseline = proposal.getBaselineMetric() != null ? proposal.getBaselineMetric() : 350_000.0;
                improved = postMetric <= baseline;
            }
            default -> improved = false;
        }

        proposal.setPostMetric(postMetric);

        if (improved) {
            proposal.setStatus(KaizenProposal.ProposalStatus.STANDARDIZED);
            String persistedProposalId = saveProposal(proposal);
            if (adjustment != null) {
                adjustment.setPostMetric(postMetric);
                adjustment.setStatus(KaizenPolicyAdjustmentEntity.STATUS_STANDARDIZED);
                adjustment.setResolvedAt(Instant.now());
                policyAdjustmentRepository.save(adjustment);
            }
            deleteMatching(proposal.getCategory(), proposal.getTargetComponent(), proposal.getId(), proposal.getProjectId());
            writeEvidenceNode(persistedProposalId, proposal, EvidenceNodeEntity.Polarity.POSITIVE_CONFIRMATION);
            log.info("[KAIZEN-PDCA][ACT] Standardized micro-improvement '{}'! Post-metric: {} (Baseline: {}).",
                    proposal.getTitle(), postMetric, proposal.getBaselineMetric() != null ? proposal.getBaselineMetric() : 0.0);
        } else {
            proposal.setStatus(KaizenProposal.ProposalStatus.REVERTED);
            if (adjustment != null) {
                revertPolicyAdjustment(adjustment, postMetric);
            }
            writeEvidenceNode(saveProposal(proposal), proposal, EvidenceNodeEntity.Polarity.NEGATIVE_FINDING);
            log.warn("[KAIZEN-PDCA][ACT] Reverted micro-improvement '{}' due to regression/insufficient gain (post={} vs baseline={}).",
                    proposal.getTitle(), postMetric, proposal.getBaselineMetric());
        }

        return proposal;
    }

    private void revertPolicyAdjustment(KaizenPolicyAdjustmentEntity adjustment, double postMetric) {
        if ("toc.max_buffer_capacity".equals(adjustment.getRuleKey()) && adjustment.getPreviousValue() != null) {
            long prevCap = parseLongSafe(adjustment.getPreviousValue(), 2L);
            tocSentinelService.setMaxBufferCapacity(Math.max(1L, Math.min(MAX_WIP_BUFFER_CAP, prevCap)));
        }
        adjustment.setPostMetric(postMetric);
        adjustment.setStatus(KaizenPolicyAdjustmentEntity.STATUS_REVERTED);
        adjustment.setResolvedAt(Instant.now());
        policyAdjustmentRepository.save(adjustment);
    }

    /**
     * Periodic Kaizen background cycle running ONCE EVERY 2 HOURS (7,200,000 ms).
     * Pass 4: first checks previously APPLIED proposals against newly completed tasks,
     * then scans and applies new micro-steps (leaving them APPLIED until follow-up tasks confirm them).
     */
    @Scheduled(fixedRate = 7200000, initialDelay = 60000) // Every 2 hours
    public void periodicKaizenCycle() {
        try {
            // 1. Check & Act on previously APPLIED proposals once follow-up tasks have completed
            List<KaizenProposalEntity> appliedProposals = kaizenProposalRepository.findByStatusIn(List.of("APPLIED"));
            if (appliedProposals != null) {
                for (KaizenProposalEntity applied : appliedProposals) {
                    evaluateAndStandardize(applied.getId());
                }
            }
            // 1b. Pass 6.4 (ReasoningBank + GEPA): evaluate ACTIVE contrastive capsules on Pareto front (FPY, Tokens/Merged)
            evaluateActiveCapsulesOnParetoFront(null);
            // 2. Plan & Do new opportunities (do NOT instantaneously standardize on 0 follow-up tasks)
            List<KaizenProposal> scanned = scanForOpportunities();
            for (KaizenProposal p : scanned) {
                if (p.getExpectedGainPercent() >= 5.0) {
                    applyMicroStep(p.getId());
                }
            }
            applyAutonomouslyActionableSystemicDefects();
        } catch (Exception e) {
            log.error("[KAIZEN-ERROR] Kaizen 2-hour periodic cycle encountered error: ", e);
        }
    }

    // 2026-08-11 (design shop Stage 2.5): SYSTEMIC_DEFECT proposals are created with
    // expectedGainPercent=0.0 (review-only by default, see recordSystemicDefectProposal's own doc) so
    // they never accidentally enter the >=5.0 auto-apply loop above - deliberately, since most
    // SYSTEMIC_DEFECT sources genuinely have no automatic action. scanForOpportunities also only ever
    // returns FRESHLY-scanned defect-journal proposals, never these (created independently by
    // ProcessControlService), so they would never otherwise reach applyMicroStep at all. This is the
    // one narrow, separate path for the one SYSTEMIC_DEFECT source (reviewConcerns) that DOES have a
    // real, bounded, autonomous next step - see the SYSTEMIC_DEFECT case in applyMicroStep.
    private void applyAutonomouslyActionableSystemicDefects() {
        List<KaizenProposalEntity> systemicEntities = null;
        try {
            systemicEntities = kaizenProposalRepository.findByCategoryAndStatusIn(
                    KaizenProposal.KaizenCategory.SYSTEMIC_DEFECT.name(), List.of("PROPOSED"));
        } catch (Exception ignored) {
        }
        List<KaizenProposal> systemicProposals;
        if (systemicEntities != null && !systemicEntities.isEmpty()) {
            systemicProposals = systemicEntities.stream().map(KaizenProposalEntity::toDomain).toList();
        } else {
            systemicProposals = allProposals();
        }
        for (KaizenProposal p : systemicProposals) {
            if (p.getStatus() == KaizenProposal.ProposalStatus.PROPOSED
                    && p.getCategory() == KaizenProposal.KaizenCategory.SYSTEMIC_DEFECT
                    && p.getTitle() != null
                    && p.getTitle().contains(com.eneik.production.services.quality.ProcessControlService.STREAM_REVIEW_CONCERNS)
                    && p.getProjectId() != null
                    && isProductQualityScope(p)) {
                applyMicroStep(p.getId());
            }
        }
    }

    /**
     * Determines whether a Kaizen proposal belongs strictly to the Product Quality Scope
     * (real recurring defects of product user interface, API, or logic) vs Factory / Workshop / Delivery Scope
     * (absence of rootCausePatternId mapping, classifier defects, delivery pipeline errors, orchestrator defects).
     *
     * <p>Sovereign boundary rule per Operator Dmitry Efremov:
     * "Kaizen cannot write to wishlist at factory or delivery level - only at product quality level.
     * Product delivery level or workshop quality must go to engineer wishlist."
     */
    public boolean isProductQualityScope(KaizenProposal proposal) {
        if (proposal == null || proposal.getProjectId() == null) {
            return false;
        }
        String title = proposal.getTitle() == null ? "" : proposal.getTitle().toLowerCase();
        String desc = proposal.getActionDescription() == null ? "" : proposal.getActionDescription().toLowerCase();
        String target = proposal.getTargetComponent() == null ? "" : proposal.getTargetComponent().toLowerCase();

        // Factory / workshop / classifier indicators:
        if (title.contains("rootcausepatternid") || desc.contains("rootcausepatternid")
                || title.contains("invariant pattern") || desc.contains("invariant pattern")
                || title.contains("uncategorized") || desc.contains("uncategorized")
                || title.contains("classifier") || desc.contains("classifier")
                || title.contains("pipeline") || desc.contains("pipeline")
                || desc.contains("factory")) {
            return false;
        }
        return true;
    }

    /**
     * Sanitizes product wishlist content by eliminating factory and Six Sigma internal jargon
     * (such as rootCausePatternId, u-chart, Western Electric, sequence index, centerline, control limits)
     * so that client-facing product artifacts remain purely in terms of product quality.
     */
    public String sanitizeProductWishlistContent(String actionDescription, String projectName) {
        if (actionDescription == null || actionDescription.isBlank()) {
            return "Recurring design review concerns detected in product components; address underlying UI/UX patterns.";
        }

        // Extract quality target if present
        java.util.regex.Matcher targetMatcher = java.util.regex.Pattern.compile(
                "quality target:\\s*\"([^\"]+)\"",
                java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(actionDescription);
        String targetClause = "";
        if (targetMatcher.find()) {
            targetClause = ": " + targetMatcher.group(1).trim();
        }

        // Strip known system phrases and jargon
        String cleaned = actionDescription;
        cleaned = cleaned.replaceAll("(?i)\\[Western Electric:[^\\]]+\\]", "");
        cleaned = cleaned.replaceAll("(?i)Stream\\s+'[^']+'\\s+u=[0-9\\.]+\\s+outside\\s+\\[[^\\]]+\\]\\s*\\(centerline\\s+[0-9\\.]+\\)", "");
        cleaned = cleaned.replaceAll("(?i)at epic sequence\\s*#[0-9]+", "");
        cleaned = cleaned.replaceAll("(?i)No underlying defect event carries a rootCausePatternId yet[^.]*\\.", "");
        cleaned = cleaned.replaceAll("(?i)candidate new invariant pattern[^.]*\\.", "");
        cleaned = cleaned.replaceAll("(?i)u-chart\\s+(out of control)?", "");
        cleaned = cleaned.replaceAll("(?i)Western Electric", "");
        cleaned = cleaned.replaceAll("(?i)rootCausePatternId", "");
        cleaned = cleaned.replaceAll("\\s{2,}", " ").trim();

        if (cleaned.isEmpty() || cleaned.equals(".")) {
            return "Address recurring design review feedback to meet product quality standards" + targetClause;
        }
        return "Recurring design review concerns detected: " + cleaned;
    }

    public Collection<KaizenProposal> getAllProposals() {
        return getDeduplicatedProposals(allProposals());
    }

    /**
     * Findings about the FACTORY itself - the ones stored with no projectId, because a defect in the
     * orchestrator's own code or configuration belongs to no client project.
     *
     * Deliberately a separate accessor rather than a flag on {@link #getProposalsForProject}: factory
     * scope and project scope are different types, and the operator's standing rule is that factory,
     * value-delivery and product problems are never mixed. A parameter would imply they are the same
     * kind of thing filtered differently.
     *
     * Why this was needed (measured 2026-08-17, SYSTEMIC_REPAIR_PLAN_2026-08-17 F68):
     * getProposalsForProject substitutes the ACTIVE project when asked for null and then filters to
     * exactly it, so Objects.equals(null, activeProjectId) is false and every factory-scope proposal is
     * silently removed from both /opportunities and /history. They were reachable only while no project
     * was active - i.e. only while the factory was idle. FactorySelfHealthService had correctly measured
     * the orchestrator's own database at 573 MB holding 59 MB of live data (9.6x bloat), correctly
     * escalated it via recordSystemicDefectProposal(null, "Global", ...), and the proposal was recorded
     * successfully - and no reader, human or agent, could retrieve it. The service's own javadoc calls
     * that shape "a closed loop with the closure missing"; the closure was missing one layer further on.
     */
    public Collection<KaizenProposal> getFactoryProposals() {
        List<KaizenProposalEntity> entities = null;
        try {
            entities = kaizenProposalRepository.findByProjectIdIsNull();
        } catch (Exception ignored) {
        }
        Collection<KaizenProposal> factoryProposals;
        if (entities != null && !entities.isEmpty()) {
            factoryProposals = entities.stream().map(KaizenProposalEntity::toDomain).toList();
        } else {
            factoryProposals = allProposals().stream().filter(p -> p.getProjectId() == null).toList();
        }
        return getDeduplicatedProposals(factoryProposals);
    }

    public Collection<KaizenProposal> getProposalsForProject(UUID projectId) {
        if (projectId == null) {
            projectId = sixSigmaAuditService.getActiveProjectId();
        }
        final UUID targetPid = projectId;
        Collection<KaizenProposal> projectProposals;
        if (targetPid != null) {
            List<KaizenProposalEntity> entities = null;
            try {
                entities = kaizenProposalRepository.findByProjectId(targetPid);
            } catch (Exception ignored) {
            }
            if (entities != null && !entities.isEmpty()) {
                projectProposals = entities.stream().map(KaizenProposalEntity::toDomain).toList();
            } else {
                projectProposals = allProposals().stream().filter(p -> Objects.equals(p.getProjectId(), targetPid)).toList();
            }
        } else {
            projectProposals = allProposals();
        }
        return getDeduplicatedProposals(projectProposals);
    }

    private Collection<KaizenProposal> getDeduplicatedProposals(Collection<KaizenProposal> inputProposals) {
        Instant twoHoursAgo = Instant.now().minus(2, ChronoUnit.HOURS);
        Map<String, KaizenProposal> deduplicatedMap = new LinkedHashMap<>();
        for (KaizenProposal p : inputProposals) {
            // Exclude obsolete standardized/reverted proposals older than 2 hours
            if ((p.getStatus() == KaizenProposal.ProposalStatus.STANDARDIZED || p.getStatus() == KaizenProposal.ProposalStatus.REVERTED)
                    && p.getCreatedAt() != null && p.getCreatedAt().isBefore(twoHoursAgo)) {
                continue;
            }
            String key = p.getCategory() + ":" + p.getTargetComponent();
            KaizenProposal existing = deduplicatedMap.get(key);
            if (existing == null || p.getCreatedAt().isAfter(existing.getCreatedAt())) {
                deduplicatedMap.put(key, p);
            }
        }
        return Collections.unmodifiableCollection(deduplicatedMap.values());
    }

    public KaizenProposal getProposal(String id) {
        return findProposal(id).orElse(null);
    }

    // =================================================================================================
    // Pass 6.4 — Contrastive Kaizen Experience Memory on Pareto Front (ReasoningBank + GEPA, 0 LLM tok)
    // =================================================================================================

    /**
     * Distills and persists a contrastive experience capsule ONLY when an Attempt #2+ task that
     * previously failed Blind Adversarial Judge review ({@code judge_refuted}) reaches a real
     * {@code MERGED} PR. Runs deterministically with 0 LLM tokens.
     */
    public Optional<KaizenExperienceCapsuleEntity> recordContrastiveCapsuleFromMergedRecovery(
            TaskEntity task,
            PrReviewEntity review,
            JulesSessionEntity mergedSession,
            List<JulesSessionEntity> allTaskSessions) {
        if (experienceCapsuleRepository == null || task == null || review == null || !Boolean.TRUE.equals(review.getMerged())) {
            return Optional.empty();
        }
        var payload = task.getPayload();
        int judgeRefutations = payload != null ? payload.path("judge_refutations").asInt(0) : 0;
        String lastRefutation = payload != null ? payload.path("last_judge_refutation").asText("").trim() : "";
        int attemptNumber = com.eneik.production.services.worker.agy.LocalAgyCliClient.resolveTaskAttempt(task);
        int recoveryAttempts = payload != null
                ? payload.path(com.eneik.production.services.OpsAuditorService.RECOVERY_ATTEMPTS_KEY).asInt(0)
                : 0;
        boolean isRecoveryAfterRefutation = judgeRefutations >= 1
                && !lastRefutation.isBlank()
                && (attemptNumber >= 2 || task.getRetryCount() >= 1 || recoveryAttempts >= 1);
        if (!isRecoveryAfterRefutation) {
            return Optional.empty();
        }

        if (task.getId() != null) {
            Optional<KaizenExperienceCapsuleEntity> existingForTask =
                    experienceCapsuleRepository.findFirstBySourceTaskId(task.getId());
            if (existingForTask != null && existingForTask.isPresent()) {
                return existingForTask;
            }
        }

        UUID projectId = task.getProject() != null ? task.getProject().getId() : null;
        String defectCode = classifyDefectCode(lastRefutation);
        String stackTag = detectStackTag(task.getProject(), task.getFileScope(),
                review.getDiffSummary(), task.getDescription());
        String antiPatternDigest = compactCapsuleClause(lastRefutation, 200);
        String verifiedFixRule = buildVerifiedFixRule(defectCode, task, review, antiPatternDigest);
        double tokensDelta = computeRetryTokensDelta(mergedSession, allTaskSessions);

        // Deduplicate / GEPA-evolve within the same (projectId, stackTag, defectCode) bucket
        List<String> liveStatuses = List.of(
                KaizenExperienceCapsuleEntity.STATUS_ACTIVE,
                KaizenExperienceCapsuleEntity.STATUS_PARETO_CONFIRMED);
        List<KaizenExperienceCapsuleEntity> stackCapsules =
                experienceCapsuleRepository.findByStackTagAndStatusInOrderByUtilityScoreDescCausalWitnessCountDescCreatedAtDesc(
                        stackTag, liveStatuses);
        List<KaizenExperienceCapsuleEntity> bucket = new ArrayList<>();
        if (stackCapsules != null) {
            for (KaizenExperienceCapsuleEntity c : stackCapsules) {
                if (Objects.equals(c.getProjectId(), projectId) && defectCode.equalsIgnoreCase(c.getDefectCode())) {
                    bucket.add(c);
                }
            }
        }

        String normalizedDigest = normalizeCapsuleKey(antiPatternDigest);
        for (KaizenExperienceCapsuleEntity existing : bucket) {
            if (normalizeCapsuleKey(existing.getAntiPatternDigest()).equals(normalizedDigest)) {
                existing.setCausalWitnessCount(existing.getCausalWitnessCount() + 1);
                existing.setUtilityScore(clampUnit(existing.getUtilityScore() + 0.08));
                if (verifiedFixRule.length() < existing.getVerifiedFixRule().length() || existing.getVerifiedFixRule().isBlank()) {
                    existing.setVerifiedFixRule(verifiedFixRule);
                }
                KaizenExperienceCapsuleEntity updated = experienceCapsuleRepository.save(existing);
                log.info("[KAIZEN-CAPSULE] Reinforced existing capsule {} ({}/{}, witnesses={}, q={}).",
                        updated.getId(), stackTag, defectCode, updated.getCausalWitnessCount(), updated.getUtilityScore());
                return Optional.of(updated);
            }
        }

        UUID supersedesId = null;
        if (bucket.size() >= MAX_ACTIVE_CAPSULES_PER_BUCKET) {
            KaizenExperienceCapsuleEntity weakest = bucket.stream()
                    .min(Comparator.comparingDouble(KaizenExperienceCapsuleEntity::getUtilityScore)
                            .thenComparingInt(KaizenExperienceCapsuleEntity::getCausalWitnessCount))
                    .orElse(null);
            if (weakest != null) {
                weakest.setStatus(KaizenExperienceCapsuleEntity.STATUS_SUPERSEDED);
                weakest.setResolvedAt(Instant.now());
                experienceCapsuleRepository.save(weakest);
                supersedesId = weakest.getId();
            }
        }

        SixSigmaAuditService.PhysicalKpis baselineKpis = (sixSigmaAuditService != null && projectId != null)
                ? sixSigmaAuditService.computePhysicalKpis(projectId)
                : null;

        KaizenExperienceCapsuleEntity capsule = new KaizenExperienceCapsuleEntity();
        capsule.setProjectId(projectId);
        capsule.setSourceTaskId(task.getId());
        capsule.setDefectCode(defectCode);
        capsule.setStackTag(stackTag);
        capsule.setAntiPatternDigest(antiPatternDigest);
        capsule.setVerifiedFixRule(verifiedFixRule);
        capsule.setUtilityScore(tokensDelta < 0.0 ? 0.60 : 0.55);
        capsule.setTokensDelta(tokensDelta);
        capsule.setCausalWitnessCount(1);
        capsule.setTasksObservedAfterActivation(0);
        capsule.setRequiredConfirmationTasks(DEFAULT_CONFIRMATION_TASKS);
        if (baselineKpis != null) {
            if (baselineKpis.fpyMeasured()) {
                capsule.setBaselineFpy(baselineKpis.fpy());
            }
            if (baselineKpis.tokensMeasured() && baselineKpis.tokensPerMergedTask() > 0.0) {
                capsule.setBaselineTokensPerMerged(baselineKpis.tokensPerMergedTask());
            }
        }
        capsule.setSupersedesId(supersedesId);
        capsule.setStatus(KaizenExperienceCapsuleEntity.STATUS_ACTIVE);
        capsule.setCreatedAt(Instant.now());

        KaizenExperienceCapsuleEntity saved = experienceCapsuleRepository.save(capsule);
        log.info("[KAIZEN-CAPSULE] Recorded contrastive capsule {} from merged Attempt #2 task {} ({}/{}, baselineFpy={}, baselineTok={}, supersedes={}).",
                saved.getId(), task.getId(), stackTag, defectCode,
                saved.getBaselineFpy(), saved.getBaselineTokensPerMerged(), supersedesId);
        return Optional.of(saved);
    }

    /**
     * Selects at most {@value #MAX_INJECTED_CAPSULES} active/confirmed experience capsules matching
     * the task's stack and defect class, formatted strictly within {@value #MAX_INJECTED_CAPSULE_TOKENS} tokens.
     */
    public CapsulePromptBundle selectTopCapsulesForTask(
            UUID projectId,
            String stackTag,
            Collection<String> defectCodes) {
        if (experienceCapsuleRepository == null) {
            return CapsulePromptBundle.empty();
        }
        String normalizedStack = normalizeStackTag(stackTag);
        Set<String> targetDefects = new LinkedHashSet<>();
        if (defectCodes != null) {
            for (String code : defectCodes) {
                if (code != null && !code.isBlank()) {
                    targetDefects.add(code.trim().toUpperCase(Locale.ROOT));
                }
            }
        }

        List<String> eligibleStatuses = List.of(
                KaizenExperienceCapsuleEntity.STATUS_PARETO_CONFIRMED,
                KaizenExperienceCapsuleEntity.STATUS_ACTIVE);
        List<KaizenExperienceCapsuleEntity> allLive =
                experienceCapsuleRepository.findByStatusInOrderByUtilityScoreDescCausalWitnessCountDescCreatedAtDesc(
                        eligibleStatuses);
        if (allLive == null || allLive.isEmpty()) {
            return CapsulePromptBundle.empty();
        }

        List<KaizenExperienceCapsuleEntity> eligible = new ArrayList<>();
        for (KaizenExperienceCapsuleEntity c : allLive) {
            if (c == null) {
                continue;
            }
            // Project isolation: current project or global (null) capsules only
            if (c.getProjectId() != null && projectId != null && !c.getProjectId().equals(projectId)) {
                continue;
            }
            if (c.getProjectId() != null && projectId == null) {
                continue;
            }
            // Stack isolation: exact stack match or generic fallback (never cross-stack e.g. java -> python)
            String capStack = normalizeStackTag(c.getStackTag());
            if (!capStack.equals(normalizedStack) && !"generic".equals(capStack)) {
                continue;
            }
            eligible.add(c);
        }
        if (eligible.isEmpty()) {
            return CapsulePromptBundle.empty();
        }

        eligible.sort(Comparator.comparingDouble((KaizenExperienceCapsuleEntity c) ->
                scoreCapsuleForSelection(c, normalizedStack, targetDefects)).reversed());

        List<KaizenExperienceCapsuleEntity> topCandidates = eligible.subList(
                0, Math.min(MAX_INJECTED_CAPSULES, eligible.size()));
        return formatExperienceCapsulesWithinBudget(topCandidates, MAX_INJECTED_CAPSULE_TOKENS);
    }

    /**
     * Evaluates ACTIVE capsules on the Pareto front {@code (FPY, Tokens/Merged)} once at least
     * {@code requiredConfirmationTasks} (default 3) follow-up terminal tasks have completed.
     * Any capsule that fails to strictly improve the Pareto front without degrading either axis
     * is automatically {@code REVERTED} and excluded from future task prompts.
     */
    public ParetoEvaluationSummary evaluateActiveCapsulesOnParetoFront(UUID projectId) {
        if (experienceCapsuleRepository == null) {
            return new ParetoEvaluationSummary(0, 0, 0, 0);
        }
        List<KaizenExperienceCapsuleEntity> activeCapsules = projectId != null
                ? experienceCapsuleRepository.findByProjectIdAndStatusOrderByCreatedAtDesc(
                        projectId, KaizenExperienceCapsuleEntity.STATUS_ACTIVE)
                : experienceCapsuleRepository.findByStatusOrderByCreatedAtDesc(
                        KaizenExperienceCapsuleEntity.STATUS_ACTIVE);
        if (activeCapsules == null || activeCapsules.isEmpty()) {
            return new ParetoEvaluationSummary(0, 0, 0, 0);
        }

        int evaluated = 0;
        int confirmed = 0;
        int reverted = 0;
        int pending = 0;

        for (KaizenExperienceCapsuleEntity capsule : activeCapsules) {
            if (capsule == null || !KaizenExperienceCapsuleEntity.STATUS_ACTIVE.equals(capsule.getStatus())) {
                continue;
            }
            evaluated++;
            UUID capsuleProjectId = capsule.getProjectId() != null
                    ? capsule.getProjectId()
                    : (projectId != null ? projectId : (sixSigmaAuditService != null ? sixSigmaAuditService.getActiveProjectId() : null));

            List<TaskEntity> observedTasks = findPostCapsuleObservedTasks(capsule, capsuleProjectId);
            int observed = observedTasks.size();
            capsule.setTasksObservedAfterActivation(observed);
            int required = Math.max(1, capsule.getRequiredConfirmationTasks());
            if (observed < required) {
                experienceCapsuleRepository.save(capsule);
                pending++;
                log.info("[KAIZEN-CAPSULE][PARETO-PENDING] Capsule {} ({}/{}) awaits confirmation ({}/{} tagged follow-up tasks).",
                        capsule.getId(), capsule.getStackTag(), capsule.getDefectCode(), observed, required);
                continue;
            }

            SixSigmaAuditService.PhysicalKpis postKpis = computePostCapsuleWindowKpis(capsuleProjectId, observedTasks);
            boolean improved = isParetoFrontImproved(
                    capsule.getBaselineFpy(),
                    capsule.getBaselineTokensPerMerged(),
                    postKpis);

            if (postKpis != null) {
                if (postKpis.fpyMeasured()) {
                    capsule.setPostFpy(postKpis.fpy());
                }
                if (postKpis.tokensMeasured() && postKpis.tokensPerMergedTask() > 0.0) {
                    capsule.setPostTokensPerMerged(postKpis.tokensPerMergedTask());
                    if (capsule.getBaselineTokensPerMerged() != null && capsule.getBaselineTokensPerMerged() > 0.0) {
                        capsule.setTokensDelta(postKpis.tokensPerMergedTask() - capsule.getBaselineTokensPerMerged());
                    }
                }
            }
            capsule.setResolvedAt(Instant.now());

            if (improved) {
                capsule.setStatus(KaizenExperienceCapsuleEntity.STATUS_PARETO_CONFIRMED);
                capsule.setUtilityScore(clampUnit(capsule.getUtilityScore() + 0.15));
                capsule.setCausalWitnessCount(capsule.getCausalWitnessCount() + 1);
                experienceCapsuleRepository.save(capsule);
                confirmed++;
                log.info("[KAIZEN-CAPSULE][PARETO-CONFIRMED] Capsule {} ({}/{}) improved Pareto front (FPY {} -> {}, Tok/Merged {} -> {}).",
                        capsule.getId(), capsule.getStackTag(), capsule.getDefectCode(),
                        capsule.getBaselineFpy(), capsule.getPostFpy(),
                        capsule.getBaselineTokensPerMerged(), capsule.getPostTokensPerMerged());
            } else {
                capsule.setStatus(KaizenExperienceCapsuleEntity.STATUS_REVERTED);
                capsule.setUtilityScore(clampUnit(capsule.getUtilityScore() - 0.30));
                experienceCapsuleRepository.save(capsule);
                reverted++;
                if (defectJournalService != null) {
                    defectJournalService.recordDefect(
                            capsuleProjectId, null, null, "D014",
                            "MEDIUM", "KAIZEN_CAPSULE", capsule.getStackTag() + "/" + capsule.getDefectCode(),
                            "KAIZEN_CAPSULE_PARETO_REVERTED",
                            "Auto-reverted experience capsule " + capsule.getId()
                                    + " after " + observed + " follow-up tasks without Pareto improvement"
                                    + " (FPY " + capsule.getBaselineFpy() + " -> " + capsule.getPostFpy()
                                    + ", Tok " + capsule.getBaselineTokensPerMerged() + " -> " + capsule.getPostTokensPerMerged() + ")",
                            capsule.getPostFpy() != null ? capsule.getPostFpy() : 0.0);
                }
                log.warn("[KAIZEN-CAPSULE][PARETO-REVERTED] Auto-reverted capsule {} ({}/{}) after {} tasks: no Pareto improvement (FPY {} -> {}, Tok/Merged {} -> {}).",
                        capsule.getId(), capsule.getStackTag(), capsule.getDefectCode(), observed,
                        capsule.getBaselineFpy(), capsule.getPostFpy(),
                        capsule.getBaselineTokensPerMerged(), capsule.getPostTokensPerMerged());
            }
        }

        return new ParetoEvaluationSummary(evaluated, confirmed, reverted, pending);
    }

    public List<KaizenExperienceCapsuleEntity> getExperienceCapsules(UUID projectId, String stackTag) {
        if (experienceCapsuleRepository == null) {
            return List.of();
        }
        List<KaizenExperienceCapsuleEntity> base = projectId != null
                ? experienceCapsuleRepository.findByProjectIdOrderByUtilityScoreDescCreatedAtDesc(projectId)
                : experienceCapsuleRepository.findAllByOrderByUtilityScoreDescCreatedAtDesc();
        if (base == null || base.isEmpty()) {
            return List.of();
        }
        if (stackTag == null || stackTag.isBlank()) {
            return base;
        }
        String normalized = normalizeStackTag(stackTag);
        return base.stream()
                .filter(c -> c != null && normalized.equals(normalizeStackTag(c.getStackTag())))
                .toList();
    }

    /**
     * Pure Pareto dominance check on {@code (FPY ↑, Tokens/Merged ↓)}:
     * requires non-degradation on both axes AND strict improvement on at least one axis.
     */
    public static boolean isParetoFrontImproved(
            Double baselineFpy,
            Double baselineTokensPerMerged,
            SixSigmaAuditService.PhysicalKpis postKpis) {
        if (postKpis == null || !postKpis.fpyMeasured()) {
            return false;
        }
        double postFpy = postKpis.fpy();
        boolean postHasTokens = postKpis.tokensMeasured() && postKpis.tokensPerMergedTask() > 0.0;
        double postTokens = postKpis.tokensPerMergedTask();

        boolean hasBaselineFpy = baselineFpy != null;
        boolean hasBaselineTokens = baselineTokensPerMerged != null && baselineTokensPerMerged > 0.0;

        if (!hasBaselineFpy && !hasBaselineTokens) {
            boolean tokenHealthy = !postHasTokens || postTokens <= 350_000.0;
            return postFpy >= 0.50 && tokenHealthy;
        }

        boolean fpyNotWorse = !hasBaselineFpy || (postFpy >= baselineFpy - PARETO_EPSILON);
        boolean tokensNotWorse = !hasBaselineTokens || !postHasTokens
                || (postTokens <= baselineTokensPerMerged + PARETO_EPSILON);
        if (!fpyNotWorse || !tokensNotWorse) {
            return false;
        }

        boolean fpyStrictlyImproved = hasBaselineFpy
                ? (postFpy > baselineFpy + PARETO_EPSILON)
                : (postFpy >= 0.50);
        boolean tokensStrictlyImproved = hasBaselineTokens && postHasTokens
                && (postTokens < baselineTokensPerMerged - PARETO_EPSILON);
        return fpyStrictlyImproved || tokensStrictlyImproved;
    }

    /**
     * Pass 6.6: Selects ONLY real product follow-up tasks explicitly tagged with this capsule's ID in
     * {@code payload.kaizen_capsule_ids} after {@code capsule.createdAt}, including {@link TaskStatus#blocked}
     * (e.g. {@code blocked_escalation} after 2 failed attempts) as negative outcomes so toxic capsules
     * cannot hide in non-terminal blocked state, while service tasks (wishlistCompiler/carrier) and
     * untagged tasks never pollute the 3-task evaluation window.
     */
    private List<TaskEntity> findPostCapsuleObservedTasks(KaizenExperienceCapsuleEntity capsule, UUID projectId) {
        if (capsule == null || capsule.getId() == null || capsule.getCreatedAt() == null) {
            return List.of();
        }
        List<TaskEntity> candidates = projectId != null
                ? taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId)
                : taskRepository.findByStatusIn(List.of(
                        TaskStatus.done, TaskStatus.failed, TaskStatus.spike_completed, TaskStatus.blocked));
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        String capsuleIdStr = capsule.getId().toString();
        List<TaskEntity> observed = new ArrayList<>();
        for (TaskEntity t : candidates) {
            if (t == null || t.isBaselineArchived()) {
                continue;
            }
            if (capsule.getSourceTaskId() != null && capsule.getSourceTaskId().equals(t.getId())) {
                continue;
            }
            TaskStatus st = t.getStatus();
            boolean isObservedOutcome = t.isTerminal() || st == TaskStatus.blocked;
            if (!isObservedOutcome) {
                continue;
            }
            if (isServiceOrNonProductTask(t)) {
                continue;
            }
            if (!isTaskTaggedWithCapsule(t, capsuleIdStr)) {
                continue;
            }
            Instant ts = t.getUpdatedAt() != null ? t.getUpdatedAt() : t.getCreatedAt();
            if (ts == null || !ts.isBefore(capsule.getCreatedAt())) {
                observed.add(t);
            }
        }
        return observed;
    }

    private static boolean isTaskTaggedWithCapsule(TaskEntity task, String capsuleIdStr) {
        if (task == null || capsuleIdStr == null || task.getPayload() == null) {
            return false;
        }
        var idsNode = task.getPayload().path("kaizen_capsule_ids");
        if (!idsNode.isArray()) {
            return false;
        }
        for (var n : idsNode) {
            if (capsuleIdStr.equals(n.asText())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isServiceOrNonProductTask(TaskEntity task) {
        if (task == null) {
            return true;
        }
        if (task.getRole() != null && task.getRole().getTag() != null) {
            String roleTag = task.getRole().getTag().trim().toLowerCase(Locale.ROOT);
            if (roleTag.contains("wishlistcompiler") || roleTag.contains("carrier")
                    || roleTag.equals("system") || roleTag.equals("orchestrator")) {
                return true;
            }
        }
        String title = task.getTitle() != null ? task.getTitle().trim().toLowerCase(Locale.ROOT) : "";
        return title.startsWith("[carrier]") || title.startsWith("wishlistcompiler:");
    }

    /**
     * Computes windowed PhysicalKpis strictly over the capsule's tagged post-activation tasks
     * (never diluted by cumulative project history before capsule activation), counting
     * {@link TaskStatus#blocked} tasks in the FPY denominator as failed outcomes.
     */
    private SixSigmaAuditService.PhysicalKpis computePostCapsuleWindowKpis(UUID projectId, List<TaskEntity> observedTasks) {
        if (observedTasks == null || observedTasks.isEmpty()) {
            return null;
        }
        long blockedCount = observedTasks.stream()
                .filter(t -> t != null && t.getStatus() == TaskStatus.blocked)
                .count();

        SixSigmaAuditService.PhysicalKpis windowKpis = sixSigmaAuditService != null
                ? sixSigmaAuditService.computePhysicalKpisFromEntities(projectId, observedTasks, 0L)
                : null;

        if (windowKpis == null) {
            long doneFirstPass = observedTasks.stream()
                    .filter(t -> t != null
                            && (t.getStatus() == TaskStatus.done || t.getStatus() == TaskStatus.spike_completed)
                            && t.getRetryCount() == 0
                            && !t.deliveryRefuted())
                    .count();
            long denom = observedTasks.size();
            double fpy = denom > 0 ? (double) doneFirstPass / denom : 0.0;
            return new SixSigmaAuditService.PhysicalKpis(
                    projectId, fpy, fpy * 100.0, doneFirstPass, denom, denom > 0,
                    0.0, 0L, 0L, 0L, false,
                    0.0, 0.0, 0L, false, 0L);
        }

        if (blockedCount == 0L) {
            return windowKpis;
        }

        long adjustedDenom = windowKpis.terminalSampleSize() + blockedCount;
        double adjustedFpy = adjustedDenom > 0 ? (double) windowKpis.firstPassSuccessCount() / adjustedDenom : 0.0;
        return new SixSigmaAuditService.PhysicalKpis(
                windowKpis.projectId(),
                adjustedFpy,
                adjustedFpy * 100.0,
                windowKpis.firstPassSuccessCount(),
                adjustedDenom,
                adjustedDenom > 0,
                windowKpis.tokensPerMergedTask(),
                windowKpis.totalBillableTokens(),
                windowKpis.totalCachedTokens(),
                windowKpis.mergedTasksCount(),
                windowKpis.tokensMeasured(),
                windowKpis.postMergeRefutationRate(),
                windowKpis.postMergeRefutationPercent(),
                windowKpis.refutedMergedCount(),
                windowKpis.refutationMeasured(),
                windowKpis.archivedBaselineTasksExcluded()
        );
    }

    private static double scoreCapsuleForSelection(
            KaizenExperienceCapsuleEntity capsule,
            String normalizedStack,
            Set<String> targetDefects) {
        double score = 0.0;
        String capStack = normalizeStackTag(capsule.getStackTag());
        score += capStack.equals(normalizedStack) ? 3.0 : 0.5;
        if (!targetDefects.isEmpty() && capsule.getDefectCode() != null
                && targetDefects.contains(capsule.getDefectCode().trim().toUpperCase(Locale.ROOT))) {
            score += 2.5;
        }
        score += KaizenExperienceCapsuleEntity.STATUS_PARETO_CONFIRMED.equals(capsule.getStatus()) ? 1.5 : 0.5;
        score += clampUnit(capsule.getUtilityScore()) * 2.0;
        score += Math.min(Math.max(1, capsule.getCausalWitnessCount()), 5) * 0.25;
        if (capsule.getTokensDelta() < 0.0) {
            score += 0.30;
        }
        return score;
    }

    static CapsulePromptBundle formatExperienceCapsulesWithinBudget(
            List<KaizenExperienceCapsuleEntity> candidates,
            int maxTokens) {
        if (candidates == null || candidates.isEmpty() || maxTokens <= 0) {
            return CapsulePromptBundle.empty();
        }
        String header = "Kaizen Experience Capsules (verified contrastive fixes, <= " + maxTokens + " tok):\n";
        List<UUID> selectedIds = new ArrayList<>();
        StringBuilder sb = new StringBuilder(header);
        int maxLines = Math.min(MAX_INJECTED_CAPSULES, candidates.size());
        int perCapsuleCharBudget = 220;

        for (int i = 0; i < maxLines; i++) {
            KaizenExperienceCapsuleEntity c = candidates.get(i);
            String line = renderCapsuleLine(c, perCapsuleCharBudget);
            if (estimateTokenCount(sb + line) <= maxTokens) {
                sb.append(line);
                if (c.getId() != null) {
                    selectedIds.add(c.getId());
                }
            } else {
                // Shrink clause length to fit remaining token budget cleanly
                String compactLine = renderCapsuleLine(c, 110);
                if (estimateTokenCount(sb + compactLine) <= maxTokens) {
                    sb.append(compactLine);
                    if (c.getId() != null) {
                        selectedIds.add(c.getId());
                    }
                } else {
                    break;
                }
            }
        }
        if (selectedIds.isEmpty()) {
            return CapsulePromptBundle.empty();
        }
        String block = sb.toString().trim();
        int tokens = estimateTokenCount(block);
        return new CapsulePromptBundle(List.copyOf(selectedIds), block, tokens);
    }

    private static String renderCapsuleLine(KaizenExperienceCapsuleEntity c, int clauseLimit) {
        int half = Math.max(40, clauseLimit / 2);
        String anti = compactCapsuleClause(c.getAntiPatternDigest(), half);
        String fix = compactCapsuleClause(c.getVerifiedFixRule(), half);
        return "- [" + c.getDefectCode() + "/" + c.getStackTag() + "] Avoid: " + anti + " -> Fix: " + fix + "\n";
    }

    /**
     * Conservative deterministic token estimator (covers both ASCII and Cyrillic text safely):
     * uses {@code max(ceil(chars / 3.5), words * 1.3)} so injected blocks never breach 180 real tokens.
     */
    public static int estimateTokenCount(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        int byChars = (int) Math.ceil(text.length() / 3.5);
        int words = text.trim().split("\\s+").length;
        int byWords = (int) Math.ceil(words * 1.3);
        return Math.max(byChars, byWords);
    }

    public static String classifyDefectCode(String refutationReason) {
        String lower = refutationReason == null ? "" : refutationReason.toLowerCase(Locale.ROOT);
        if (lower.contains("tautolog") || lower.contains("mutant") || lower.contains("zero_tests")
                || lower.contains("fake test") || lower.contains("untested") || lower.contains("assertion")) {
            return "D008";
        }
        if (lower.contains("read_only_test_lock") || lower.contains("namespace")
                || lower.contains("file_scope") || lower.contains("out of scope") || lower.contains("boundary")) {
            return "D006";
        }
        if (lower.contains("contract") || lower.contains("schema") || lower.contains("migration")
                || lower.contains("endpoint") || lower.contains("status code") || lower.contains("http 5")) {
            return "D003";
        }
        if (lower.contains("lineage") || lower.contains("brief") || lower.contains("invented")
                || lower.contains("gqm") || lower.contains("fabricat")) {
            return "D010";
        }
        if (lower.contains("runtime") || lower.contains("docker") || lower.contains("ci ")
                || lower.contains("healthcheck") || lower.contains("python:3.11")) {
            return "D013";
        }
        if (lower.contains("state") || lower.contains("status") || lower.contains("transition")
                || lower.contains("race") || lower.contains("concurrent")) {
            return "D002";
        }
        if (lower.contains("token") || lower.contains("bloat") || lower.contains("excessive")) {
            return "D014";
        }
        return "D001";
    }

    public static String detectStackTag(ProjectEntity project, String fileScopeJson, String diffSummary, String description) {
        String combined = ((fileScopeJson != null ? fileScopeJson : "") + " "
                + (diffSummary != null ? diffSummary : "") + " "
                + (description != null ? description : "")).toLowerCase(Locale.ROOT);
        if (combined.contains(".py") || combined.contains("pytest") || combined.contains("fastapi")
                || combined.contains("unittest") || combined.contains("python")) {
            return "python";
        }
        if (combined.contains(".java") || combined.contains("pom.xml") || combined.contains("spring")
                || combined.contains("mvn ")) {
            return "java";
        }
        if (combined.contains(".ts") || combined.contains(".tsx") || combined.contains(".js")
                || combined.contains(".svelte") || combined.contains("package.json") || combined.contains("vitest")) {
            return "node";
        }
        if (combined.contains(".sql") || combined.contains("flyway")) {
            return "sql";
        }
        if (project != null && project.getWorkspacePath() != null) {
            java.io.File ws = new java.io.File(project.getWorkspacePath());
            if (new java.io.File(ws, "pyproject.toml").exists() || new java.io.File(ws, "requirements.txt").exists()) {
                return "python";
            }
            if (new java.io.File(ws, "pom.xml").exists()) {
                return "java";
            }
            if (new java.io.File(ws, "package.json").exists()) {
                return "node";
            }
        }
        return "generic";
    }

    public static String normalizeStackTag(String raw) {
        if (raw == null || raw.isBlank()) {
            return "generic";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("py")) return "python";
        if (lower.contains("java") || lower.contains("spring") || lower.contains("maven")) return "java";
        if (lower.contains("node") || lower.contains("ts") || lower.contains("js") || lower.contains("next") || lower.contains("svelte")) return "node";
        if (lower.contains("sql") || lower.contains("flyway")) return "sql";
        return lower;
    }

    private static String buildVerifiedFixRule(
            String defectCode,
            TaskEntity task,
            PrReviewEntity review,
            String antiPatternDigest) {
        String diffHint = review != null && review.getDiffSummary() != null
                ? review.getDiffSummary().replaceAll("\\s+", " ").trim()
                : "";
        if (diffHint.startsWith(PrReviewEntity.REJECTION_PREFIX)) {
            diffHint = "";
        }
        String baseRule = switch (defectCode) {
            case "D008" -> "Write behavior-asserting tests that fail on logic mutations and execute non-zero test cases";
            case "D006" -> "Keep changes strictly inside declared fileScope and never weaken/delete existing HEAD tests";
            case "D003" -> "Match declared HTTP/API/SQL contract and return 4xx (never 5xx) on invalid boundary inputs";
            case "D010" -> "Implement only requirements explicitly grounded in LineageEnvelope without invented extras";
            case "D013" -> "Verify runtime/Docker/CI toolchain versions match the project brief and pass clean startup";
            case "D002" -> "Guard terminal state transitions atomically and verify edge-case state invariants";
            default -> "Keep diff minimal, brief-aligned, and verified by targeted failing-to-passing tests";
        };
        String combined = !diffHint.isBlank()
                ? baseRule + "; verified via: " + compactCapsuleClause(diffHint, 90)
                : baseRule;
        return compactCapsuleClause(combined, 200);
    }

    private static double computeRetryTokensDelta(
            JulesSessionEntity mergedSession,
            List<JulesSessionEntity> allTaskSessions) {
        long attempt2Tokens = sessionBillableTokens(mergedSession);
        if (attempt2Tokens <= 0L || allTaskSessions == null || allTaskSessions.size() < 2) {
            return 0.0;
        }
        long attempt1Tokens = 0L;
        for (JulesSessionEntity s : allTaskSessions) {
            if (s == null || (mergedSession != null && Objects.equals(s.getId(), mergedSession.getId()))) {
                continue;
            }
            long t = sessionBillableTokens(s);
            if (t > 0L) {
                attempt1Tokens = Math.max(attempt1Tokens, t);
            }
        }
        if (attempt1Tokens <= 0L) {
            return 0.0;
        }
        return (double) (attempt2Tokens - attempt1Tokens);
    }

    private static long sessionBillableTokens(JulesSessionEntity session) {
        if (session == null) {
            return 0L;
        }
        long p = session.getPromptTokens() != null ? session.getPromptTokens() : 0L;
        long c = session.getCompletionTokens() != null ? session.getCompletionTokens() : 0L;
        return Math.max(0L, p + c);
    }

    private static String compactCapsuleClause(String text, int maxChars) {
        if (text == null || text.isBlank()) {
            return "unspecified";
        }
        String clean = text.replaceAll("[\\r\\n]+", " ").replaceAll("\\s{2,}", " ").trim();
        if (clean.length() <= maxChars) {
            return clean;
        }
        return clean.substring(0, Math.max(12, maxChars - 3)).trim() + "...";
    }

    private static String normalizeCapsuleKey(String text) {
        if (text == null) {
            return "";
        }
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-zа-я0-9]+", " ").trim();
    }

    private static double clampUnit(double value) {
        return Math.max(0.0, Math.min(1.0, Math.round(value * 1000.0) / 1000.0));
    }
}
