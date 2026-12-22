package com.eneik.production.services.audit;

import com.eneik.production.controllers.QualityMetricsController;
import com.eneik.production.dto.operational.FlowCoreDto;
import com.eneik.production.dto.operational.FlowSpineDto;
import com.eneik.production.dto.operational.OperationalTruthDto;
import com.eneik.production.kaizen.model.DefectJournalEntity;
import com.eneik.production.kaizen.model.KaizenPolicyAdjustmentEntity;
import com.eneik.production.kaizen.model.KaizenProposal;
import com.eneik.production.kaizen.model.KaizenProposalEntity;
import com.eneik.production.kaizen.repository.DefectJournalRepository;
import com.eneik.production.kaizen.repository.KaizenPolicyAdjustmentRepository;
import com.eneik.production.kaizen.repository.KaizenProposalRepository;
import com.eneik.production.kaizen.service.DefectJournalService;
import com.eneik.production.kaizen.service.KaizenService;
import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.*;
import com.eneik.production.services.ClientDeliverableReadinessService;
import com.eneik.production.services.ProjectFlowService;
import com.eneik.production.services.dashboard.SystemStatusService;
import com.eneik.production.services.lever.LeverPromotionService;
import com.eneik.production.services.lever.LeverStage;
import com.eneik.production.services.operational.OperationalAction;
import com.eneik.production.services.operational.OperationalFlowCoreService;
import com.eneik.production.services.operational.OperationalPolicyService;
import com.eneik.production.services.operational.OperationalTruthService;
import com.eneik.production.services.quality.ProcessControlService;
import com.eneik.production.services.toc.ConstraintIdentificationService;
import com.eneik.production.services.verdict.SixSigmaVerdictLayer;
import com.eneik.production.services.verdict.Verdict;
import com.eneik.production.toc.engine.TocAnomalyDetector;
import com.eneik.production.toc.engine.TocExecutionGraph;
import com.eneik.production.toc.engine.TocOptimizer;
import com.eneik.production.toc.service.TocSentinelService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * Pass 4 verification suite (Popperian falsification D008):
 * 1. Honest Six Sigma math (no defects*5 inflation, no fake 6.0 Sigma on 0 opportunities or tiny samples).
 * 2. /api/quality/conflict-dpmo HTTP 500 fix (LAZY TaskEntity proxy safety).
 * 3. 3 physical KPIs (FPY, Tokens/Merged Task, Post-Merge Refutation Rate) -> OperationalTruth + SPC line stop.
 * 4. Real PDCA KaizenService (no-op elimination, D001..D015 defect recording, post-apply confirmation & revert).
 * 5. Pre-redesign baseline archival isolating legacy spam tail from post-redesign metrics.
 */
class Pass4SixSigmaSpcKaizenBaselineTest {

    // =========================================================================
    // 1. Honest Six Sigma Math
    // =========================================================================

    @Test
    void honestSixSigma_NeverInflatesOnboardingOrIdleTicksAndNeverClaimsSixSigmaOnZeroOrTinySamples() {
        PrReviewRepository prRepo = mock(PrReviewRepository.class);
        TaskConflictRepository conflictRepo = mock(TaskConflictRepository.class);
        TaskRepository taskRepo = mock(TaskRepository.class);
        OnboardingAuditFindingRepository onboardingRepo = mock(OnboardingAuditFindingRepository.class);
        CapabilityObservationRepository capRepo = mock(CapabilityObservationRepository.class);
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        JulesSessionRepository sessionRepo = mock(JulesSessionRepository.class);
        FeatureRepository featureRepo = mock(FeatureRepository.class);
        CodeIntegrityFindingRepository codeIntegrityRepo = mock(CodeIntegrityFindingRepository.class);
        FalsificationRunRepository falsificationRepo = mock(FalsificationRunRepository.class);
        LeverPromotionService leverService = mock(LeverPromotionService.class);
        when(leverService.currentStage(any())).thenReturn(LeverStage.OBSERVE_ONLY);

        TocExecutionGraph graph = new TocExecutionGraph();
        TocSentinelService tocSentinel = spy(new TocSentinelService(graph, new TocAnomalyDetector(graph), new TocOptimizer(graph)));
        // Simulate 576,226 idle scheduler ticks (exact live prod bug) — must NOT inflate quality DPMO denominator!
        doReturn(576_226L).when(tocSentinel).getCompletedCountAllNodes();

        SixSigmaAuditService service = new SixSigmaAuditService(
                prRepo, conflictRepo, taskRepo, onboardingRepo, capRepo,
                projectRepo, sessionRepo, tocSentinel, featureRepo,
                codeIntegrityRepo, falsificationRepo, leverService);

        // (a) 0 real checks => UNMEASURED (0.0 Sigma, NOT 6.0)
        when(prRepo.countByMergedTrue()).thenReturn(0L);
        when(conflictRepo.count()).thenReturn(0L);
        when(taskRepo.findByQualityGateReportIsNotNull()).thenReturn(List.of());
        when(onboardingRepo.count()).thenReturn(0L);

        var emptyReport = service.calculateFullSixSigmaAudit();
        assertThat(emptyReport.totalOpportunities()).isZero();
        assertThat(emptyReport.sigmaLevel()).isEqualTo(0.0);
        assertThat(emptyReport.qualityTier()).isEqualTo("UNMEASURED");

        // (b) 3 onboarding defects and nothing else => 3/3 = 1,000,000 DPMO (no defects*5 inflation!)
        when(onboardingRepo.count()).thenReturn(3L);
        var onboardingReport = service.calculateFullSixSigmaAudit();
        assertThat(onboardingReport.totalOpportunities()).isEqualTo(3L);
        assertThat(onboardingReport.totalDefects()).isEqualTo(3L);
        assertThat(onboardingReport.dpmo()).isEqualTo(1_000_000.0);
        assertThat(onboardingReport.yieldRatePercent()).isEqualTo(0.0);
        assertThat(onboardingReport.sigmaLevel()).isLessThan(1.0);

        // (c) 10 clean PR merges, 0 defects => honest Jeffreys upper bound (< 4.0 Sigma, NOT 6.0 Sigma)
        when(onboardingRepo.count()).thenReturn(0L);
        when(prRepo.countByMergedTrue()).thenReturn(10L);
        var smallCleanReport = service.calculateFullSixSigmaAudit();
        assertThat(smallCleanReport.totalOpportunities()).isEqualTo(10L);
        assertThat(smallCleanReport.totalDefects()).isZero();
        assertThat(smallCleanReport.dpmo()).isEqualTo(0.0);
        assertThat(smallCleanReport.yieldRatePercent()).isEqualTo(100.0);
        assertThat(smallCleanReport.sigmaLevel()).isGreaterThan(2.5).isLessThan(4.0);
        assertThat(smallCleanReport.qualityTier()).isNotEqualTo("WORLD_CLASS_SIX_SIGMA");
    }

    // =========================================================================
    // 2. /api/quality/conflict-dpmo HTTP 500 Fix (LAZY proxy safety)
    // =========================================================================

    @Test
    void conflictDpmo_DoesNotThrowHttp500OnLazyOrOrphanedTaskConflictProxy() {
        PrReviewRepository prRepo = mock(PrReviewRepository.class);
        TaskConflictRepository conflictRepo = mock(TaskConflictRepository.class);
        JulesSessionRepository sessionRepo = mock(JulesSessionRepository.class);
        TaskRepository taskRepo = mock(TaskRepository.class);
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        OnboardingAuditFindingRepository onboardingRepo = mock(OnboardingAuditFindingRepository.class);

        UUID projectId = UUID.randomUUID();
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setName("eneik-factory-v2");

        UUID liveTaskId = UUID.randomUUID();
        TaskEntity liveTask = new TaskEntity();
        liveTask.setId(liveTaskId);
        liveTask.setProject(project);

        // LAZY proxy that throws EntityNotFoundException if getProject() is called (exact prod HTTP 500 cause!)
        TaskEntity lazyLiveProxy = mock(TaskEntity.class);
        when(lazyLiveProxy.getId()).thenReturn(liveTaskId);
        when(lazyLiveProxy.getProject()).thenThrow(new EntityNotFoundException("no session / lazy proxy"));

        TaskEntity orphanedProxy = mock(TaskEntity.class);
        when(orphanedProxy.getId()).thenReturn(UUID.randomUUID());
        when(orphanedProxy.getProject()).thenThrow(new EntityNotFoundException("deleted task"));

        TaskConflictEntity c1 = new TaskConflictEntity();
        c1.setTask(lazyLiveProxy);
        TaskConflictEntity cOrphan = new TaskConflictEntity();
        cOrphan.setTask(orphanedProxy);

        when(prRepo.countByMergedTrue()).thenReturn(9L);
        when(conflictRepo.count()).thenReturn(2L);
        when(prRepo.countByMergedTrueAndCreatedAtAfter(any())).thenReturn(9L);
        when(conflictRepo.countByDetectedAtAfter(any())).thenReturn(2L);
        when(projectRepo.findAll()).thenReturn(List.of(project));
        when(prRepo.findByMergedTrueAndJulesSessionIdIsNotNull()).thenReturn(List.of());
        when(conflictRepo.findAll()).thenReturn(List.of(c1, cOrphan));
        when(taskRepo.findAllById(any())).thenReturn(List.of(liveTask));

        QualityMetricsController controller = new QualityMetricsController(
                prRepo, conflictRepo, sessionRepo, taskRepo, projectRepo, onboardingRepo);

        Map<String, Object> result = controller.getConflictDpmo();
        assertThat(result).containsEntry("conflicts", 2L);
        assertThat(result).containsEntry("measured", true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byProject = (List<Map<String, Object>>) result.get("byProject");
        assertThat(byProject).hasSize(1);
        assertThat(byProject.get(0)).containsEntry("projectId", projectId);
        assertThat(byProject.get(0)).containsEntry("conflicts", 1L);
    }

    // =========================================================================
    // 3. Three Physical KPIs + Automatic SPC Line Stop
    // =========================================================================

    @Test
    void spcPhysicalKpis_BreachingFpyTokensOrPostMergeRefutationTriggersAutomaticLineStop() {
        UUID projectId = UUID.randomUUID();
        List<TaskEntity> tasks = new ArrayList<>();
        List<JulesSessionEntity> sessions = new ArrayList<>();
        List<PrReviewEntity> reviews = new ArrayList<>();

        // 6 terminal tasks: 2 clean first-pass done, 2 done-with-refutation (post-merge refuted), 2 failed
        // => FPY = 2/6 = 33.3% (< 50%), Refutation = 2/4 = 50% (> 25%), Tokens/merged = 1,800,000/4 = 450,000 (> 350k)
        for (int i = 0; i < 4; i++) {
            TaskEntity t = new TaskEntity();
            t.setId(UUID.randomUUID());
            t.initializeStatus(TaskStatus.done);
            t.setRetryCount(0);
            if (i >= 2) {
                t.setPayload(JsonNodeFactory.instance.objectNode()
                        .put(TaskEntity.ACCEPTANCE_VERDICT_KEY, TaskEntity.VERDICT_REFUTED));
            }
            tasks.add(t);

            JulesSessionEntity s = new JulesSessionEntity();
            s.setId(UUID.randomUUID());
            s.setTaskId(t.getId());
            s.setStatus("completed");
            s.setPromptTokens(400_000);
            s.setCompletionTokens(50_000);
            sessions.add(s);

            PrReviewEntity r = new PrReviewEntity();
            r.setJulesSessionId(s.getId());
            r.setMerged(true);
            reviews.add(r);
        }
        for (int i = 0; i < 2; i++) {
            TaskEntity failed = new TaskEntity();
            failed.setId(UUID.randomUUID());
            failed.initializeStatus(TaskStatus.failed);
            tasks.add(failed);
        }

        SixSigmaAuditService.PhysicalKpis kpis =
                SixSigmaAuditService.computePhysicalKpisFromData(projectId, tasks, sessions, reviews, 0L);

        assertThat(kpis.fpyMeasured()).isTrue();
        assertThat(kpis.fpyPercent()).isCloseTo(33.33, org.assertj.core.data.Offset.offset(0.1));
        assertThat(kpis.tokensMeasured()).isTrue();
        assertThat(kpis.tokensPerMergedTask()).isEqualTo(450_000.0);
        assertThat(kpis.refutationMeasured()).isTrue();
        assertThat(kpis.postMergeRefutationPercent()).isEqualTo(50.0);

        SixSigmaAuditService mockSixSigma = mock(SixSigmaAuditService.class);
        when(mockSixSigma.computePhysicalKpis(projectId)).thenReturn(kpis);

        DefectJournalService mockDefectJournal = mock(DefectJournalService.class);
        ProcessControlService spc = new ProcessControlService(
                mock(FeatureRepository.class), mock(TaskRepository.class),
                mock(ProcessControlSnapshotRepository.class), mockSixSigma,
                mock(ReviewConcernRepository.class), mock(PrReviewRepository.class),
                mock(TaskConflictRepository.class), mock(JulesSessionRepository.class),
                mock(DefectJournalRepository.class), mock(KaizenService.class),
                mock(ProjectRepository.class), null);
        injectField(spc, "defectJournalService", mockDefectJournal);

        ProcessControlService.SpcLineControlDecision decision = spc.evaluatePhysicalKpiControl(projectId, true);
        assertThat(decision.lineStopRequired()).isTrue();
        assertThat(decision.breaches()).hasSize(3);
        assertThat(decision.breaches()).extracting(ProcessControlService.SpcBreach::defectCode)
                .containsExactlyInAnyOrder("D010", "D014", "D008");
        verify(mockDefectJournal, times(3)).recordDefect(
                eq(projectId), isNull(), isNull(), anyString(),
                eq("CRITICAL"), eq("DEFECT_ELIMINATION"), anyString(), anyString(), anyString(), any());

        // OperationalPolicyService automatically stops ORCHESTRATE & DISPATCH_QUEUED_TASKS on SPC breach
        OperationalFlowCoreService mockFlowCore = mock(OperationalFlowCoreService.class);
        OperationalPolicyService policyService = new OperationalPolicyService(mockFlowCore, null);
        policyService.setProcessControlService(spc);

        FlowSpineDto.ProjectRef projectRef = new FlowSpineDto.ProjectRef(projectId, "test-proj", "active", "repo");
        FlowSpineDto spine = mock(FlowSpineDto.class);
        FlowSpineDto.FlowCounts counts = mock(FlowSpineDto.FlowCounts.class);
        FlowSpineDto.EvidenceVector evidence = mock(FlowSpineDto.EvidenceVector.class);
        when(spine.currentState()).thenReturn("QUEUED");
        when(spine.counts()).thenReturn(counts);
        when(spine.evidence()).thenReturn(evidence);
        when(spine.bottlenecks()).thenReturn(List.of());
        when(counts.queuedTasks()).thenReturn(1L);
        when(counts.decompositionComplete()).thenReturn(true);
        when(evidence.pendingWishlist()).thenReturn(0L);
        when(evidence.compilingWishlist()).thenReturn(0L);

        FlowCoreDto core = new FlowCoreDto(
                Instant.now(),
                "enforce",
                projectRef,
                spine,
                null,
                new FlowCoreDto.Authorization("authorized", "enforce", true, true, true, true, "ok"),
                null,
                null
        );

        var orchDecision = policyService.authorize(core, OperationalAction.ORCHESTRATE);
        var dispatchDecision = policyService.authorize(core, OperationalAction.DISPATCH_QUEUED_TASKS);
        assertThat(orchDecision.allowed()).isFalse();
        assertThat(orchDecision.reason()).contains("SPC_LINE_STOP");
        assertThat(orchDecision.blockers()).contains("SPC_LINE_STOP");
        assertThat(dispatchDecision.allowed()).isFalse();
        assertThat(dispatchDecision.blockers()).contains("SPC_LINE_STOP");

        // SixSigmaVerdictLayer also WITHHOLDS on SPC breach
        SixSigmaVerdictLayer verdictLayer = new SixSigmaVerdictLayer(spc);
        var judgements = verdictLayer.judge(projectId);
        assertThat(judgements).hasSize(1);
        assertThat(judgements.get(0).verdict()).isEqualTo(Verdict.WITHHOLD);
        assertThat(judgements.get(0).reasonCode()).isEqualTo("SPC_LINE_STOP");
    }

    // =========================================================================
    // 4. Real PDCA KaizenService (D001..D015 + Policy Adjustment + Follow-up Confirmation / Revert)
    // =========================================================================

    @Test
    void realPdcaKaizen_AppliesMeasurablePolicyAdjustmentAwaitsFollowUpTasksAndStandardizesOrReverts() {
        UUID projectId = UUID.randomUUID();
        TocExecutionGraph graph = new TocExecutionGraph();
        TocSentinelService tocSentinel = new TocSentinelService(graph, new TocAnomalyDetector(graph), new TocOptimizer(graph));

        SixSigmaAuditService sixSigma = mock(SixSigmaAuditService.class);
        TaskRepository taskRepo = mock(TaskRepository.class);
        DefectJournalService defectJournal = mock(DefectJournalService.class);
        ConstraintIdentificationService constraintService = mock(ConstraintIdentificationService.class);
        EvidenceNodeRepository evidenceRepo = mock(EvidenceNodeRepository.class);
        LeverPromotionService leverService = mock(LeverPromotionService.class);
        WishlistRepository wishlistRepo = mock(WishlistRepository.class);
        when(leverService.currentStage(any())).thenReturn(LeverStage.OBSERVE_ONLY);
        when(sixSigma.computeCtqBreakdown(any())).thenReturn(List.of());
        when(sixSigma.detectRoleDefectWeightDrift(any())).thenReturn(List.of());
        when(evidenceRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Map<String, KaizenProposalEntity> proposalStore = new ConcurrentHashMap<>();
        KaizenProposalRepository proposalRepo = mock(KaizenProposalRepository.class);
        when(proposalRepo.save(any())).thenAnswer(inv -> {
            KaizenProposalEntity e = inv.getArgument(0);
            proposalStore.put(e.getId(), e);
            return e;
        });
        when(proposalRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(proposalStore.get(inv.getArgument(0))));
        when(proposalRepo.existsById(any())).thenAnswer(inv -> proposalStore.containsKey(inv.getArgument(0)));
        when(proposalRepo.findAll()).thenAnswer(inv -> new ArrayList<>(proposalStore.values()));
        when(proposalRepo.findAllByOrderByCreatedAtDesc()).thenAnswer(inv -> new ArrayList<>(proposalStore.values()));
        when(proposalRepo.findByProjectId(any())).thenAnswer(inv -> new ArrayList<>(proposalStore.values()));

        Map<String, KaizenPolicyAdjustmentEntity> adjByProposal = new ConcurrentHashMap<>();
        KaizenPolicyAdjustmentRepository adjRepo = mock(KaizenPolicyAdjustmentRepository.class);
        when(adjRepo.save(any())).thenAnswer(inv -> {
            KaizenPolicyAdjustmentEntity a = inv.getArgument(0);
            if (a.getId() == null) a.setId(UUID.randomUUID());
            adjByProposal.put(a.getProposalId(), a);
            return a;
        });
        when(adjRepo.findFirstByProposalIdOrderByAppliedAtDesc(any()))
                .thenAnswer(inv -> Optional.ofNullable(adjByProposal.get(inv.getArgument(0))));

        // Seed a DEFECT_ELIMINATION proposal directly
        when(sixSigma.calculateProjectSixSigmaAudit(projectId)).thenReturn(
                new SixSigmaAuditService.SixSigmaAuditReport(
                        projectId, "p1", 100, 10, 100_000.0, 90.0, 2.8, "NEEDS_IMPROVEMENT_TWO_SIGMA",
                        Map.of(), Map.of(), Instant.now()));
        when(defectJournal.getDefectsInWindow(eq(projectId), anyInt())).thenReturn(List.of(
                new DefectJournalEntity(projectId, "HIGH", "DEFECT_ELIMINATION", "unit_tests", "HIGH_DPMO_DEFECT", "spike", 100_000.0)));

        KaizenService kaizen = new KaizenService(tocSentinel, sixSigma, taskRepo, defectJournal,
                constraintService, proposalRepo, evidenceRepo, leverService, wishlistRepo);
        kaizen.setPolicyAdjustmentRepository(adjRepo);

        // PLAN
        List<KaizenProposal> scanned = kaizen.scanForOpportunities(projectId);
        KaizenProposal proposal = scanned.stream()
                .filter(p -> p.getCategory() == KaizenProposal.KaizenCategory.DEFECT_ELIMINATION)
                .findFirst().orElseThrow();

        // DO — must NOT be a no-op: records D008 defect and persists gate hardening rule
        boolean applied = kaizen.applyMicroStep(proposal.getId());
        assertThat(applied).isTrue();
        KaizenPolicyAdjustmentEntity adj = adjByProposal.get(proposal.getId());
        assertThat(adj).isNotNull();
        assertThat(adj.getDefectCode()).isEqualTo("D008");
        assertThat(adj.getRuleKey()).isEqualTo("gate.strict_enforcement.unit_tests");
        assertThat(adj.getAppliedValue()).isEqualTo("STRICT_BLOCK_AND_POPPER_REQUIRED");
        assertThat(adj.getStatus()).isEqualTo(KaizenPolicyAdjustmentEntity.STATUS_ACTIVE);
        verify(defectJournal).recordDefect(eq(projectId), isNull(), isNull(), eq("D008"),
                eq("HIGH"), eq("DEFECT_ELIMINATION"), eq("unit_tests"),
                eq("KAIZEN_PDCA_DO_GATE_HARDENING"), anyString(), any());

        // CHECK with 0 follow-up tasks => must remain APPLIED (never prematurely STANDARDIZED!)
        when(taskRepo.findByProjectIdOrderByCreatedAtDesc(projectId)).thenReturn(List.of());
        KaizenProposal pending = kaizen.evaluateAndStandardize(proposal.getId());
        assertThat(pending.getStatus()).isEqualTo(KaizenProposal.ProposalStatus.APPLIED);

        // CHECK with 3 completed follow-up tasks AND regressed DPMO (200k > 100k) => REVERTED!
        List<TaskEntity> followUps = new ArrayList<>();
        Instant afterApply = Instant.now().plusSeconds(10);
        for (int i = 0; i < 3; i++) {
            TaskEntity ft = new TaskEntity();
            ft.setId(UUID.randomUUID());
            ft.initializeStatus(TaskStatus.done);
            ft.setUpdatedAt(afterApply);
            followUps.add(ft);
        }
        when(taskRepo.findByProjectIdOrderByCreatedAtDesc(projectId)).thenReturn(followUps);
        when(sixSigma.calculateProjectSixSigmaAudit(projectId)).thenReturn(
                new SixSigmaAuditService.SixSigmaAuditReport(
                        projectId, "p1", 100, 20, 200_000.0, 80.0, 2.3, "NEEDS_IMPROVEMENT_TWO_SIGMA",
                        Map.of(), Map.of(), Instant.now()));

        KaizenProposal reverted = kaizen.evaluateAndStandardize(proposal.getId());
        assertThat(reverted.getStatus()).isEqualTo(KaizenProposal.ProposalStatus.REVERTED);
        assertThat(adj.getStatus()).isEqualTo(KaizenPolicyAdjustmentEntity.STATUS_REVERTED);
    }

    // =========================================================================
    // 5. Pre-Redesign Baseline Archival Isolating Legacy Spam Tail
    // =========================================================================

    @Test
    void baselineArchival_IsolatesLegacyRecoverySpamTailFromLivePhysicalKpisAndOperationalTruth() {
        UUID projectId = UUID.randomUUID();
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setName("eneik-factory-v2");
        project.setStatus(ProjectStatus.active);

        List<TaskEntity> allTasks = new ArrayList<>();
        Instant oldTime = Instant.parse("2026-12-01T10:00:00Z");
        // 15 legacy pre-redesign failed Recovery tasks
        for (int i = 0; i < 15; i++) {
            TaskEntity spam = new TaskEntity();
            spam.setId(UUID.randomUUID());
            spam.setTitle("Recovery: Data Schema clone #" + i);
            spam.setDescription("Recovery: duplicate migration");
            spam.initializeStatus(TaskStatus.failed);
            spam.setCreatedAt(oldTime);
            allTasks.add(spam);
        }
        // 3 clean post-redesign delivered tasks
        Instant newTime = Instant.parse("2026-12-22T15:00:00Z");
        for (int i = 0; i < 3; i++) {
            TaskEntity clean = new TaskEntity();
            clean.setId(UUID.randomUUID());
            clean.setTitle("Clean Post-Redesign Feature #" + i);
            clean.setDescription("Real feature");
            clean.initializeStatus(TaskStatus.done);
            clean.setRetryCount(0);
            clean.setCreatedAt(newTime);
            allTasks.add(clean);
        }

        TaskRepository taskRepo = mock(TaskRepository.class);
        when(taskRepo.findByProjectIdOrderByCreatedAtDesc(projectId)).thenReturn(allTasks);
        when(taskRepo.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        FactoryBaselineSnapshotRepository snapshotRepo = mock(FactoryBaselineSnapshotRepository.class);
        when(snapshotRepo.save(any())).thenAnswer(inv -> {
            FactoryBaselineSnapshotEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(UUID.randomUUID());
            return s;
        });

        BaselineArchivalService archival = new BaselineArchivalService(taskRepo, snapshotRepo);
        var result = archival.archiveLegacyTail(projectId, "pre-redesign",
                BaselineArchivalService.DEFAULT_REDESIGN_CUTOVER, "Pass 4 cutover");

        assertThat(result.newlyArchivedCount()).isEqualTo(15L);
        assertThat(result.failedTasksInCohort()).isEqualTo(15L);
        assertThat(result.recoveryTasksInCohort()).isEqualTo(15L);

        // Verify OperationalTruth now measures clean post-redesign FPY = 100% and excludes 15 archived tasks!
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(projectRepo.findById(projectId)).thenReturn(Optional.of(project));
        WishlistRepository wishlistRepo = mock(WishlistRepository.class);
        when(wishlistRepo.findByProjectId(projectId)).thenReturn(List.of());
        JulesSessionRepository sessionRepo = mock(JulesSessionRepository.class);
        when(sessionRepo.findByTaskIdIn(any())).thenReturn(List.of());
        PrReviewRepository reviewRepo = mock(PrReviewRepository.class);
        DefectJournalRepository defectRepo = mock(DefectJournalRepository.class);
        when(defectRepo.findByProjectIdAndCreatedAtAfter(eq(projectId), any())).thenReturn(List.of());
        ClientDeliverableReadinessService readiness = mock(ClientDeliverableReadinessService.class);
        when(readiness.computeForProject(projectId)).thenReturn(ClientDeliverableReadinessService.Readiness.none());
        SystemStatusService sysStatus = mock(SystemStatusService.class);
        when(sysStatus.getStatus(projectId)).thenReturn(Map.of("systemHealth", Map.of("data", Map.of("status", "ok"))));

        OperationalTruthService truthService = new OperationalTruthService(
                projectRepo, taskRepo, wishlistRepo, sessionRepo, reviewRepo, defectRepo,
                readiness, sysStatus, mock(ProjectFlowService.class));

        OperationalTruthDto dto = truthService.build(projectId);
        assertThat(dto.activeFlow().failed()).isEqualTo(0L);
        assertThat(dto.activeFlow().done()).isEqualTo(3L);
        assertThat(dto.physicalKpis()).isNotNull();
        assertThat(dto.physicalKpis().archivedBaselineTasksExcluded()).isEqualTo(15L);
        assertThat(dto.physicalKpis().fpyPercent()).isEqualTo(100.0);
        assertThat(dto.physicalKpis().spcLineStopActive()).isFalse();
    }

    private static void injectField(Object target, String fieldName, Object value) {
        try {
            Field f = target.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
