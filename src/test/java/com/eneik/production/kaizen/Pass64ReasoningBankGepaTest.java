package com.eneik.production.kaizen;

import com.eneik.production.kaizen.model.KaizenExperienceCapsuleEntity;
import com.eneik.production.kaizen.repository.KaizenExperienceCapsuleRepository;
import com.eneik.production.kaizen.repository.KaizenProposalRepository;
import com.eneik.production.kaizen.service.DefectJournalService;
import com.eneik.production.kaizen.service.KaizenService;
import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.*;
import com.eneik.production.services.BottleneckAwarePriorityService;
import com.eneik.production.services.FeatureService;
import com.eneik.production.services.GeminiContextService;
import com.eneik.production.services.OpsAuditorService;
import com.eneik.production.services.audit.SixSigmaAuditService;
import com.eneik.production.services.compiler.TechnicalLeadCompiler;
import com.eneik.production.services.gate.GateOrchestrator;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.lever.LeverPromotionService;
import com.eneik.production.services.toc.ConstraintIdentificationService;
import com.eneik.production.toc.service.TocSentinelService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Pass64ReasoningBankGepaTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private TocSentinelService tocSentinelService;
    private SixSigmaAuditService sixSigmaAuditService;
    private TaskRepository taskRepository;
    private DefectJournalService defectJournalService;
    private ConstraintIdentificationService constraintIdentificationService;
    private KaizenProposalRepository kaizenProposalRepository;
    private EvidenceNodeRepository evidenceNodeRepository;
    private LeverPromotionService leverPromotionService;
    private WishlistRepository wishlistRepository;
    private KaizenExperienceCapsuleRepository capsuleRepository;
    private KaizenService kaizenService;

    private final Map<UUID, KaizenExperienceCapsuleEntity> capsuleStore = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        capsuleStore.clear();
        tocSentinelService = mock(TocSentinelService.class);
        sixSigmaAuditService = mock(SixSigmaAuditService.class);
        taskRepository = mock(TaskRepository.class);
        defectJournalService = mock(DefectJournalService.class);
        constraintIdentificationService = mock(ConstraintIdentificationService.class);
        kaizenProposalRepository = mock(KaizenProposalRepository.class);
        evidenceNodeRepository = mock(EvidenceNodeRepository.class);
        leverPromotionService = mock(LeverPromotionService.class);
        wishlistRepository = mock(WishlistRepository.class);
        capsuleRepository = mock(KaizenExperienceCapsuleRepository.class);

        when(capsuleRepository.save(any(KaizenExperienceCapsuleEntity.class))).thenAnswer(inv -> {
            KaizenExperienceCapsuleEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(UUID.randomUUID());
            }
            capsuleStore.put(e.getId(), e);
            return e;
        });
        when(capsuleRepository.findFirstBySourceTaskId(any(UUID.class))).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            return capsuleStore.values().stream()
                    .filter(c -> tid.equals(c.getSourceTaskId()))
                    .findFirst();
        });
        when(capsuleRepository.findByStatusInOrderByUtilityScoreDescCausalWitnessCountDescCreatedAtDesc(anyCollection()))
                .thenAnswer(inv -> {
                    Collection<String> statuses = inv.getArgument(0);
                    return capsuleStore.values().stream()
                            .filter(c -> statuses.contains(c.getStatus()))
                            .sorted(Comparator.comparingDouble(KaizenExperienceCapsuleEntity::getUtilityScore).reversed())
                            .toList();
                });
        when(capsuleRepository.findByStackTagAndStatusInOrderByUtilityScoreDescCausalWitnessCountDescCreatedAtDesc(
                anyString(), anyCollection())).thenAnswer(inv -> {
            String stack = inv.getArgument(0);
            Collection<String> statuses = inv.getArgument(1);
            return capsuleStore.values().stream()
                    .filter(c -> stack.equals(c.getStackTag()) && statuses.contains(c.getStatus()))
                    .sorted(Comparator.comparingDouble(KaizenExperienceCapsuleEntity::getUtilityScore).reversed())
                    .toList();
        });
        when(capsuleRepository.findByProjectIdAndStatusOrderByCreatedAtDesc(any(UUID.class), anyString()))
                .thenAnswer(inv -> {
                    UUID pid = inv.getArgument(0);
                    String status = inv.getArgument(1);
                    return capsuleStore.values().stream()
                            .filter(c -> pid.equals(c.getProjectId()) && status.equals(c.getStatus()))
                            .toList();
                });
        when(capsuleRepository.findByStatusOrderByCreatedAtDesc(anyString())).thenAnswer(inv -> {
            String status = inv.getArgument(0);
            return capsuleStore.values().stream()
                    .filter(c -> status.equals(c.getStatus()))
                    .toList();
        });

        kaizenService = new KaizenService(
                tocSentinelService, sixSigmaAuditService, taskRepository, defectJournalService,
                constraintIdentificationService, kaizenProposalRepository, evidenceNodeRepository,
                leverPromotionService, wishlistRepository);
        kaizenService.setExperienceCapsuleRepository(capsuleRepository);
    }

    @Test
    void recordsCapsuleOnlyWhenAttempt2AfterJudgeRefutedReachesRealMerged() {
        UUID projectId = UUID.randomUUID();
        ProjectEntity project = project(projectId, "py-board");

        // Case 1: Attempt #1 clean merge (no prior judge_refuted) -> MUST NOT record capsule
        TaskEntity attempt1Clean = task(project, UUID.randomUUID(), "[\"app/server.py\"]", 0, 1, 0, null);
        PrReviewEntity mergedPr1 = review(true, "Clean first-pass merge");
        assertThat(kaizenService.recordContrastiveCapsuleFromMergedRecovery(
                attempt1Clean, mergedPr1, session(attempt1Clean.getId(), 30_000, 10_000), List.of())).isEmpty();

        // Case 2: Attempt #2 after judge_refuted, but PR is NOT merged yet -> MUST NOT record capsule
        TaskEntity attempt2Unmerged = task(project, UUID.randomUUID(), "[\"app/server.py\"]", 1, 2, 1,
                "Tautological test survived mutant in app/storage.py");
        PrReviewEntity unmergedPr = review(false, "Still pending merge");
        assertThat(kaizenService.recordContrastiveCapsuleFromMergedRecovery(
                attempt2Unmerged, unmergedPr, session(attempt2Unmerged.getId(), 25_000, 8_000), List.of())).isEmpty();

        // Case 3: Attempt #2 after judge_refuted AND PR is really MERGED -> MUST record capsule
        when(sixSigmaAuditService.computePhysicalKpis(projectId)).thenReturn(
                kpis(projectId, 0.70, 98_000.0, true, true));

        JulesSessionEntity s1 = session(attempt2Unmerged.getId(), 80_000, 20_000);
        JulesSessionEntity s2 = session(attempt2Unmerged.getId(), 55_000, 15_000);
        PrReviewEntity mergedPr2 = review(true, "Added real failing-to-passing sqlite persistence tests in tests/test_storage.py");

        Optional<KaizenExperienceCapsuleEntity> recorded = kaizenService.recordContrastiveCapsuleFromMergedRecovery(
                attempt2Unmerged, mergedPr2, s2, List.of(s1, s2));

        assertThat(recorded).isPresent();
        KaizenExperienceCapsuleEntity c = recorded.get();
        assertThat(c.getStatus()).isEqualTo(KaizenExperienceCapsuleEntity.STATUS_ACTIVE);
        assertThat(c.getDefectCode()).isEqualTo("D008");
        assertThat(c.getStackTag()).isEqualTo("python");
        assertThat(c.getTokensDelta()).isEqualTo(-30_000.0); // 70k - 100k
        assertThat(c.getBaselineFpy()).isEqualTo(0.70);
        assertThat(c.getBaselineTokensPerMerged()).isEqualTo(98_000.0);
        assertThat(c.getCausalWitnessCount()).isEqualTo(1);

        // Idempotency: re-running for the same task does NOT create a second capsule
        Optional<KaizenExperienceCapsuleEntity> duplicateCall = kaizenService.recordContrastiveCapsuleFromMergedRecovery(
                attempt2Unmerged, mergedPr2, s2, List.of(s1, s2));
        assertThat(duplicateCall).isPresent();
        assertThat(duplicateCall.get().getId()).isEqualTo(c.getId());
        assertThat(capsuleStore).hasSize(1);
    }

    @Test
    void selectsAtMostTop2MatchingCapsulesStrictlyWithin180TokensAndExcludesForeignOrReverted() {
        UUID projectId = UUID.randomUUID();

        // 1. Foreign stack (java) with very high q_utility -> MUST be excluded for python task
        KaizenExperienceCapsuleEntity javaCap = seedCapsule(projectId, "java", "D008",
                "Skipped @Test assertions in Java controller", "Use MockMvc assertions", 0.99,
                KaizenExperienceCapsuleEntity.STATUS_PARETO_CONFIRMED, -20_000);
        // 2. Reverted python capsule with high q_utility -> MUST be excluded
        KaizenExperienceCapsuleEntity revertedPy = seedCapsule(projectId, "python", "D008",
                "Reverted rule should never leak", "Never inject reverted capsule", 0.98,
                KaizenExperienceCapsuleEntity.STATUS_REVERTED, -15_000);
        // 3. Matching python + D008 (very verbose 400+ char strings to stress token cap <= 180)
        String verbose = "Repeated anti-pattern description ".repeat(15);
        KaizenExperienceCapsuleEntity pyD008 = seedCapsule(projectId, "python", "D008",
                "Tautological test " + verbose, "Assert real DB mutations " + verbose, 0.72,
                KaizenExperienceCapsuleEntity.STATUS_PARETO_CONFIRMED, -12_000);
        // 4. Matching python + D003
        KaizenExperienceCapsuleEntity pyD003 = seedCapsule(projectId, "python", "D003",
                "Returned HTTP 500 on empty JSON payload " + verbose, "Validate payload and return HTTP 400 " + verbose, 0.80,
                KaizenExperienceCapsuleEntity.STATUS_ACTIVE, -5_000);
        // 5. Lower priority python + D001 (3rd matching capsule -> MUST be truncated by top-2 cap)
        KaizenExperienceCapsuleEntity pyD001 = seedCapsule(projectId, "python", "D001",
                "Added extra GQM endpoint not in brief", "Stick strictly to LineageEnvelope", 0.50,
                KaizenExperienceCapsuleEntity.STATUS_ACTIVE, 0.0);

        KaizenService.CapsulePromptBundle bundle = kaizenService.selectTopCapsulesForTask(
                projectId, "python", List.of("D008"));

        assertThat(bundle.capsuleIds()).hasSizeBetween(1, 2);
        assertThat(bundle.capsuleIds()).contains(pyD008.getId());
        assertThat(bundle.capsuleIds()).doesNotContain(javaCap.getId(), revertedPy.getId(), pyD001.getId());
        assertThat(bundle.estimatedTokens()).isLessThanOrEqualTo(KaizenService.MAX_INJECTED_CAPSULE_TOKENS);
        assertThat(KaizenService.estimateTokenCount(bundle.formattedBlock()))
                .isLessThanOrEqualTo(KaizenService.MAX_INJECTED_CAPSULE_TOKENS);
        assertThat(bundle.formattedBlock()).doesNotContain("Java controller");
        assertThat(bundle.formattedBlock()).doesNotContain("Never inject reverted capsule");
    }

    @Test
    void autoRevertsCapsuleWhenParetoFrontNotImprovedAfter3FollowUpTasksAndConfirmsWhenImproved() {
        UUID projectId = UUID.randomUUID();
        ProjectEntity project = project(projectId, "pareto-proj");
        UUID sourceTaskId = UUID.randomUUID();

        KaizenExperienceCapsuleEntity capsule = seedCapsule(projectId, "python", "D003",
                "HTTP 500 on malformed body", "Return HTTP 400 on invalid JSON", 0.55,
                KaizenExperienceCapsuleEntity.STATUS_ACTIVE, 0.0);
        capsule.setSourceTaskId(sourceTaskId);
        capsule.setBaselineFpy(0.75);
        capsule.setBaselineTokensPerMerged(95_000.0);
        capsule.setCreatedAt(Instant.now().minusSeconds(600));

        // Source task + only 2 tagged follow-up tasks -> sourceTaskId MUST NOT count, so stay ACTIVE
        TaskEntity sourceTask = terminalTask(project, sourceTaskId, Instant.now().minusSeconds(590), capsule.getId());
        TaskEntity follow1 = terminalTask(project, UUID.randomUUID(), Instant.now().minusSeconds(300), capsule.getId());
        TaskEntity follow2 = terminalTask(project, UUID.randomUUID(), Instant.now().minusSeconds(200), capsule.getId());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId))
                .thenReturn(List.of(follow2, follow1, sourceTask));

        KaizenService.ParetoEvaluationSummary pending = kaizenService.evaluateActiveCapsulesOnParetoFront(projectId);
        assertThat(pending.pendingCount()).isEqualTo(1);
        assertThat(pending.revertedCount()).isZero();
        assertThat(capsule.getStatus()).isEqualTo(KaizenExperienceCapsuleEntity.STATUS_ACTIVE);
        assertThat(capsule.getTasksObservedAfterActivation()).isEqualTo(2);

        // 3rd tagged follow-up task completes, but Pareto front did NOT improve (FPY unchanged 0.75, tokens worsened 102k) -> REVERTED
        TaskEntity follow3 = terminalTask(project, UUID.randomUUID(), Instant.now().minusSeconds(60), capsule.getId());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId))
                .thenReturn(List.of(follow3, follow2, follow1, sourceTask));
        when(sixSigmaAuditService.computePhysicalKpisFromEntities(eq(projectId), anyList(), eq(0L)))
                .thenReturn(kpis(projectId, 0.75, 102_000.0, true, true));

        KaizenService.ParetoEvaluationSummary reverted = kaizenService.evaluateActiveCapsulesOnParetoFront(projectId);
        assertThat(reverted.revertedCount()).isEqualTo(1);
        assertThat(capsule.getStatus()).isEqualTo(KaizenExperienceCapsuleEntity.STATUS_REVERTED);
        assertThat(capsule.getTasksObservedAfterActivation()).isEqualTo(3);
        verify(defectJournalService, atLeastOnce()).recordDefect(
                eq(projectId), isNull(), isNull(), eq("D014"), anyString(),
                eq("KAIZEN_CAPSULE"), anyString(), eq("KAIZEN_CAPSULE_PARETO_REVERTED"), anyString(), anyDouble());

        // Reverted capsule MUST immediately stop being selected
        assertThat(kaizenService.selectTopCapsulesForTask(projectId, "python", List.of("D003")).capsuleIds())
                .isEmpty();

        // Now test positive Pareto dominance: FPY improves 0.75 -> 0.88 and tokens drop 95k -> 72k -> PARETO_CONFIRMED
        KaizenExperienceCapsuleEntity goodCapsule = seedCapsule(projectId, "python", "D008",
                "Missing edge assertion", "Assert invalid payload returns 400", 0.55,
                KaizenExperienceCapsuleEntity.STATUS_ACTIVE, 0.0);
        goodCapsule.setSourceTaskId(sourceTaskId);
        goodCapsule.setBaselineFpy(0.75);
        goodCapsule.setBaselineTokensPerMerged(95_000.0);
        goodCapsule.setCreatedAt(Instant.now().minusSeconds(600));
        TaskEntity g1 = terminalTask(project, UUID.randomUUID(), Instant.now().minusSeconds(300), goodCapsule.getId());
        TaskEntity g2 = terminalTask(project, UUID.randomUUID(), Instant.now().minusSeconds(200), goodCapsule.getId());
        TaskEntity g3 = terminalTask(project, UUID.randomUUID(), Instant.now().minusSeconds(100), goodCapsule.getId());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId))
                .thenReturn(List.of(g3, g2, g1, sourceTask));
        when(sixSigmaAuditService.computePhysicalKpisFromEntities(eq(projectId), anyList(), eq(0L)))
                .thenReturn(kpis(projectId, 0.88, 72_000.0, true, true));

        KaizenService.ParetoEvaluationSummary confirmed = kaizenService.evaluateActiveCapsulesOnParetoFront(projectId);
        assertThat(confirmed.confirmedCount()).isEqualTo(1);
        assertThat(goodCapsule.getStatus()).isEqualTo(KaizenExperienceCapsuleEntity.STATUS_PARETO_CONFIRMED);
        assertThat(goodCapsule.getUtilityScore()).isGreaterThan(0.55);
        assertThat(goodCapsule.getCausalWitnessCount()).isEqualTo(2);
        assertThat(goodCapsule.getTokensDelta()).isEqualTo(-23_000.0);
    }

    @Test
    void blockedTasksCountAsNegativeOutcomesAndUntaggedServiceTasksAreIgnored() {
        UUID projectId = UUID.randomUUID();
        ProjectEntity project = project(projectId, "pass66-blocked-capsule");

        KaizenExperienceCapsuleEntity toxic = seedCapsule(projectId, "python", "D008",
                "Toxic rule that breaks worker builds", "Bad advice", 0.60,
                KaizenExperienceCapsuleEntity.STATUS_ACTIVE, 0.0);
        toxic.setBaselineFpy(0.70);
        toxic.setBaselineTokensPerMerged(65_000.0);
        toxic.setCreatedAt(Instant.now().minusSeconds(600));

        // 1. Untagged product tasks + service wishlistCompiler task MUST NOT count toward 3/3
        TaskEntity untagged1 = terminalTask(project, UUID.randomUUID(), Instant.now().minusSeconds(300), null);
        TaskEntity untagged2 = terminalTask(project, UUID.randomUUID(), Instant.now().minusSeconds(250), null);
        TaskEntity serviceTask = terminalTask(project, UUID.randomUUID(), Instant.now().minusSeconds(200), toxic.getId());
        RoleEntity compilerRole = new RoleEntity();
        compilerRole.setTag("wishlistCompiler");
        serviceTask.setRole(compilerRole);

        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId))
                .thenReturn(List.of(serviceTask, untagged2, untagged1));

        KaizenService.ParetoEvaluationSummary stillPending = kaizenService.evaluateActiveCapsulesOnParetoFront(projectId);
        assertThat(stillPending.pendingCount()).isEqualTo(1);
        assertThat(toxic.getTasksObservedAfterActivation()).isZero();
        assertThat(toxic.getStatus()).isEqualTo(KaizenExperienceCapsuleEntity.STATUS_ACTIVE);

        // 2. Three tagged product tasks enter TaskStatus.blocked (blocked_escalation after 2 failures):
        //    MUST be counted as negative outcomes (window FPY = 0/3 = 0.0) -> auto-REVERTED!
        TaskEntity blocked1 = blockedTask(project, UUID.randomUUID(), Instant.now().minusSeconds(150), toxic.getId());
        TaskEntity blocked2 = blockedTask(project, UUID.randomUUID(), Instant.now().minusSeconds(120), toxic.getId());
        TaskEntity blocked3 = blockedTask(project, UUID.randomUUID(), Instant.now().minusSeconds(90), toxic.getId());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId))
                .thenReturn(List.of(blocked3, blocked2, blocked1, serviceTask, untagged1));
        when(sixSigmaAuditService.computePhysicalKpisFromEntities(eq(projectId), anyList(), eq(0L)))
                .thenReturn(new SixSigmaAuditService.PhysicalKpis(
                        projectId, 0.0, 0.0, 0L, 0L, false,
                        0.0, 120_000L, 0L, 0L, false,
                        0.0, 0.0, 0L, false, 0L));

        KaizenService.ParetoEvaluationSummary reverted = kaizenService.evaluateActiveCapsulesOnParetoFront(projectId);
        assertThat(reverted.revertedCount()).isEqualTo(1);
        assertThat(toxic.getTasksObservedAfterActivation()).isEqualTo(3);
        assertThat(toxic.getPostFpy()).isEqualTo(0.0);
        assertThat(toxic.getStatus()).isEqualTo(KaizenExperienceCapsuleEntity.STATUS_REVERTED);
    }

    @Test
    void supersedesWeakestCapsuleInSameBucketToPreventUnboundedMemoryGrowth() {
        UUID projectId = UUID.randomUUID();
        ProjectEntity project = project(projectId, "gepa-supersede");

        KaizenExperienceCapsuleEntity weak = seedCapsule(projectId, "python", "D003",
                "First contract error on GET", "Validate GET query params", 0.40,
                KaizenExperienceCapsuleEntity.STATUS_ACTIVE, 5_000.0);
        seedCapsule(projectId, "python", "D003",
                "Second contract error on POST", "Validate POST content type", 0.80,
                KaizenExperienceCapsuleEntity.STATUS_PARETO_CONFIRMED, -10_000.0);

        when(sixSigmaAuditService.computePhysicalKpis(projectId))
                .thenReturn(kpis(projectId, 0.80, 80_000.0, true, true));

        TaskEntity thirdTask = task(project, UUID.randomUUID(), "[\"app/server.py\"]", 1, 2, 1,
                "Endpoint schema mismatch on DELETE status code 500");
        PrReviewEntity mergedPr = review(true, "Fixed DELETE endpoint schema");

        Optional<KaizenExperienceCapsuleEntity> created = kaizenService.recordContrastiveCapsuleFromMergedRecovery(
                thirdTask, mergedPr, session(thirdTask.getId(), 40_000, 10_000), List.of());

        assertThat(created).isPresent();
        assertThat(created.get().getSupersedesId()).isEqualTo(weak.getId());
        assertThat(weak.getStatus()).isEqualTo(KaizenExperienceCapsuleEntity.STATUS_SUPERSEDED);
    }

    @Test
    void technicalLeadCompilerInjectsCapsulesIntoTaskDescriptionAndPayloadWithin180Tokens() {
        UUID projectId = UUID.randomUUID();
        ProjectEntity project = project(projectId, "py-compiler-test");
        project.setStatus(ProjectStatus.active);

        KaizenExperienceCapsuleEntity cap = seedCapsule(projectId, "python", "D008",
                "Tautological pytest skipped real SQLite roundtrip",
                "Run real SQLite insert/select assertion in pytest", 0.85,
                KaizenExperienceCapsuleEntity.STATUS_PARETO_CONFIRMED, -15_000.0);

        WishlistRepository wlRepo = mock(WishlistRepository.class);
        TaskRepository tRepo = mock(TaskRepository.class);
        ProjectRepository pRepo = mock(ProjectRepository.class);
        RoleRepository rRepo = mock(RoleRepository.class);
        ProjectGenerationStateRepository genRepo = mock(ProjectGenerationStateRepository.class);
        GateOrchestrator gateOrch = mock(GateOrchestrator.class);
        BottleneckAwarePriorityService prioSvc = mock(BottleneckAwarePriorityService.class);
        ProjectHotspotFileRepository hotspotRepo = mock(ProjectHotspotFileRepository.class);
        FeatureService featSvc = mock(FeatureService.class);
        GitHubPullRequestService ghSvc = mock(GitHubPullRequestService.class);
        ProjectFileClaimRepository claimRepo = mock(ProjectFileClaimRepository.class);
        GeminiContextService ctxSvc = mock(GeminiContextService.class);

        TechnicalLeadCompiler compiler = new TechnicalLeadCompiler(
                wlRepo, tRepo, pRepo, rRepo, genRepo, gateOrch, prioSvc, objectMapper,
                hotspotRepo, featSvc, ghSvc, claimRepo, ctxSvc, defectJournalService);
        compiler.setKaizenService(kaizenService);

        WishlistEntity wl = new WishlistEntity();
        wl.setId(UUID.randomUUID());
        wl.setProjectId(projectId);
        wl.setContent("Сделать сервис хранения замеров на Python 3.12 и pytest");
        wl.setJtbd("Store measurements in SQLite via Python API");
        wl.setTocConstraintRef("TOC-BACKEND-STORAGE");
        wl.setSixSigmaMetric("dpmo_defect_rate");
        wl.setDod("BARCAN-TAG-02 Python pytest suite passes cleanly with refusal on failing tests");
        wl.setAcceptanceCriteria("POST /measurements persists row in SQLite and GET returns it");
        wl.setLeanValue(LeanValue.essential);
        wl.setTargetContext(TargetContext.PRODUCT_CODEBASE);
        wl.setStatus(WishlistStatus.pending);
        wl.setSourceRoleTag("BARCAN-TAG-02");

        RoleEntity role = new RoleEntity();
        role.setTag("BARCAN-TAG-02");
        role.setDescription("Backend Engineer");
        role.setActive(true);

        when(wlRepo.findById(wl.getId())).thenReturn(Optional.of(wl));
        when(pRepo.findById(projectId)).thenReturn(Optional.of(project));
        when(rRepo.findById("BARCAN-TAG-02")).thenReturn(Optional.of(role));
        when(genRepo.findById(projectId)).thenReturn(Optional.empty());
        when(tRepo.findByProjectIdOrderByCreatedAtDesc(projectId)).thenReturn(List.of());
        when(tRepo.save(any(TaskEntity.class))).thenAnswer(inv -> {
            TaskEntity t = inv.getArgument(0);
            if (t.getId() == null) t.setId(UUID.randomUUID());
            return t;
        });
        when(prioSvc.computePriority(any())).thenReturn(50);

        TaskEntity compiled = compiler.createTaskFromWishlist(wl.getId());

        assertThat(compiled.getDescription()).contains("Kaizen Experience Capsules");
        assertThat(compiled.getDescription()).contains("Tautological pytest skipped real SQLite roundtrip");
        assertThat(compiled.getPayload().path("kaizen_capsule_ids").isArray()).isTrue();
        assertThat(compiled.getPayload().path("kaizen_capsule_ids").get(0).asText()).isEqualTo(cap.getId().toString());
        assertThat(compiled.getPayload().path("kaizen_capsule_tokens").asInt())
                .isPositive()
                .isLessThanOrEqualTo(KaizenService.MAX_INJECTED_CAPSULE_TOKENS);
    }

    private ProjectEntity project(UUID id, String slug) {
        ProjectEntity p = new ProjectEntity();
        p.setId(id);
        p.setName(slug);
        p.setSlug(slug);
        p.setStatus(ProjectStatus.active);
        return p;
    }

    private TaskEntity task(ProjectEntity project, UUID taskId, String fileScope,
                            int retryCount, int attemptNumber, int judgeRefutations, String lastRefutation) {
        TaskEntity t = new TaskEntity();
        t.setId(taskId);
        t.setProject(project);
        t.setTitle("Python storage slice");
        t.setDescription("Implement SQLite storage in Python");
        t.setFileScope(fileScope);
        t.setRetryCount(retryCount);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put(OpsAuditorService.ATTEMPT_NUMBER_KEY, attemptNumber);
        payload.put(OpsAuditorService.RECOVERY_ATTEMPTS_KEY, Math.max(0, attemptNumber - 1));
        payload.put("judge_refutations", judgeRefutations);
        if (lastRefutation != null) {
            payload.put("last_judge_refutation", lastRefutation);
        }
        t.setPayload(payload);
        t.setStatus(TaskStatus.done);
        return t;
    }

    private TaskEntity terminalTask(ProjectEntity project, UUID id, Instant ts, UUID taggedCapsuleId) {
        TaskEntity t = new TaskEntity();
        t.setId(id);
        t.setProject(project);
        t.setStatus(TaskStatus.done);
        t.setCreatedAt(ts);
        t.setUpdatedAt(ts);
        if (taggedCapsuleId != null) {
            ObjectNode p = objectMapper.createObjectNode();
            p.set("kaizen_capsule_ids", objectMapper.createArrayNode().add(taggedCapsuleId.toString()));
            t.setPayload(p);
        }
        return t;
    }

    private TaskEntity blockedTask(ProjectEntity project, UUID id, Instant ts, UUID taggedCapsuleId) {
        TaskEntity t = new TaskEntity();
        t.setId(id);
        t.setProject(project);
        t.setStatus(TaskStatus.blocked);
        t.setCreatedAt(ts);
        t.setUpdatedAt(ts);
        if (taggedCapsuleId != null) {
            ObjectNode p = objectMapper.createObjectNode();
            p.set("kaizen_capsule_ids", objectMapper.createArrayNode().add(taggedCapsuleId.toString()));
            t.setPayload(p);
        }
        return t;
    }

    private PrReviewEntity review(boolean merged, String diffSummary) {
        PrReviewEntity r = new PrReviewEntity();
        r.setMerged(merged);
        r.setDiffSummary(diffSummary);
        r.setPrNumber(10);
        return r;
    }

    private JulesSessionEntity session(UUID taskId, int promptTokens, int completionTokens) {
        JulesSessionEntity s = new JulesSessionEntity();
        s.setId(UUID.randomUUID());
        s.setTaskId(taskId);
        s.setPromptTokens(promptTokens);
        s.setCompletionTokens(completionTokens);
        return s;
    }

    private SixSigmaAuditService.PhysicalKpis kpis(UUID projectId, double fpy, double tokPerMerged,
                                                   boolean fpyMeasured, boolean tokMeasured) {
        return new SixSigmaAuditService.PhysicalKpis(
                projectId, fpy, fpy * 100.0, 3L, 4L, fpyMeasured,
                tokPerMerged, Math.round(tokPerMerged * 3), 0L, 3L, tokMeasured,
                0.0, 0.0, 0L, true, 0L);
    }

    private KaizenExperienceCapsuleEntity seedCapsule(UUID projectId, String stack, String defect,
                                                      String antiPattern, String fixRule,
                                                      double qUtility, String status, double tokensDelta) {
        KaizenExperienceCapsuleEntity c = new KaizenExperienceCapsuleEntity();
        c.setId(UUID.randomUUID());
        c.setProjectId(projectId);
        c.setDefectCode(defect);
        c.setStackTag(stack);
        c.setAntiPatternDigest(antiPattern);
        c.setVerifiedFixRule(fixRule);
        c.setUtilityScore(qUtility);
        c.setStatus(status);
        c.setTokensDelta(tokensDelta);
        c.setCausalWitnessCount(1);
        c.setRequiredConfirmationTasks(3);
        c.setCreatedAt(Instant.now());
        capsuleStore.put(c.getId(), c);
        return c;
    }
}
