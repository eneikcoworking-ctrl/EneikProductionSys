package com.eneik.production.services.gate;

import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.FeatureEntity;
import com.eneik.production.models.persistence.LeanValue;
import com.eneik.production.models.persistence.PrReviewEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.RoleEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.models.persistence.WishlistEntity;
import com.eneik.production.models.persistence.WishlistSource;
import com.eneik.production.models.persistence.WishlistStatus;
import com.eneik.production.repositories.FeatureRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.repositories.PrReviewRepository;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.repositories.RoleRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.repositories.WishlistRepository;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class GateOrchestratorIntegrationTest {

    private static final List<String> BASE_CHECKS = List.of(
            "Business Value Check",
            "DoD Check",
            "Acceptance Criteria Check",
            "Repo URL Check",
            "Active Role Check"
    );

    /**
     * EpistemicLayerInvariantGate (E3 Phase 3). Runs for the PERIPHERY roles only - BARCAN-TAG-11, -05 and
     * -06 - so it joins the expected list for those roles and stays out of it for every other role. Added
     * to these expectations 2026-08-27, when the gate became reachable at all: while
     * FeatureService.calculateEpistemicEntrenchment returned a constant 46.25 no feature was ever
     * classified PERIPHERY, so the gate could register but never decide anything.
     */
    private static final String EPISTEMIC_LAYER_CHECK = "epistemic_layer_invariant";

    @Autowired
    private GateOrchestrator gateOrchestrator;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private RoleRepository roleRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WishlistRepository wishlistRepository;

    @Autowired
    private FeatureRepository featureRepository;

    @Autowired
    private JulesSessionRepository julesSessionRepository;

    @Autowired
    private PrReviewRepository prReviewRepository;

    @Autowired
    private com.eneik.production.kaizen.service.KaizenService kaizenService;

    @Autowired
    private com.eneik.production.kaizen.repository.KaizenExperienceCapsuleRepository kaizenExperienceCapsuleRepository;

    // 2026-08-02 (Charter Pattern #12): BackendContractGate no longer reads a self-reported
    // payload.changedFiles list - it resolves the task's real implementer session and fetches the real
    // PR diff via GitHubPullRequestService. Mocked here (real GitHub calls are disabled in the test
    // profile anyway) so fullGateRunsBackendGateForBackendTaskPastBuildPhase can simulate a real diff.
    @MockBean
    private GitHubPullRequestService gitHubPullRequestService;

    @Test
    void aRoleNoGateSupportsIsRecordedAsUnaskedRatherThanPassed() {
        // ACP-105. `allMatch` on an empty list returns true, so a task of a role no gate supports was
        // recorded as having passed every applicable check when none was applied - eight of the thirteen
        // roles have no gate at all. Same structure §1 rejects for falsifying a product that does not run:
        // a universal over an empty domain, trivially satisfied and informative about nothing.
        //
        // The boolean deliberately stays true: making it false would fail every task of eight roles and
        // stop the factory. What must be true is that the verdict now carries its denominator, so a reader
        // needing real evidence can tell "all passed" from "nobody was asked".
        TaskEntity task = createTask("BARCAN-TAG-09", basePayload());   // Technical Product Manager - no gate
        markProjectPastBuildPhase(task.getProject());

        gateOrchestrator.runQualityGate(task);

        TaskEntity refreshed = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(refreshed.getQualityGateReport().path("applicableChecksByStage").path("IMPLEMENTATION_RESULT").asInt(-1))
                .as("the delivery-stage denominator must travel with the verdict; the total would hide a spec-only check")
                .isZero();
        assertThat(refreshed.isVerifiedForDelivery())
                .as("nothing was asked, so nothing was verified")
                .isFalse();
        assertThat(refreshed.isDeliveryVerificationAbsent())
                .as("this is the third state a boolean has nowhere to put")
                .isTrue();
    }

    @Test
    void aRoleWithAGateCarriesANonZeroDenominator() {
        // The other side: where checks do apply, the count is positive and the verdict means what it says.
        // Without this, ACP-105 could be "satisfied" by reporting zero everywhere.
        TaskEntity task = createTask("BARCAN-TAG-11", basePayload());
        markProjectPastBuildPhase(task.getProject());
        stubDesignScreenshotsForTask(task);

        gateOrchestrator.runQualityGate(task);

        TaskEntity refreshed = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(refreshed.getQualityGateReport().path("applicableChecksByStage").path("IMPLEMENTATION_RESULT").asInt(-1)).isPositive();
    }

    @Test
    void fullGateRunsDesignGateForUiTaskPastBuildPhase() {
        TaskEntity task = createTask("BARCAN-TAG-11", basePayload());
        markProjectPastBuildPhase(task.getProject());
        stubDesignScreenshotsForTask(task);

        gateOrchestrator.runQualityGate(task);

        TaskEntity refreshed = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(refreshed.isQualityGatePassed()).isTrue();
        assertThat(refreshed.getQualityGateReport().path("passed").asBoolean()).isTrue();
        assertThat(checkNames(refreshed)).containsExactlyElementsOf(
                append(BASE_CHECKS, "design_excellence", EPISTEMIC_LAYER_CHECK)
        );
        assertThat(checkNames(refreshed)).doesNotContain("backend_contract", "not applicable");
    }

    @Test
    void fullGateRunsBackendGateForBackendTaskPastBuildPhase() {
        ObjectNode payload = basePayload();

        TaskEntity task = createTask("BARCAN-TAG-02", payload);
        markProjectPastBuildPhase(task.getProject());
        stubRealDiffForTask(task, "src/test/java/com/eneik/LeadControllerTest.java");

        gateOrchestrator.runQualityGate(task);

        TaskEntity refreshed = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(refreshed.isQualityGatePassed()).isTrue();
        assertThat(refreshed.getQualityGateReport().path("passed").asBoolean()).isTrue();
        assertThat(checkNames(refreshed)).containsExactlyElementsOf(
                append(BASE_CHECKS, "backend_contract")
        );
        assertThat(checkNames(refreshed)).doesNotContain("design_excellence", "not applicable");
    }

    @Test
    void fullGateSkipsSpecializedGatesForIrrelevantRole() {
        TaskEntity task = createTask("BARCAN-TAG-05", basePayload());
        markProjectPastBuildPhase(task.getProject());

        gateOrchestrator.runQualityGate(task);

        TaskEntity refreshed = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(refreshed.isQualityGatePassed()).isTrue();
        assertThat(checkNames(refreshed)).containsExactlyElementsOf(append(BASE_CHECKS, EPISTEMIC_LAYER_CHECK));
        assertThat(checkNames(refreshed)).doesNotContain("design_excellence", "backend_contract", "not applicable");
    }

    // Pass 3 (Stage 2): DesignExcellenceGate and BackendContractGate are NO LONGER build-phase exempt.
    // Every UI and backend task is verified against its real diff even during build phase.
    @Test
    void buildPhaseSkipsPolishGatesEvenForOtherwisePassingUiTask() {
        ObjectNode payload = basePayload();
        ArrayNode screenshots = payload.putArray("screenshotUrls");
        screenshots.addObject().put("url", "desktop_1440.png").put("size", 3000);
        screenshots.addObject().put("url", "mobile_375.png").put("size", 1800);

        TaskEntity task = createTask("BARCAN-TAG-11", payload);
        gateOrchestrator.runQualityGate(task);

        TaskEntity refreshed = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(checkNames(refreshed)).contains("design_excellence");
    }

    @Test
    void buildPhaseSkipsPolishGatesEvenForOtherwiseFailingBackendTask() {
        // No changedFiles, no *Test.java - now fails backend_contract even during build phase (Pass 3).
        TaskEntity task = createTask("BARCAN-TAG-02", basePayload());
        gateOrchestrator.runQualityGate(task);

        TaskEntity refreshed = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(refreshed.isQualityGatePassed()).isFalse();
        assertThat(checkNames(refreshed)).contains("backend_contract");
    }

    private void markProjectPastBuildPhase(ProjectEntity project) {
        WishlistEntity root = new WishlistEntity();
        root.setProjectId(project.getId());
        root.setSource(WishlistSource.client);
        root.setStatus(WishlistStatus.converted_to_task);
        root.setContent("Compiled client brief used by the build-phase fixture.");
        root = wishlistRepository.save(root);

        FeatureEntity feature = new FeatureEntity();
        feature.setProjectId(project.getId());
        feature.setRootWishlistId(root.getId());
        feature.setTitle("Fixture feature");
        feature = featureRepository.save(feature);

        WishlistEntity deliverable = new WishlistEntity();
        deliverable.setProjectId(project.getId());
        deliverable.setSource(WishlistSource.client);
        deliverable.setStatus(WishlistStatus.converted_to_task);
        deliverable.setFeatureId(feature.getId());
        deliverable.setContent("Client deliverable used to simulate a merged build phase.");
        deliverable.setCompiledByRole("BARCAN-TAG-09");
        deliverable = wishlistRepository.save(deliverable);

        // Deliberately a code-producing role (BARCAN-TAG-02), not BARCAN-TAG-09: the readiness ratio
        // (2026-07-24 fix) no longer counts DECISION-stage/non-code work toward "shipped", so simulating a
        // real merged client deliverable requires a role the engine actually recognizes as code-producing.
        RoleEntity role = roleRepository.findById("BARCAN-TAG-02").orElseThrow();
        TaskEntity mergedTask = new TaskEntity();
        mergedTask.setProject(project);
        mergedTask.setRole(role);
        mergedTask.setDescription("Deliverable task backing the merged build-phase simulation");
        mergedTask.setSourceWishlistId(deliverable.getId());
        mergedTask.setStatus(TaskStatus.done);
        mergedTask = taskRepository.save(mergedTask);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setTaskId(mergedTask.getId());
        session.setExternalSessionId("sessions/fixture");
        session.setStatus("completed");
        session = julesSessionRepository.save(session);

        PrReviewEntity review = new PrReviewEntity();
        review.setJulesSessionId(session.getId());
        review.setPrUrl("https://github.com/example/repo/pull/1");
        review.setCiStatus("success");
        review.setRiskLevel("low");
        review.setMerged(true);
        review.setHasCode(true);
        prReviewRepository.save(review);
    }

    // 2026-08-02 (Charter Pattern #12): simulates a real implementer PR whose diff genuinely contains
    // the given changed file path, so BackendContractGate's real-diff lookup has something to find.
    private void stubRealDiffForTask(TaskEntity task, String changedFilePath) {
        JulesSessionEntity session = new JulesSessionEntity();
        session.setTaskId(task.getId());
        session.setExternalSessionId("sessions/fixture-backend-gate-" + task.getId());
        session.setStatus("pr_opened");
        session.setPrUrl("https://github.com/example/repo/pull/99");
        julesSessionRepository.save(session);
        when(gitHubPullRequestService.parsePullNumber("https://github.com/example/repo/pull/99")).thenReturn(99);
        when(gitHubPullRequestService.fetchDiffText(any(), eq(99)))
                .thenReturn(Optional.of("+++ b/" + changedFilePath + "\n"));
    }

    // 2026-08-14 (bug-hunt sweep): fullGateRunsDesignGateForUiTaskPastBuildPhase used to stub a now-dead
    // payload.screenshotUrls field from before the 2026-08-03 DesignExcellenceGate rewrite (see that
    // class's own doc comment) - with no PR/session stub at all, the gate deterministically failed with
    // "no PR found to verify design screenshots against" and this test was silently exercising nothing.
    // Mirrors stubRealDiffForTask's real-PR-diff pattern, plus the two real screenshot-file fetches
    // DesignExcellenceGate.check actually performs.
    private void stubDesignScreenshotsForTask(TaskEntity task) {
        JulesSessionEntity session = new JulesSessionEntity();
        session.setTaskId(task.getId());
        session.setExternalSessionId("sessions/fixture-design-gate-" + task.getId());
        session.setStatus("pr_opened");
        session.setPrUrl("https://github.com/example/repo/pull/50");
        julesSessionRepository.save(session);

        String designCheckDir = DesignExcellenceGate.designCheckDir(task);
        String desktopPath = designCheckDir + "desktop-1440.png";
        String mobilePath = designCheckDir + "mobile-375.png";
        String layoutPath = DesignExcellenceGate.layoutCheckPath(task);
        String headRef = "feature/design-" + task.getId();

        when(gitHubPullRequestService.parsePullNumber("https://github.com/example/repo/pull/50")).thenReturn(50);
        when(gitHubPullRequestService.fetchDiffText(any(), eq(50)))
                .thenReturn(Optional.of("+++ b/" + desktopPath + "\n+++ b/" + mobilePath + "\n+++ b/" + layoutPath + "\n"));
        when(gitHubPullRequestService.fetchPullRequestByNumber(any(), eq(50)))
                .thenReturn(Optional.of(new GitHubPullRequestService.GitHubPullRequest(
                        "https://github.com/example/repo/pull/50", 50, "Design gate fixture PR", headRef,
                        "fixture-author", false, "main", false, java.time.Instant.now())));
        when(gitHubPullRequestService.fetchFileBytes(any(), eq(headRef), eq(desktopPath)))
                .thenReturn(Optional.of(new byte[3000]));
        when(gitHubPullRequestService.fetchFileBytes(any(), eq(headRef), eq(mobilePath)))
                .thenReturn(Optional.of(new byte[1800]));
        when(gitHubPullRequestService.fetchFileContent(any(), eq(headRef), eq(layoutPath)))
                .thenReturn(Optional.of("[{\"id\":\"header\",\"left\":0,\"top\":0,\"width\":375,\"height\":60},{\"id\":\"content\",\"left\":0,\"top\":60,\"width\":375,\"height\":400}]"));
    }

    private ObjectNode basePayload() {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("lean_value", LeanValue.essential.name());
        payload.put("dod", "Given API error 400 is handled, When auth validation fails, Then the task is done");
        payload.put("acceptance_criteria", "Given valid auth, When validation runs, Then success is visible");
        return payload;
    }

    // 2026-08-18: the same boolean is written by two entry points answering two different questions -
    // runTaskSpecGate at task CREATION ("is this well specified?") and runQualityGate at implementer
    // COMPLETION ("did the work pass every applicable check?"). Both writes are true, which is why the
    // substitution cannot be caught by checking whether the value is correct. These two tests check what
    // the verdict is ABOUT.
    @Test
    void specGateVerdictSaysItCoversOnlyTheSpecification() {
        TaskEntity task = createTask("BARCAN-TAG-01", basePayload());

        gateOrchestrator.runTaskSpecGate(task);

        TaskEntity refreshed = taskRepository.findById(task.getId()).orElseThrow();
        JsonNode stages = refreshed.getQualityGateReport().path("stages");
        assertThat(stages.isArray()).isTrue();
        assertThat(StreamSupport.stream(stages.spliterator(), false).map(JsonNode::asText).toList())
                .containsExactly("TASK_SPEC");
        // The point of the finding: this task can be perfectly specified and still have delivered nothing.
        // BARCAN-TAG-01 is the tag the live blocking task f163e834 carries.
        assertThat(refreshed.isQualityGatePassed()).isTrue();
    }

    @Test
    void fullGateVerdictSaysItCoversEveryStage() {
        TaskEntity task = createTask("BARCAN-TAG-01", basePayload());

        gateOrchestrator.runQualityGate(task);

        TaskEntity refreshed = taskRepository.findById(task.getId()).orElseThrow();
        JsonNode stages = refreshed.getQualityGateReport().path("stages");
        assertThat(StreamSupport.stream(stages.spliterator(), false).map(JsonNode::asText).toList())
                .containsExactlyInAnyOrderElementsOf(
                        java.util.Arrays.stream(GateStage.values()).map(Enum::name).toList());
    }

    @Test
    void flywayV152PersistsContrastiveExperienceCapsulesAndEnforcesParetoAutoRevertInH2() {
        TaskEntity attempt2Task = createTask("BARCAN-TAG-02", basePayload());
        ObjectNode payload = (ObjectNode) attempt2Task.getPayload();
        payload.put("attempt_number", 2);
        payload.put("recovery_attempts", 1);
        payload.put("judge_refutations", 1);
        payload.put("last_judge_refutation", "Contract drift: POST /measurements returned HTTP 500 on invalid JSON");
        attempt2Task.setPayload(payload);
        attempt2Task.setRetryCount(1);
        attempt2Task.setFileScope("[\"app/server.py\",\"tests/test_server.py\"]");
        attempt2Task.setStatus(TaskStatus.done);
        attempt2Task = taskRepository.saveAndFlush(attempt2Task);

        PrReviewEntity mergedReview = new PrReviewEntity();
        mergedReview.setPrUrl("https://github.com/eneikdru/pass64-h2/pull/42");
        mergedReview.setPrNumber(42);
        mergedReview.setMerged(true);
        mergedReview.setDiffSummary("Validated JSON payload in app/server.py and added 400 test");

        var recorded = kaizenService.recordContrastiveCapsuleFromMergedRecovery(
                attempt2Task, mergedReview, null, List.of());
        assertThat(recorded).isPresent();
        var capsule = kaizenExperienceCapsuleRepository.findById(recorded.get().getId()).orElseThrow();
        assertThat(capsule.getStatus()).isEqualTo(
                com.eneik.production.kaizen.model.KaizenExperienceCapsuleEntity.STATUS_ACTIVE);
        assertThat(capsule.getDefectCode()).isEqualTo("D003");
        assertThat(capsule.getStackTag()).isEqualTo("python");

        // Verify top-2 retrieval (<= 180 tokens) directly from H2 V152 table
        var bundle = kaizenService.selectTopCapsulesForTask(
                attempt2Task.getProject().getId(), "python", List.of("D003"));
        assertThat(bundle.capsuleIds()).containsExactly(capsule.getId());
        assertThat(bundle.estimatedTokens()).isLessThanOrEqualTo(
                com.eneik.production.kaizen.service.KaizenService.MAX_INJECTED_CAPSULE_TOKENS);

        // Set high baseline FPY=0.95 and create 3 failed follow-up tasks -> Pareto regression -> auto REVERTED in H2
        capsule.setBaselineFpy(0.95);
        capsule.setBaselineTokensPerMerged(80_000.0);
        kaizenExperienceCapsuleRepository.saveAndFlush(capsule);

        RoleEntity role = roleRepository.findById("BARCAN-TAG-02").orElseThrow();
        for (int i = 0; i < 3; i++) {
            TaskEntity follow = new TaskEntity();
            follow.setProject(attempt2Task.getProject());
            follow.setRole(role);
            follow.setDescription("Follow-up task " + i);
            ObjectNode fp = basePayload();
            fp.set("kaizen_capsule_ids", objectMapper.createArrayNode().add(capsule.getId().toString()));
            follow.setPayload(fp);
            follow.setStatus(TaskStatus.failed);
            taskRepository.saveAndFlush(follow);
        }

        var eval = kaizenService.evaluateActiveCapsulesOnParetoFront(attempt2Task.getProject().getId());
        assertThat(eval.revertedCount()).isEqualTo(1);

        var reloaded = kaizenExperienceCapsuleRepository.findById(capsule.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(
                com.eneik.production.kaizen.model.KaizenExperienceCapsuleEntity.STATUS_REVERTED);
        assertThat(kaizenService.selectTopCapsulesForTask(
                attempt2Task.getProject().getId(), "python", List.of("D003")).capsuleIds()).isEmpty();
    }

    private TaskEntity createTask(String roleTag, ObjectNode payload) {
        ProjectEntity project = new ProjectEntity();
        String suffix = UUID.randomUUID().toString();
        project.setName("Gate Test " + suffix);
        project.setSlug("gate-test-" + suffix);
        project.setRepositoryName("gate-test-repo-" + suffix);
        project.setRepoUrl("https://github.com/eneikcoworking-ctrl/gate-test-" + suffix);
        project = projectRepository.save(project);

        RoleEntity role = roleRepository.findById(roleTag).orElseThrow();

        TaskEntity task = new TaskEntity();
        task.setProject(project);
        task.setRole(role);
        task.setDescription("Gate orchestration test");
        task.setPayload(payload);
        task.setStatus(TaskStatus.queued);
        return taskRepository.save(task);
    }

    private List<String> checkNames(TaskEntity task) {
        JsonNode checks = task.getQualityGateReport().path("checks");
        return StreamSupport.stream(checks.spliterator(), false)
                .map(node -> node.path("name").asText())
                .toList();
    }

    private List<String> append(List<String> checks, String... specializedChecks) {
        List<String> orderedChecks = new ArrayList<>(checks);
        orderedChecks.addAll(List.of(specializedChecks));
        return orderedChecks;
    }
}
