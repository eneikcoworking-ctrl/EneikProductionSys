package com.eneik.production.dto.operational;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OperationalTruthDto(
        Instant generatedAt,
        String mode,
        ProjectRef project,
        Delivery delivery,
        Trust trust,
        ActiveFlow activeFlow,
        BlockedValue blockedValue,
        EvidenceSummary evidence,
        DefectSummary defects,
        LearningSummary learning,
        List<SourceOfTruthEntry> sourceOfTruth,
        List<InvariantStatus> invariants,
        List<PromotionRule> promotionPolicy,
        List<FrontendTranslation> frontendTranslations,
        String recommendedNextAction,
        PhysicalKpisSummary physicalKpis
) {
    /** Backward-compatible 15-arg constructor for callers/tests constructed before Pass 4 physical KPIs. */
    public OperationalTruthDto(
            Instant generatedAt,
            String mode,
            ProjectRef project,
            Delivery delivery,
            Trust trust,
            ActiveFlow activeFlow,
            BlockedValue blockedValue,
            EvidenceSummary evidence,
            DefectSummary defects,
            LearningSummary learning,
            List<SourceOfTruthEntry> sourceOfTruth,
            List<InvariantStatus> invariants,
            List<PromotionRule> promotionPolicy,
            List<FrontendTranslation> frontendTranslations,
            String recommendedNextAction) {
        this(generatedAt, mode, project, delivery, trust, activeFlow, blockedValue, evidence, defects,
                learning, sourceOfTruth, invariants, promotionPolicy, frontendTranslations,
                recommendedNextAction, null);
    }

    public record PhysicalKpisSummary(
            double fpy,
            double fpyPercent,
            boolean fpyMeasured,
            long firstPassSuccessCount,
            long terminalSampleSize,
            double tokensPerMergedTask,
            boolean tokensMeasured,
            long totalBillableTokens,
            long mergedTasksCount,
            double postMergeRefutationRate,
            double postMergeRefutationPercent,
            boolean refutationMeasured,
            long refutedMergedCount,
            boolean spcLineStopActive,
            List<String> spcBreaches,
            long archivedBaselineTasksExcluded
    ) {
    }

    public record ProjectRef(UUID id, String name, String status, String repositoryName) {
    }

    public record Delivery(
            int totalFeatures,
            int completeFeatures,
            int totalPlannedTasks,
            int mergedPlannedTasks,
            double featureReadinessRatio,
            double mergedRatio,
            boolean decompositionComplete,
            String status,
            String headline
    ) {
    }

    public record Trust(
            double score,
            String level,
            List<String> positiveSignals,
            List<String> warnings
    ) {
    }

    public record ActiveFlow(
            long queued,
            long active,
            long review,
            long done,
            long failed,
            long pendingWishlist,
            long compilingWishlist,
            long openSessions,
            List<String> narrative
    ) {
    }

    public record BlockedValue(
            int count,
            String headline,
            List<Blocker> blockers
    ) {
    }

    public record Blocker(
            String type,
            String severity,
            String subjectId,
            String title,
            String reason
    ) {
    }

    public record EvidenceSummary(
            int mergedReviews,
            int openReviews,
            int pendingReviews,
            int failingReviews,
            int qualityGatePassed,
            int qualityGateFailed,
            int qualityGateUnapplied,
            int screenshots,
            List<EvidenceSignal> strongestSignals
    ) {
        public EvidenceSummary(int mergedReviews, int openReviews, int pendingReviews, int failingReviews,
                               int qualityGatePassed, int qualityGateFailed, int screenshots,
                               List<EvidenceSignal> strongestSignals) {
            this(mergedReviews, openReviews, pendingReviews, failingReviews,
                    qualityGatePassed, qualityGateFailed, 0, screenshots, strongestSignals);
        }
    }

    public record EvidenceSignal(
            String kind,
            int strength,
            String subject,
            String meaning
    ) {
    }

    public record DefectSummary(
            int recentDefects,
            List<DefectItem> items
    ) {
    }

    public record DefectItem(
            String severity,
            String category,
            String component,
            String defectType,
            String description
    ) {
    }

    public record LearningSummary(
            int candidateDefects,
            int invariantsObserved,
            List<String> unresolvedLearning
    ) {
    }

    public record SourceOfTruthEntry(
            String fact,
            String writeOwner,
            String operationalUse
    ) {
    }

    public record InvariantStatus(
            String key,
            String status,
            String statement,
            String evidence
    ) {
    }

    public record PromotionRule(
            String mode,
            String meaning
    ) {
    }

    public record FrontendTranslation(
            String backendFact,
            String userMeaning
    ) {
    }
}
