package com.eneik.production.kaizen.service;

import com.eneik.production.kaizen.model.DefectJournalEntity;
import com.eneik.production.kaizen.repository.DefectJournalRepository;
import com.eneik.production.models.persistence.EvidenceNodeEntity;
import com.eneik.production.repositories.EvidenceNodeRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Defect Journal Service - Silent under-the-hood telemetry collector for all system anomalies,
 * queue stalls, Six Sigma DPMO spikes, and TOC Sentinel events.
 */
@Service
public class DefectJournalService {

    private static final Logger log = LoggerFactory.getLogger(DefectJournalService.class);

    private final DefectJournalRepository defectJournalRepository;
    private final EvidenceNodeRepository evidenceNodeRepository;

    public DefectJournalService(DefectJournalRepository defectJournalRepository,
                                 EvidenceNodeRepository evidenceNodeRepository) {
        this.defectJournalRepository = defectJournalRepository;
        this.evidenceNodeRepository = evidenceNodeRepository;
        log.info("[DEFECT-JOURNAL] Under-the-hood Defect Journal Service initialized.");
    }

    public DefectJournalEntity recordDefect(UUID projectId, String severity, String category,
                                             String sourceComponent, String defectType,
                                             String description, Double metricValue) {
        return recordDefect(projectId, null, null, severity, category, sourceComponent, defectType,
                description, metricValue);
    }

    // 2026-08-01: featureId (u-chart subgroup) + rootCausePatternId (charter pattern 1-12, or null pending
    // triage) - see DefectJournalEntity's own doc comment for why both exist.
    public DefectJournalEntity recordDefect(UUID projectId, UUID featureId, Integer rootCausePatternId,
                                             String severity, String category, String sourceComponent,
                                             String defectType, String description, Double metricValue) {
        return recordDefect(projectId, featureId, rootCausePatternId, inferDefectCode(category, defectType, rootCausePatternId),
                severity, category, sourceComponent, defectType, description, metricValue);
    }

    /**
     * Pass 4: Records a defect classified with an explicit BARCAN-TAG defect code ({@code D001..D015}).
     */
    public DefectJournalEntity recordDefect(UUID projectId, UUID featureId, Integer rootCausePatternId,
                                             String defectCode, String severity, String category,
                                             String sourceComponent, String defectType,
                                             String description, Double metricValue) {
        DefectJournalEntity defect = new DefectJournalEntity(
                projectId, featureId, rootCausePatternId, severity, category, sourceComponent, defectType,
                description, metricValue
        );
        defect.setDefectCode(defectCode != null && !defectCode.isBlank()
                ? defectCode.trim().toUpperCase(java.util.Locale.ROOT)
                : inferDefectCode(category, defectType, rootCausePatternId));
        DefectJournalEntity saved = defectJournalRepository.save(defect);
        log.debug("[DEFECT-RECORDED] Under-the-hood defect stored: [{}|{}] {} - {}",
                defect.getDefectCode(), category, sourceComponent, description);
        if (rootCausePatternId != null) {
            EvidenceNodeEntity node = new EvidenceNodeEntity();
            node.setProjectId(projectId);
            node.setFeatureId(featureId);
            node.setPolarity(EvidenceNodeEntity.Polarity.NEGATIVE_FINDING);
            node.setSummaryText("Charter pattern #" + rootCausePatternId + " [" + defect.getDefectCode() + "] ("
                    + category + "/" + sourceComponent + "): " + description);
            node.setDefectJournalId(saved.getId());
            evidenceNodeRepository.save(node);
        }
        return saved;
    }

    /**
     * Deterministic mapping of category/defectType/charter pattern to BARCAN-TAG defect codes {@code D001..D015}.
     */
    public static String inferDefectCode(String category, String defectType, Integer rootCausePatternId) {
        String cat = category == null ? "" : category.toUpperCase(java.util.Locale.ROOT);
        String type = defectType == null ? "" : defectType.toUpperCase(java.util.Locale.ROOT);
        if (type.contains("POST_MERGE_REFUTATION") || type.contains("FALSIFICATION") || type.contains("ZERO_TESTS")) {
            return "D008"; // Popper falsification failure
        }
        if (type.contains("TOKEN") || type.contains("BUDGET") || type.contains("QUOTA") || type.contains("STALE_QUEUE")
                || cat.contains("WASTE") || cat.contains("SPEED")) {
            return "D014"; // Resource/waste/budget overrun
        }
        if (type.contains("DBR_BUFFER") || cat.contains("BUFFER")) {
            return "D011"; // Constraint/supervenience mismatch
        }
        if (type.contains("BELNAP") || type.contains("UNDECIDABLE") || type.contains("NEITHER")) {
            return "D012"; // Belnap truth-status gap
        }
        if (type.contains("SCOPE") || type.contains("NAMESPACE") || type.contains("PROHIBITION")) {
            return "D006"; // Raz deontic prohibition violation
        }
        if (type.contains("FPY") || type.contains("DPMO") || cat.contains("DEFECT_ELIMINATION")) {
            return "D010"; // Goldman reliability chain degradation
        }
        if (rootCausePatternId != null) {
            return switch (rootCausePatternId) {
                case 1, 2, 3, 4 -> "D005";
                case 5, 13 -> "D004";
                case 6 -> "D002";
                case 7, 8, 9 -> "D010";
                case 10, 11 -> "D006";
                case 12, 16 -> "D008";
                case 14, 15 -> "D007";
                default -> "D001";
            };
        }
        return "D001";
    }

    /**
     * Categories reserved for institutional fact / audit records rather than system defects.
     * Readers of defects (Kaizen, Pareto, OperationalTrust) exclude these to prevent category errors (GILBERT_RAYL_03 / D002).
     */
    public static final java.util.Set<String> NON_DEFECT_AUDIT_CATEGORIES = java.util.Set.of(
            "INSTITUTIONAL_AUDIT",
            "ACCOUNT_LIFECYCLE_AUDIT",
            "ACCOUNT_RECOVERY",
            "AUDIT_TRAIL"
    );

    public DefectJournalEntity recordInstitutionalAudit(String sourceComponent, String ruleName,
                                                        String description, Double metricValue) {
        return recordInstitutionalAudit(null, sourceComponent, ruleName, description, metricValue);
    }

    public DefectJournalEntity recordInstitutionalAudit(UUID projectId, String sourceComponent, String ruleName,
                                                        String description, Double metricValue) {
        DefectJournalEntity audit = new DefectJournalEntity(
                projectId, "INFO", "INSTITUTIONAL_AUDIT", sourceComponent,
                ruleName, description, metricValue
        );
        DefectJournalEntity saved = defectJournalRepository.save(audit);
        log.info("[INSTITUTIONAL-AUDIT] Rule '{}' recorded for '{}' (project: {}): {}", ruleName, sourceComponent, projectId, description);
        return saved;
    }

    public List<DefectJournalEntity> getInstitutionalAudits(String ruleName) {
        return defectJournalRepository.findByDefectTypeOrderByCreatedAtDesc(ruleName);
    }

    public List<DefectJournalEntity> getDefectsInWindow(UUID projectId, int windowHours) {
        Instant fromTime = Instant.now().minus(windowHours, ChronoUnit.HOURS);
        List<DefectJournalEntity> raw = (projectId != null)
                ? defectJournalRepository.findByProjectIdAndCreatedAtAfter(projectId, fromTime)
                : defectJournalRepository.findByCreatedAtAfter(fromTime);
        return raw.stream()
                .filter(d -> !NON_DEFECT_AUDIT_CATEGORIES.contains(d.getCategory()))
                .toList();
    }
}
