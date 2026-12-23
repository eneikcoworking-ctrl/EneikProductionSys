package com.eneik.production.controllers.audit;

import com.eneik.production.services.audit.BaselineArchivalService;
import com.eneik.production.services.audit.SixSigmaAuditService;
import com.eneik.production.services.quality.ProcessControlService;
import com.eneik.production.toc.service.TocSentinelService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import java.util.UUID;

/**
 * REST Controller for System Quality & Operational Audit.
 * Provides endpoints for 6 Sigma quality audits and combined TOC operational audits.
 */
@RestController
@RequestMapping("/api/audit")
public class SystemAuditController {

    private final SixSigmaAuditService sixSigmaAuditService;
    private final TocSentinelService tocSentinelService;

    @Autowired(required = false)
    private ProcessControlService processControlService;

    @Autowired(required = false)
    private BaselineArchivalService baselineArchivalService;

    public SystemAuditController(SixSigmaAuditService sixSigmaAuditService,
                                 TocSentinelService tocSentinelService) {
        this.sixSigmaAuditService = sixSigmaAuditService;
        this.tocSentinelService = tocSentinelService;
    }

    // 2026-08-04 (3-layer Factory/Delivery/Product model): layer defaults to "delivery" - the pre-existing
    // whole-project flat aggregate, unchanged shape, for backward compatibility with any existing caller
    // that never sent this param. "factory" and "product" are the two new, honestly distinct numbers -
    // see SixSigmaAuditService.calculateFullSixSigmaAudit/calculateProductLayerSixSigmaAudit's own
    // javadoc for exactly what each one counts and why they're allowed to legitimately differ.
    @GetMapping("/six-sigma")
    public ResponseEntity<SixSigmaAuditService.SixSigmaAuditReport> getSixSigmaAudit(
            @RequestParam(name = "projectId", required = false) String projectId,
            @RequestParam(name = "layer", required = false, defaultValue = "delivery") String layer) {
        UUID pId = (projectId != null && !projectId.isBlank() && !"null".equalsIgnoreCase(projectId.trim()))
                ? UUID.fromString(projectId.trim())
                : sixSigmaAuditService.getActiveProjectId();
        return switch (layer.toLowerCase(java.util.Locale.ROOT)) {
            case "factory" -> ResponseEntity.ok(sixSigmaAuditService.calculateFullSixSigmaAudit());
            case "product" -> ResponseEntity.ok(sixSigmaAuditService.calculateProductLayerSixSigmaAudit(pId));
            default -> ResponseEntity.ok(sixSigmaAuditService.calculateDeliverySixSigmaAudit(pId));
        };
    }

    @GetMapping("/six-sigma/project/{projectId}")
    public ResponseEntity<SixSigmaAuditService.SixSigmaAuditReport> getProjectSixSigmaAudit(
            @PathVariable String projectId) {
        UUID pId = (projectId != null && !projectId.isBlank()) ? UUID.fromString(projectId.trim()) : null;
        return ResponseEntity.ok(sixSigmaAuditService.calculateDeliverySixSigmaAudit(pId));
    }

    @GetMapping("/full")
    public ResponseEntity<Map<String, Object>> getFullSystemAudit() {
        var sixSigma = sixSigmaAuditService.calculateFullSixSigmaAudit();
        var dbrStatus = tocSentinelService.getDbrStatus();
        var anomalies = tocSentinelService.getRecentAnomalies();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("auditTimestamp", Instant.now());
        result.put("sixSigmaQualityAudit", sixSigma);
        result.put("tocOperationalStatus", dbrStatus);
        result.put("recentExecutionAnomalies", anomalies);
        result.put("systemHealthSummary", Map.of(
                "sigmaLevel", sixSigma.sigmaLevel(),
                "qualityTier", sixSigma.qualityTier(),
                "overallDpmo", sixSigma.dpmo(),
                "firstTimeYieldPercent", sixSigma.yieldRatePercent(),
                "primaryConstraintNode", dbrStatus.primaryConstraintNode(),
                "ropeThrottlingActive", dbrStatus.ropeThrottlingActive()
        ));

        return ResponseEntity.ok(result);
    }

    /** Pass 4: 3 physical KPIs + SPC line-stop status. */
    @GetMapping("/spc-status")
    public ResponseEntity<Map<String, Object>> getSpcStatus(
            @RequestParam(name = "projectId", required = false) String projectId) {
        UUID pId = (projectId != null && !projectId.isBlank() && !"null".equalsIgnoreCase(projectId.trim()))
                ? UUID.fromString(projectId.trim())
                : sixSigmaAuditService.getActiveProjectId();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", pId);
        if (processControlService != null) {
            var decision = processControlService.evaluatePhysicalKpiControl(pId, false);
            var conformal = processControlService.computeDerivedConformalCutoff(pId);
            out.put("lineStopRequired", decision.lineStopRequired());
            out.put("summaryReason", decision.summaryReason());
            out.put("physicalKpis", decision.physicalKpis());
            out.put("breaches", decision.breaches());
            out.put("controlLimits", decision.controlLimits());
            out.put("conformalCutoff", conformal);
            out.put("evaluatedAt", decision.evaluatedAt());
        } else {
            out.put("lineStopRequired", false);
            out.put("physicalKpis", sixSigmaAuditService.computePhysicalKpis(pId));
            out.put("breaches", java.util.List.of());
            out.put("evaluatedAt", Instant.now());
        }
        return ResponseEntity.ok(out);
    }

    /** Pass 4: Historical pre-redesign baseline summary. */
    @GetMapping("/baseline")
    public ResponseEntity<Map<String, Object>> getBaselineSummary(
            @RequestParam(name = "projectId", required = false) String projectId) {
        UUID pId = (projectId != null && !projectId.isBlank() && !"null".equalsIgnoreCase(projectId.trim()))
                ? UUID.fromString(projectId.trim())
                : null;
        if (baselineArchivalService == null) {
            return ResponseEntity.ok(Map.of("status", "unavailable"));
        }
        return ResponseEntity.ok(baselineArchivalService.getBaselineSummary(pId));
    }

    /** Pass 4: Trigger archival of legacy pre-redesign failed/Recovery tasks into immutable baseline snapshot. */
    @PostMapping("/baseline/archive-pre-redesign")
    public ResponseEntity<BaselineArchivalService.ArchivalResult> archivePreRedesignBaseline(
            @RequestParam(name = "projectId", required = false) String projectId,
            @RequestParam(name = "notes", required = false) String notes) {
        UUID pId = (projectId != null && !projectId.isBlank() && !"null".equalsIgnoreCase(projectId.trim()))
                ? UUID.fromString(projectId.trim())
                : null;
        return ResponseEntity.ok(baselineArchivalService.archiveLegacyTail(
                pId, "pre-redesign", BaselineArchivalService.DEFAULT_REDESIGN_CUTOVER, notes));
    }
}
