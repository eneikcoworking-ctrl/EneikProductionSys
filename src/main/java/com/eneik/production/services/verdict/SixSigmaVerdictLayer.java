package com.eneik.production.services.verdict;

import com.eneik.production.services.quality.ProcessControlService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Process quality layer reconciled against the 3 physical KPIs (FPY, Tokens/Merged Task,
 * Post-Merge Refutation Rate) and declared SPC control bounds (Pass 4).
 *
 * <ul>
 *   <li>No post-redesign KPI observations yet => {@link Verdict#ABSTAIN} (honest Belnap NEITHER).</li>
 *   <li>Any physical KPI breaches SPC limits => {@link Verdict#WITHHOLD} ({@code SPC_LINE_STOP}).</li>
 *   <li>Measured physical KPIs within SPC limits => {@link Verdict#PERMIT}.</li>
 * </ul>
 */
@Component
public class SixSigmaVerdictLayer implements VerdictLayer {

    static final String PROPOSITION_QUALITY = "process defect density is within a declared bound";

    private final ProcessControlService processControlService;

    public SixSigmaVerdictLayer() {
        this(null);
    }

    @Autowired
    public SixSigmaVerdictLayer(@Autowired(required = false) ProcessControlService processControlService) {
        this.processControlService = processControlService;
    }

    @Override
    public String layerName() {
        return "six-sigma";
    }

    @Override
    public List<String> declaredPropositions(UUID projectId) {
        return List.of(PROPOSITION_QUALITY);
    }

    @Override
    public List<Judgement> judge(UUID projectId) {
        if (processControlService == null || projectId == null) {
            return List.of(Judgement.abstain(layerName(), PROPOSITION_QUALITY,
                    "SPC physical KPI evaluator is not wired or projectId is null."));
        }
        var decision = processControlService.evaluatePhysicalKpiControl(projectId, false);
        var kpis = decision.physicalKpis();
        boolean anyMeasured = kpis != null && (kpis.fpyMeasured() || kpis.tokensMeasured() || kpis.refutationMeasured());
        if (!anyMeasured) {
            return List.of(Judgement.abstain(layerName(), PROPOSITION_QUALITY,
                    "no post-redesign physical KPI observations recorded yet (archivedBaseline="
                            + (kpis != null ? kpis.archivedBaselineTasksExcluded() : 0) + ")"));
        }
        String evidence = String.format(Locale.US,
                "FPY=%.1f%% (%d/%d), tokens/merged=%.0f, postMergeRefutation=%.1f%% (%d/%d)",
                kpis.fpyPercent(), kpis.firstPassSuccessCount(), kpis.terminalSampleSize(),
                kpis.tokensPerMergedTask(),
                kpis.postMergeRefutationPercent(), kpis.refutedMergedCount(), kpis.mergedTasksCount());
        if (decision.lineStopRequired()) {
            return List.of(Judgement.withhold(layerName(), PROPOSITION_QUALITY,
                    "SPC_LINE_STOP", decision.summaryReason(), evidence));
        }
        return List.of(Judgement.permit(layerName(), PROPOSITION_QUALITY, evidence));
    }
}
