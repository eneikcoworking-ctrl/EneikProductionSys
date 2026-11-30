package com.eneik.production.services;

import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.*;
import com.eneik.production.services.compiler.TechnicalLeadCompiler;
import com.eneik.production.services.monitor.PrReviewPipelineService;
import com.eneik.production.dto.monitor.PrDataDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import com.eneik.production.services.settings.SystemSettingsService;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "auto-recovery.followup.enabled=true")
@ActiveProfiles("test")
@Transactional
class AutonomousPipelineIntegrationTest {

    /** The live feature WIP limit, so the fixture below tracks configuration instead of a frozen literal. */
    @org.springframework.beans.factory.annotation.Value("${orchestration.wip-limit-feature-in-flight:15}")
    private int featureWipLimit;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private RoleRepository roleRepository;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private PrReviewRepository prReviewRepository;

    @Autowired
    private TechnicalLeadCompiler technicalLeadCompiler;

    @Autowired
    private ContinuousOrchestrationService continuousOrchestrationService;

    @Autowired
    private ProjectFlowService projectFlowService;

    @org.springframework.boot.test.mock.mockito.MockBean
    private MLPredictionServiceClient mlPredictionServiceClient;

    @Autowired
    private PrReviewPipelineService prReviewPipelineService;

    @Autowired
    private AutoMergeService autoMergeService;

    @Autowired
    private ClaimRepository claimRepository;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @Autowired
    private JulesSessionRepository julesSessionRepository;

    @Autowired
    private WishlistRepository wishlistRepository;

    @Autowired
    private com.eneik.production.repositories.FeatureRepository featureRepository;

    @Autowired
    private FalsificationCycleService falsificationCycleService;

    @Autowired
    private FalsificationRunRepository falsificationRunRepository;

    @Autowired
    private CodeIntegrityFindingRepository codeIntegrityFindingRepository;

    @Autowired
    private SystemSettingsService settingsService;

    @BeforeEach
    void setUp() {
        claimRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM task_conflicts");
        jdbcTemplate.update("DELETE FROM jules_sessions");
        prReviewRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM falsification_runs");
        taskRepository.deleteAll();

        wishlistRepository.deleteAll();
        accountRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM github_access_status");
        projectRepository.deleteAll();
    }

    @Test
    void testFullAutonomousPipelineLoop() {
        // 1. Setup Project
        ProjectEntity project = new ProjectEntity();
        project.setName("Autonomous Verification");
        project.setSlug("auto-verify");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("auto-verify-repo");
        project = projectRepository.saveAndFlush(project);

        // 2. Seed a queued task directly. This test exercises the PR-review/auto-merge pipeline (steps
        // 5-7), not wishlist compilation - real client wishlists now route through a dedicated Jules
        // compiler account (see ProjectFlowService.dispatchWishlistCompiler) instead of becoming a task
        // synchronously via orchestrate(), so that step is bypassed here.
        UUID projectId = project.getId();
        TaskEntity task = new TaskEntity();
        task.setProject(project);
        task.setRole(roleRepository.findById("BARCAN-TAG-00").orElseThrow());
        task.setTitle("Verification-Task-Alpha-2026");
        task.setDescription("Verification-Task-Alpha-2026");
        task.setStatus(TaskStatus.queued);
        task = taskRepository.saveAndFlush(task);

        // 5. Simulate PR Opening (AI Reviewer Dispatch)
        PrDataDto prData = new PrDataDto();
        prData.setCiStatus("success");
        prData.setDiffSummary("Some changes. CORE ARCHITECTURE VERIFIED. APPROVED.");
        prData.setLinesChanged(10);
        prData.setFilesChanged(1);
        prData.setHasTestChanges(false);
        prData.setChangedFiles(Collections.emptyList());

        JulesSessionEntity session = new JulesSessionEntity();
        session.setTaskId(task.getId());
        session.setStatus("pr_opened");
        session.setExternalSessionId("mock-session-auto-verify");
        session = julesSessionRepository.saveAndFlush(session);

        prReviewPipelineService.onPrOpened("https://github.com/auto-verify-repo/pull/1", session.getId(), prData);

        // 6. Trigger Auto-Merge
        autoMergeService.processAutoMerge();

        // 7. Verify PR Merged
        PrReviewEntity review = prReviewRepository.findAll().stream()
                .filter(r -> r.getPrUrl().contains("auto-verify-repo"))
                .findFirst().orElseThrow();
        assertThat(review.getMerged()).isTrue();
    }

    @Test
    void housekeepingCarriersWaitWhileClientScopeIsStillDecomposing() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Client Scope First");
        project.setSlug("client-scope-first");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("client-scope-first-repo");
        project = projectRepository.saveAndFlush(project);

        WishlistEntity pendingClientBrief = new WishlistEntity();
        pendingClientBrief.setProjectId(project.getId());
        pendingClientBrief.setSource(WishlistSource.client);
        pendingClientBrief.setContent("Authoritative client scope still needs decomposition.");
        pendingClientBrief.setStatus(WishlistStatus.pending);
        wishlistRepository.saveAndFlush(pendingClientBrief);

        TaskEntity audit = new TaskEntity();
        audit.setProject(project);
        audit.setRole(roleRepository.findById("BARCAN-TAG-09").orElseThrow());
        audit.setTitle("Falsification Audit");
        audit.setDescription("Housekeeping must not outrank client scope.");
        audit.setStatus(TaskStatus.queued);
        // A queued task whose target context is UNDETERMINED is quarantined to BLOCKED by
        // ContinuousOrchestrationService before any priority rule is consulted, so the carrier must state one.
        audit.setTargetContext(com.eneik.production.models.persistence.TargetContext.PRODUCT_CODEBASE);
        com.fasterxml.jackson.databind.node.ObjectNode payload =
                new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        payload.put(ProjectFlowService.WISHLIST_COMPILER_PAYLOAD_KEY, ProjectFlowService.FALSIFICATION_AUDIT_TASK_TYPE);
        audit.setPayload(payload);
        audit = taskRepository.saveAndFlush(audit);

        projectFlowService.dispatchQueuedTasks(project.getId());

        TaskEntity refreshedAudit = taskRepository.findById(audit.getId()).orElseThrow();
        assertThat(refreshedAudit.getStatus()).isEqualTo(TaskStatus.queued);
        // The old assertion here was "Waiting for client-scope decomposition to finish", written when a
        // boolean hold skipped every housekeeping carrier while any brief was still open. That hold was
        // removed twice by design (2026-08-28 and 2026-08-29, see queuedDispatchClass): open briefs never
        // empty, so the hold could only ever say "never". What survives is that a housekeeping carrier is
        // pinned to the reserved compiler account and never falls back to the general pool the pending
        // client brief needs - here that account is not provisioned, so the carrier stays queued and says why.
        assertThat(refreshedAudit.getJulesDispatchStatus()).contains("Compiler account");
        assertThat(claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(audit.getId())).isEmpty();
        assertThat(julesSessionRepository.findByTaskId(audit.getId())).isEmpty();
    }

    @Test
    void testComplexDomainSpikeStatus() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Complex Project");
        project.setSlug("complex-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("complex-repo");
        project = projectRepository.saveAndFlush(project);

        TaskEntity task = new TaskEntity();
        task.setProject(project);
        task.setRole(roleRepository.findById("BARCAN-TAG-02").orElseThrow());
        task.setDescription("Complex Spike Task");
        task.setStatus(TaskStatus.review);
        task.setCynefinDomain("complex");
        task = taskRepository.saveAndFlush(task);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setTaskId(task.getId());
        session.setStatus("pr_opened");
        session.setExternalSessionId("mock-session-complex");
        session = julesSessionRepository.saveAndFlush(session);

        PrReviewEntity review = new PrReviewEntity();
        review.setPrUrl("https://github.com/complex-repo/pull/1");
        review.setJulesSessionId(session.getId());
        review.setCiStatus("success");
        review.setDiffSummary("CORE ARCHITECTURE VERIFIED. APPROVED.");
        review.setRiskLevel("low");
        review = prReviewRepository.saveAndFlush(review);

        autoMergeService.processAutoMerge();

        TaskEntity updatedTask = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(updatedTask.getStatus()).isEqualTo(TaskStatus.spike_completed);

        PrReviewEntity updatedReview = prReviewRepository.findById(review.getId()).orElseThrow();
        assertThat(updatedReview.getMerged()).isFalse();

        // Once a review's task has reached spike_completed, processAutoMerge() must stop re-evaluating it
        // every scheduled cycle - it used to log "Merging PR... Not merging branch" forever, identically,
        // because review.merged stays false (it genuinely wasn't merged) so the pendingReviews query kept
        // matching it. Re-running the cycle must be a true no-op now: same terminal state, nothing re-touched.
        autoMergeService.processAutoMerge();
        assertThat(taskRepository.findById(task.getId()).orElseThrow().getStatus()).isEqualTo(TaskStatus.spike_completed);
        assertThat(prReviewRepository.findById(review.getId()).orElseThrow().getMerged()).isFalse();
    }

    @Test
    void testChaoticDomainImmediateMergeAndDebt() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Chaotic Project");
        project.setSlug("chaotic-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("chaotic-repo");
        project = projectRepository.saveAndFlush(project);

        TaskEntity task = new TaskEntity();
        task.setProject(project);
        task.setRole(roleRepository.findById("BARCAN-TAG-02").orElseThrow());
        task.setDescription("Chaotic Fix Task");
        task.setStatus(TaskStatus.review);
        task.setCynefinDomain("chaotic");
        task = taskRepository.saveAndFlush(task);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setTaskId(task.getId());
        session.setStatus("pr_opened");
        session.setExternalSessionId("mock-session-chaotic");
        session = julesSessionRepository.saveAndFlush(session);

        PrReviewEntity review = new PrReviewEntity();
        review.setPrUrl("https://github.com/chaotic-repo/pull/2");
        review.setJulesSessionId(session.getId());
        review.setCiStatus("success");
        review.setDiffSummary("CI Success but no approval token");
        review.setRiskLevel("low");
        review = prReviewRepository.saveAndFlush(review);

        autoMergeService.processAutoMerge();

        PrReviewEntity updatedReview = prReviewRepository.findById(review.getId()).orElseThrow();
        assertThat(updatedReview.getMerged()).isTrue();

        TaskEntity updatedTask = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(updatedTask.getStatus()).isEqualTo(TaskStatus.done);

        List<WishlistEntity> wishlistItems = wishlistRepository.findByProjectId(project.getId()).stream()
                .filter(w -> w.getSource() == WishlistSource.chaotic_debt)
                .toList();
        assertThat(wishlistItems).isEmpty();
    }

    @Test
    void testRolePhilosophicalFilterMismatch() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Philosophical Filter Project");
        project.setSlug("philosophical-filter-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("philosophical-filter-repo");
        project = projectRepository.saveAndFlush(project);

        TaskEntity task = new TaskEntity();
        task.setProject(project);
        task.setRole(roleRepository.findById("BARCAN-TAG-02").orElseThrow());
        task.setDescription("Standard Task with Mismatch");
        task.setStatus(TaskStatus.review);
        task = taskRepository.saveAndFlush(task);

        JulesSessionEntity session = new JulesSessionEntity();
        session.setTaskId(task.getId());
        session.setStatus("pr_opened");
        session.setExternalSessionId("mock-session-mismatch");
        session = julesSessionRepository.saveAndFlush(session);

        PrReviewEntity review = new PrReviewEntity();
        review.setPrUrl("https://github.com/philosophical-filter-repo/pull/3");
        review.setJulesSessionId(session.getId());
        review.setCiStatus("success");
        review.setDiffSummary("CORE ARCHITECTURE VERIFIED. APPROVED. refusal_violation: hardcoded hex found.");
        review.setRiskLevel("low");
        review = prReviewRepository.saveAndFlush(review);

        autoMergeService.processAutoMerge();

        PrReviewEntity updatedReview = prReviewRepository.findById(review.getId()).orElseThrow();
        assertThat(updatedReview.getMerged()).isTrue();

        List<WishlistEntity> wishlistItems = wishlistRepository.findByProjectId(project.getId());
        assertThat(wishlistItems).isEmpty();
    }

    @Test
    void blockedWorkDoesNotCreateOutOfCycleRecoveryIdentities() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Blocked Recovery Project");
        project.setSlug("blocked-recovery-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("blocked-recovery-repo");
        project = projectRepository.saveAndFlush(project);

        AccountEntity account = new AccountEntity();
        account.setName("Recovery Jules");
        account.setCapabilities("*");
        account.setStatus(AccountStatus.idle);
        account.setEnabled(true);
        account = accountRepository.saveAndFlush(account);

        TaskEntity blockedTask = new TaskEntity();
        blockedTask.setProject(project);
        blockedTask.setRole(roleRepository.findById("BARCAN-TAG-11").orElseThrow());
        blockedTask.setDescription("Oversized frontend task that exceeded the Jules session dialogue budget.");
        blockedTask.setStatus(TaskStatus.blocked);
        blockedTask.setRetryCount(3);
        blockedTask.setJulesDispatchStatus("Jules circuit breaker: dialog_limit_exceeded");
        blockedTask = taskRepository.saveAndFlush(blockedTask);
        UUID projectId = project.getId();
        UUID blockedTaskId = blockedTask.getId();

        continuousOrchestrationService.continuousOrchestrate();

        TaskEntity oldTask = taskRepository.findById(blockedTaskId).orElseThrow();
        assertThat(oldTask.getStatus()).isEqualTo(TaskStatus.failed);
        assertThat(oldTask.getJulesDispatchStatus()).contains("no child work created");

        List<WishlistEntity> recoveryWishlist = wishlistRepository.findByProjectId(projectId).stream()
                .filter(w -> w.getSource() == WishlistSource.role_mismatch_followup)
                .toList();
        assertThat(recoveryWishlist).isEmpty();

        List<TaskEntity> replacementTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId).stream()
                .filter(task -> !task.getId().equals(blockedTaskId))
                // orchestrate() unconditionally ensures an environment-bootstrap task exists for every active
                // project, independent of the blocked-work recovery this test is exercising.
                .filter(task -> task.getPayload() == null
                        || !"BOOTSTRAP-ENVIRONMENT-BOUNDARY".equals(task.getPayload().path("toc_constraint_ref").asText()))
                .toList();
        assertThat(replacementTasks).isEmpty();
    }

    @Test
    void testOrchestrateDoesNotCreateBootstrapTaskWhenWishlistIsEmpty() {
        // Lean: no wishlist means no real demand yet - orchestrate() must not spend a real Jules
        // dispatch on a bootstrap task nobody asked for. Confirmed live: this used to fire on the very
        // first background orchestration cycle for a brand-new, still-empty project, confusing the
        // operator during the test-twenty-fifth experiment ("I haven't written a wishlist yet - why is
        // a session already running?").
        ProjectEntity project = new ProjectEntity();
        project.setName("Empty Wishlist Project");
        project.setSlug("empty-wishlist-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("empty-wishlist-repo");
        project = projectRepository.saveAndFlush(project);

        projectFlowService.orchestrate(project.getId());

        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        assertThat(tasks).isEmpty();
    }

    @Test
    void testFalsificationCycleSkipsHonestlyWhenNoRealCodeChangesAvailable() {
        // Enable falsification cycle
        settingsService.save("falsification_cycle_enabled", "true");

        // Setup Project - GitHub is disabled by default in the test profile and no local workspace
        // exists, so there is genuinely no real diff to audit.
        ProjectEntity project = new ProjectEntity();
        project.setName("Falsification Project");
        project.setSlug("falsification-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("falsification-repo");
        project = projectRepository.saveAndFlush(project);

        // This is the exact bug that was fixed: the old implementation would fall back to a database
        // query returning an unrelated PR-review remark string and hand it to Jules labelled as "the
        // diff to audit". The correct behavior is to skip the cycle honestly rather than audit nothing.
        falsificationCycleService.executeCycleForProject(project);

        final UUID targetProjectId = project.getId();
        List<TaskEntity> auditTasks = taskRepository.findAll().stream()
                .filter(t -> t.getProject() != null && t.getProject().getId().equals(targetProjectId))
                .filter(projectFlowService::isFalsificationAuditTask)
                .toList();
        assertThat(auditTasks).isEmpty();
    }

    @Test
    void testApplyAuditViolationsCreatesWishlistFollowUpsAndRunRecord() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Falsification Apply Project");
        project.setSlug("falsification-apply-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("falsification-apply-repo");
        project = projectRepository.saveAndFlush(project);

        // Simulates JulesDispatchService.completeFalsificationAudit parsing a real eneikdru report PR:
        // one refusal-criteria violation per active role (should be 13, since BARCAN-TAG-12 was added),
        // plus one stub finding with no cited PR number (2026-08-05 code-integrity instrumentation) - mixed
        // types in one call, exercising the real Spring-wired JPA path end-to-end, not a mock.
        List<FalsificationCycleService.AuditViolation> violations = new java.util.ArrayList<>(roleRepository.findAll().stream()
                .filter(RoleEntity::isActive)
                .map(role -> new FalsificationCycleService.AuditViolation(
                        role.getTag(), "refusal_criteria", "hardcoded hex color used.",
                        "", "", "", "", "", "", null))
                .toList());
        violations.add(new FalsificationCycleService.AuditViolation(
                "BARCAN-TAG-11", "stub", "fake handler returns hardcoded success",
                "", "", "", "", "", "", null));

        falsificationCycleService.applyAuditViolations(project, violations, 42);

        // 1. Roles checked count should be 13
        List<FalsificationRunEntity> runs = falsificationRunRepository.findByProjectId(project.getId());
        assertThat(runs).hasSize(1);
        FalsificationRunEntity run = runs.get(0);
        assertThat(run.getRolesCheckedCount()).isEqualTo(13);

        // 2. One audit creates one bounded, consolidated wishlist. Orchestrate later decomposes it.
        assertThat(run.getTasksCreatedCount()).isEqualTo(1);
        assertThat(run.getViolationsFoundCount()).isEqualTo(14);

        // 3. The stub finding persisted as its own row, distinct from the 13 refusal_criteria violations,
        // unattributed (no prNumber cited) rather than dropped.
        List<CodeIntegrityFindingEntity> findings = codeIntegrityFindingRepository.findByProjectId(project.getId());
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).getFindingType()).isEqualTo("stub");
        assertThat(findings.get(0).getFeatureId()).isNull();
        assertThat(findings.get(0).getFalsificationRunId()).isEqualTo(run.getId());

        final UUID targetProjectId = project.getId();
        List<TaskEntity> tasks = taskRepository.findAll().stream()
                .filter(t -> t.getProject() != null && t.getProject().getId().equals(targetProjectId))
                .filter(t -> "chaotic".equals(t.getCynefinDomain()))
                .toList();
        assertThat(tasks).isEmpty();
        List<WishlistEntity> followUps = wishlistRepository.findByProjectId(project.getId()).stream()
                .filter(w -> w.getSource() == WishlistSource.self_falsification)
                .toList();
        assertThat(followUps).hasSize(1);
        assertThat(followUps.get(0).getContent()).contains("Finding 1 [", "Finding 13 [");
    }

    @Test
    void dispatchQuarantinesOutOfCycleRoleWorkButPreservesEnvironmentBootstrap() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Iteration Admission Project");
        project.setSlug("iteration-admission-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("iteration-admission-repo");
        project = projectRepository.saveAndFlush(project);

        WishlistEntity concern = new WishlistEntity();
        concern.setProjectId(project.getId());
        concern.setSource(WishlistSource.role);
        concern.setSourceRoleTag("BARCAN-TAG-11");
        concern.setStatus(WishlistStatus.converted_to_task);
        concern.setContent("Non-blocking design concern from an earlier review.");
        concern = wishlistRepository.saveAndFlush(concern);

        TaskEntity concernTask = new TaskEntity();
        concernTask.setProject(project);
        concernTask.setRole(roleRepository.findById("BARCAN-TAG-11").orElseThrow());
        concernTask.setDescription("Out-of-cycle UI follow-up");
        concernTask.setSourceWishlistId(concern.getId());
        concernTask.setStatus(TaskStatus.queued);
        concernTask = taskRepository.saveAndFlush(concernTask);

        WishlistEntity bootstrap = new WishlistEntity();
        bootstrap.setProjectId(project.getId());
        bootstrap.setSource(WishlistSource.role);
        bootstrap.setSourceRoleTag("BARCAN-TAG-01");
        bootstrap.setStatus(WishlistStatus.converted_to_task);
        bootstrap.setTocConstraintRef("BOOTSTRAP-ENVIRONMENT-BOUNDARY");
        bootstrap.setContent("EMS bootstrap: define the repository execution boundary and local runtime contract before feature implementation.");
        bootstrap = wishlistRepository.saveAndFlush(bootstrap);

        TaskEntity bootstrapTask = new TaskEntity();
        bootstrapTask.setProject(project);
        bootstrapTask.setRole(roleRepository.findById("BARCAN-TAG-01").orElseThrow());
        bootstrapTask.setDescription("Environment bootstrap fallback");
        bootstrapTask.setSourceWishlistId(bootstrap.getId());
        bootstrapTask.setStatus(TaskStatus.queued);
        bootstrapTask = taskRepository.saveAndFlush(bootstrapTask);

        projectFlowService.dispatchQueuedTasks(project.getId());

        TaskEntity quarantined = taskRepository.findById(concernTask.getId()).orElseThrow();
        assertThat(quarantined.getStatus()).isEqualTo(TaskStatus.failed);
        assertThat(quarantined.getJulesDispatchStatus()).contains("out-of-cycle generated work is quarantined");
        assertThat(wishlistRepository.findById(concern.getId()).orElseThrow().getStatus())
                .isEqualTo(WishlistStatus.dismissed);
        assertThat(julesSessionRepository.findByTaskId(concernTask.getId())).isEmpty();

        assertThat(taskRepository.findById(bootstrapTask.getId()).orElseThrow().getStatus())
                .isEqualTo(TaskStatus.queued);
        assertThat(wishlistRepository.findById(bootstrap.getId()).orElseThrow().getStatus())
                .isEqualTo(WishlistStatus.converted_to_task);
    }

    @Test
    void testWishlistGroupingAndKanoPriority() {
        // Setup Project
        ProjectEntity project = new ProjectEntity();
        project.setName("Grouping Project");
        project.setSlug("grouping-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("grouping-repo");
        project = projectRepository.saveAndFlush(project);

        // Create similar pending wishlist items (Hex colors violations)
        WishlistEntity item1 = new WishlistEntity();
        item1.setProjectId(project.getId());
        item1.setSource(WishlistSource.self_falsification);
        item1.setSourceRoleTag("BARCAN-TAG-01");
        item1.setContent("Compliance violation detected for role BARCAN-TAG-01. Violates: hex colors used in frontend CSS.");
        item1.setStatus(WishlistStatus.pending);
        item1.setLeanValue(LeanValue.essential);
        item1.setDod("Acceptance check BARCAN-TAG-01");
        item1.setAcceptanceCriteria("No hex colors");
        item1.setTocConstraintRef("some-ref");
        item1.setJtbd("some jtbd");
        item1.setSixSigmaMetric("some metric");
        item1.setCompiledByRole("BARCAN-TAG-09");
        item1 = wishlistRepository.saveAndFlush(item1);

        WishlistEntity item2 = new WishlistEntity();
        item2.setProjectId(project.getId());
        item2.setSource(WishlistSource.self_falsification);
        item2.setSourceRoleTag("BARCAN-TAG-11");
        item2.setContent("Compliance violation detected for role BARCAN-TAG-11. Violates: hex color found in styles.");
        item2.setStatus(WishlistStatus.pending);
        item2.setLeanValue(LeanValue.essential);
        item2.setDod("Acceptance check BARCAN-TAG-11 reference docs/DESIGN_SYSTEM.md");
        item2.setAcceptanceCriteria("No hex colors");
        item2.setTocConstraintRef("some-ref");
        item2.setJtbd("some jtbd");
        item2.setSixSigmaMetric("some metric");
        item2.setCompiledByRole("BARCAN-TAG-09");
        item2 = wishlistRepository.saveAndFlush(item2);

        // Create an independent wishlist item (completely different text)
        WishlistEntity item3 = new WishlistEntity();
        item3.setProjectId(project.getId());
        item3.setSource(WishlistSource.self_falsification);
        item3.setSourceRoleTag("BARCAN-TAG-02");
        item3.setContent("Methodological contradiction: real compare instead of mock diff.");
        item3.setStatus(WishlistStatus.pending);
        item3.setLeanValue(LeanValue.essential);
        item3.setDod("Acceptance check BARCAN-TAG-02");
        item3.setAcceptanceCriteria("Real comparison");
        item3.setTocConstraintRef("some-ref");
        // A compiled slice is identified by jtbd + acceptance criteria (ProjectFlowService.identityText), so an
        // independent requirement must not share a boilerplate jtbd with the hex-colour findings above - that
        // shared string alone pushed the pair over the 0.25 identity threshold and got real work merged away.
        item3.setJtbd("Trust the real diff rather than a mocked one");
        item3.setSixSigmaMetric("some metric");
        item3.setCompiledByRole("BARCAN-TAG-09");
        item3 = wishlistRepository.saveAndFlush(item3);

        // Run orchestration
        projectFlowService.orchestrate(project.getId());

        // Verify wishlist statuses
        WishlistEntity loaded1 = wishlistRepository.findById(item1.getId()).orElseThrow();
        WishlistEntity loaded2 = wishlistRepository.findById(item2.getId()).orElseThrow();
        WishlistEntity loaded3 = wishlistRepository.findById(item3.getId()).orElseThrow();

        // One of the similar items should be converted_to_task, the other dismissed
        boolean check1 = loaded1.getStatus() == WishlistStatus.converted_to_task && loaded2.getStatus() == WishlistStatus.dismissed;
        boolean check2 = loaded2.getStatus() == WishlistStatus.converted_to_task && loaded1.getStatus() == WishlistStatus.dismissed;
        assertThat(check1 || check2).isTrue();

        // Independent item should be converted_to_task
        assertThat(loaded3.getStatus()).isEqualTo(WishlistStatus.converted_to_task);

        // Verify the tasks created
        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        // Filter out bootstrap tasks
        List<TaskEntity> nonBootstrapTasks = tasks.stream()
                .filter(t -> t.getPayload() == null || !"BOOTSTRAP-ENVIRONMENT-BOUNDARY".equals(t.getPayload().path("toc_constraint_ref").asText()))
                .filter(t -> !t.getTitle().toLowerCase().contains("bootstrap"))
                .filter(t -> !t.getTitle().contains("Runtime Contract"))
                .toList();

        assertThat(nonBootstrapTasks).hasSize(2);

        // Find the multi-role task (which contains both roles)
        TaskEntity multiRoleTask = nonBootstrapTasks.stream()
                .filter(t -> {
                    String desc = t.getDescription();
                    return desc != null && desc.contains("BARCAN-TAG-01") && desc.contains("BARCAN-TAG-11");
                })
                .findFirst()
                .orElseThrow(() -> new AssertionError("Multi-role task not found in: " + nonBootstrapTasks));

        // Verify Kano
        assertThat(multiRoleTask.getDescription()).contains("Kano: Must-Be");
    }

    @Test
    void buildTaskGraphFromSlicesGivesAllSlicesTheSameFeatureId() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Feature Sharing Project");
        project.setSlug("feature-sharing-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("feature-sharing-repo");
        project = projectRepository.saveAndFlush(project);

        WishlistEntity brief = new WishlistEntity();
        brief.setProjectId(project.getId());
        brief.setSource(WishlistSource.client);
        brief.setContent("Handle a two-sided feature: backend validation plus a data migration.");
        brief.setStatus(WishlistStatus.pending);
        brief = wishlistRepository.saveAndFlush(brief);

        // Non-UI roles deliberately - a UI/design role slice would try to generate a real design asset,
        // which this test has no need to exercise.
        MLPredictionServiceClient.TaskSliceMetadata backendSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Backend validation", "Validate the incoming payload server-side.",
                "Given an invalid payload, When it is submitted, Then the API returns a 400.",
                "BARCAN-TAG-02", LeanValue.essential, "clear",
                "API connectivity", "100% of invalid payloads rejected", false);
        MLPredictionServiceClient.TaskSliceMetadata dataSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Data migration", "Migrate the legacy records to the new schema.",
                "Given legacy records, When the migration runs, Then all records match the new schema.",
                "BARCAN-TAG-08", LeanValue.essential, "clear",
                "Data integrity", "100% of records migrated", false);
        MLPredictionServiceClient.EpicPlan epic = new MLPredictionServiceClient.EpicPlan(
                null, "Two-Sided Feature", "When a user submits data, I want it validated and migrated, so it is reliable.",
                "Must-Be", "clear", "N/A", "N/A", 0, List.of(backendSlice, dataSlice));

        boolean built = projectFlowService.buildTaskGraphFromSlices(project, List.of(brief), List.of(epic));
        assertThat(built).isTrue();

        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId()).stream()
                .filter(t -> t.getRole() != null && ("BARCAN-TAG-02".equals(t.getRole().getTag()) || "BARCAN-TAG-08".equals(t.getRole().getTag())))
                .toList();
        assertThat(tasks).hasSize(2);
        assertThat(tasks.get(0).getFeatureId()).isNotNull();
        assertThat(tasks.get(0).getFeatureId()).isEqualTo(tasks.get(1).getFeatureId());
    }

    @Test
    void buildTaskGraphFromSlicesAnchorsSameStageRolesOnTheContractStageInParallel() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Parallel Stage Project");
        project.setSlug("parallel-stage-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("parallel-stage-repo");
        project = projectRepository.saveAndFlush(project);

        WishlistEntity brief = new WishlistEntity();
        brief.setProjectId(project.getId());
        brief.setSource(WishlistSource.client);
        brief.setContent("Model first, then a shared API contract, then backend and AI work in parallel.");
        brief.setStatus(WishlistStatus.pending);
        brief = wishlistRepository.saveAndFlush(brief);

        // TAG-11/TAG-03 deliberately excluded - they trigger design-asset pregeneration, not needed to
        // prove stage anchoring. TAG-02 and TAG-04 both sit in EmsFlowStage.IMPLEMENTATION (order 30),
        // so they're the same-stage pair used here to prove parallel siblings share one anchor instead
        // of depending on each other.
        MLPredictionServiceClient.TaskSliceMetadata modelSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order data model", "Model the order entity and its fields.",
                "Given the domain, When the model is defined, Then it captures all required order fields.",
                "BARCAN-TAG-08", LeanValue.essential, "clear",
                "Data integrity", "100% of fields modeled", false);
        MLPredictionServiceClient.TaskSliceMetadata contractSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order API contract", "Define the shared order API contract.",
                "Given the order model, When the contract is published, Then backend and AI both build against it.",
                "BARCAN-TAG-12", LeanValue.essential, "clear",
                "Contract drift", "0 drift incidents", false);
        MLPredictionServiceClient.TaskSliceMetadata backendSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order backend", "Implement the order backend against the contract.",
                "Given the contract, When a request arrives, Then it is handled per spec.",
                "BARCAN-TAG-02", LeanValue.essential, "clear",
                "API connectivity", "100% of requests handled", false);
        MLPredictionServiceClient.TaskSliceMetadata aiSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order AI scoring", "Implement AI scoring against the contract.",
                "Given the contract, When a request arrives, Then a score is returned per spec.",
                "BARCAN-TAG-04", LeanValue.essential, "clear",
                "Scoring accuracy", "100% of requests scored", false);
        MLPredictionServiceClient.EpicPlan epic = new MLPredictionServiceClient.EpicPlan(
                null, "Order Feature", "When a customer places an order, I want it modeled, contracted, and scored, so it is handled correctly.",
                "Must-Be", "clear", "N/A", "N/A", 0, List.of(modelSlice, contractSlice, backendSlice, aiSlice));

        boolean built = projectFlowService.buildTaskGraphFromSlices(project, List.of(brief), List.of(epic));
        assertThat(built).isTrue();

        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        TaskEntity modelTask = taskByRole(tasks, "BARCAN-TAG-08");
        TaskEntity contractTask = taskByRole(tasks, "BARCAN-TAG-12");
        TaskEntity backendTask = taskByRole(tasks, "BARCAN-TAG-02");
        TaskEntity aiTask = taskByRole(tasks, "BARCAN-TAG-04");

        assertThat(contractTask.getDependsOn().getId()).isEqualTo(modelTask.getId());
        assertThat(backendTask.getDependsOn().getId()).isEqualTo(contractTask.getId());
        assertThat(aiTask.getDependsOn().getId()).isEqualTo(contractTask.getId());
        assertThat(backendTask.getId()).isNotEqualTo(aiTask.getId());
    }

    @Test
    void buildTaskGraphFromSlicesSkipsTheContractStageWhenThereIsNoParallelPair() {
        ProjectEntity project = new ProjectEntity();
        project.setName("No Contract Needed Project");
        project.setSlug("no-contract-needed-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("no-contract-needed-repo");
        project = projectRepository.saveAndFlush(project);

        WishlistEntity brief = new WishlistEntity();
        brief.setProjectId(project.getId());
        brief.setSource(WishlistSource.client);
        brief.setContent("Model first, then backend only - no frontend in this feature.");
        brief.setStatus(WishlistStatus.pending);
        brief = wishlistRepository.saveAndFlush(brief);

        MLPredictionServiceClient.TaskSliceMetadata modelSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order data model", "Model the order entity and its fields.",
                "Given the domain, When the model is defined, Then it captures all required order fields.",
                "BARCAN-TAG-08", LeanValue.essential, "clear",
                "Data integrity", "100% of fields modeled", false);
        MLPredictionServiceClient.TaskSliceMetadata backendSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order backend", "Implement the order backend.",
                "Given the model, When a request arrives, Then it is handled.",
                "BARCAN-TAG-02", LeanValue.essential, "clear",
                "API connectivity", "100% of requests handled", false);
        MLPredictionServiceClient.EpicPlan epic = new MLPredictionServiceClient.EpicPlan(
                null, "Order Feature (No Frontend)", "When a customer places an order, I want it modeled and handled, so it works end-to-end.",
                "Must-Be", "clear", "N/A", "N/A", 0, List.of(modelSlice, backendSlice));

        boolean built = projectFlowService.buildTaskGraphFromSlices(project, List.of(brief), List.of(epic));
        assertThat(built).isTrue();

        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        TaskEntity modelTask = taskByRole(tasks, "BARCAN-TAG-08");
        TaskEntity backendTask = taskByRole(tasks, "BARCAN-TAG-02");

        assertThat(tasks.stream().anyMatch(t -> t.getRole() != null && "BARCAN-TAG-12".equals(t.getRole().getTag()))).isFalse();
        assertThat(backendTask.getDependsOn().getId()).isEqualTo(modelTask.getId());
    }

    @Test
    void apiContractDependentsStartEarlyWhenContractPrIsOpenButNotMerged() {
        // Lean-waste fix (2026-07-23, operator directive): a dependent on an API-contract-stage task only
        // needs the contract's content, which exists as soon as its PR is open - it should not have to wait
        // for the contract to be fully merged. Reuses the exact same-stage-parallel graph fixture as
        // buildTaskGraphFromSlicesAnchorsSameStageRolesOnTheContractStageInParallel.
        ProjectEntity project = new ProjectEntity();
        project.setName("Early Unblock Project");
        project.setSlug("early-unblock-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("early-unblock-repo");
        project = projectRepository.saveAndFlush(project);

        AccountEntity account = new AccountEntity();
        account.setName("Early Unblock Jules");
        account.setCapabilities("*");
        account.setStatus(AccountStatus.idle);
        account.setEnabled(true);
        accountRepository.saveAndFlush(account);

        WishlistEntity brief = new WishlistEntity();
        brief.setProjectId(project.getId());
        brief.setSource(WishlistSource.client);
        brief.setContent("Model first, then a shared API contract, then backend and AI work in parallel.");
        brief.setStatus(WishlistStatus.pending);
        brief = wishlistRepository.saveAndFlush(brief);

        MLPredictionServiceClient.TaskSliceMetadata modelSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order data model", "Model the order entity and its fields.",
                "Given the domain, When the model is defined, Then it captures all required order fields.",
                "BARCAN-TAG-08", LeanValue.essential, "clear",
                "Data integrity", "100% of fields modeled", false);
        MLPredictionServiceClient.TaskSliceMetadata contractSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order API contract", "Define the shared order API contract.",
                "Given the order model, When the contract is published, Then backend and AI both build against it.",
                "BARCAN-TAG-12", LeanValue.essential, "clear",
                "Contract drift", "0 drift incidents", false);
        MLPredictionServiceClient.TaskSliceMetadata backendSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order backend", "Implement the order backend against the contract.",
                "Given the contract, When a request arrives, Then it is handled per spec.",
                "BARCAN-TAG-02", LeanValue.essential, "clear",
                "API connectivity", "100% of requests handled", false);
        MLPredictionServiceClient.EpicPlan epic = new MLPredictionServiceClient.EpicPlan(
                null, "Order Feature", "When a customer places an order, I want it modeled and contracted, so it is handled correctly.",
                "Must-Be", "clear", "N/A", "N/A", 0, List.of(modelSlice, contractSlice, backendSlice));

        boolean built = projectFlowService.buildTaskGraphFromSlices(project, List.of(brief), List.of(epic));
        assertThat(built).isTrue();

        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        TaskEntity contractTask = taskByRole(tasks, "BARCAN-TAG-12");
        TaskEntity backendTask = taskByRole(tasks, "BARCAN-TAG-02");

        // Contract's PR is open (a Jules session opened it) but genuinely NOT merged - no PrReviewEntity at
        // all exists for it, so isDependencySatisfied(contractTask) is definitely false.
        contractTask.setStatus(TaskStatus.review);
        taskRepository.saveAndFlush(contractTask);

        projectFlowService.dispatchQueuedTasks(project.getId());

        // The payload marker is stamped unconditionally inside the early-unblock branch, before any
        // downstream claim/dispatch attempt is even made - it is the definitive proof this task was let
        // through instead of hitting the dependency-gate `continue`, independent of whatever the mocked
        // Jules dispatch call itself subsequently does with it.
        TaskEntity refreshedBackend = taskRepository.findById(backendTask.getId()).orElseThrow();
        assertThat(refreshedBackend.getPayload().path("earlyUnblockedSpecTask").asBoolean(false)).isTrue();
    }

    @Test
    void architectureDependentsStartEarlyWhenArchitecturePrIsOpenButNotMerged() {
        // Generalization regression (2026-07-24): EmsFlowStage.isSpecStage now covers ARCHITECTURE
        // (previously only API_CONTRACT). Same shape as
        // apiContractDependentsStartEarlyWhenContractPrIsOpenButNotMerged, but proves a second,
        // previously-excluded spec stage exercises the same dispatch-gate path end to end.
        ProjectEntity project = new ProjectEntity();
        project.setName("Architecture Early Unblock Project");
        project.setSlug("architecture-early-unblock-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("architecture-early-unblock-repo");
        project = projectRepository.saveAndFlush(project);

        AccountEntity account = new AccountEntity();
        account.setName("Architecture Early Unblock Jules");
        account.setCapabilities("*");
        account.setStatus(AccountStatus.idle);
        account.setEnabled(true);
        accountRepository.saveAndFlush(account);

        WishlistEntity brief = new WishlistEntity();
        brief.setProjectId(project.getId());
        brief.setSource(WishlistSource.client);
        brief.setContent("Architect the order service first, then implement it.");
        brief.setStatus(WishlistStatus.pending);
        brief = wishlistRepository.saveAndFlush(brief);

        MLPredictionServiceClient.TaskSliceMetadata architectureSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order service architecture", "Define the service boundaries for order handling.",
                "Given the domain, When the architecture is defined, Then service boundaries are documented.",
                "BARCAN-TAG-01", LeanValue.essential, "clear",
                "Architecture clarity", "boundaries documented", false);
        MLPredictionServiceClient.TaskSliceMetadata backendSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order backend", "Implement the order backend per the architecture.",
                "Given the architecture, When a request arrives, Then it is handled per the documented boundaries.",
                "BARCAN-TAG-02", LeanValue.essential, "clear",
                "API connectivity", "100% of requests handled", false);
        MLPredictionServiceClient.EpicPlan epic = new MLPredictionServiceClient.EpicPlan(
                null, "Order Feature (Architecture First)", "When a customer places an order, I want it architected and handled, so it works end-to-end.",
                "Must-Be", "clear", "N/A", "N/A", 0, List.of(architectureSlice, backendSlice));

        boolean built = projectFlowService.buildTaskGraphFromSlices(project, List.of(brief), List.of(epic));
        assertThat(built).isTrue();

        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        TaskEntity architectureTask = taskByRole(tasks, "BARCAN-TAG-01");
        TaskEntity backendTask = taskByRole(tasks, "BARCAN-TAG-02");
        assertThat(backendTask.getDependsOn().getId()).isEqualTo(architectureTask.getId());

        // Architecture's PR is open but genuinely NOT merged - no PrReviewEntity exists for it, so
        // isDependencySatisfied(architectureTask) is definitely false.
        architectureTask.setStatus(TaskStatus.review);
        taskRepository.saveAndFlush(architectureTask);

        projectFlowService.dispatchQueuedTasks(project.getId());

        TaskEntity refreshedBackend = taskRepository.findById(backendTask.getId()).orElseThrow();
        assertThat(refreshedBackend.getPayload().path("earlyUnblockedSpecTask").asBoolean(false)).isTrue();
    }

    @Test
    void nonContractStageDependencyInReviewDoesNotEarlyUnblock() {
        // Regression for the same Lean-waste fix: the early-unblock is scoped to EmsFlowStage.API_CONTRACT
        // specifically - a dependency on any OTHER stage (here BARCAN-TAG-08, the data-model stage) must
        // keep requiring a full merge, even though it's likewise merely "in review" (PR open, unmerged).
        ProjectEntity project = new ProjectEntity();
        project.setName("No Early Unblock Project");
        project.setSlug("no-early-unblock-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("no-early-unblock-repo");
        project = projectRepository.saveAndFlush(project);

        AccountEntity account = new AccountEntity();
        account.setName("No Early Unblock Jules");
        account.setCapabilities("*");
        account.setStatus(AccountStatus.idle);
        account.setEnabled(true);
        accountRepository.saveAndFlush(account);

        WishlistEntity brief = new WishlistEntity();
        brief.setProjectId(project.getId());
        brief.setSource(WishlistSource.client);
        brief.setContent("Model first, then backend only - no frontend in this feature.");
        brief.setStatus(WishlistStatus.pending);
        brief = wishlistRepository.saveAndFlush(brief);

        MLPredictionServiceClient.TaskSliceMetadata modelSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order data model", "Model the order entity and its fields.",
                "Given the domain, When the model is defined, Then it captures all required order fields.",
                "BARCAN-TAG-08", LeanValue.essential, "clear",
                "Data integrity", "100% of fields modeled", false);
        MLPredictionServiceClient.TaskSliceMetadata backendSlice = new MLPredictionServiceClient.TaskSliceMetadata(
                "Order backend", "Implement the order backend.",
                "Given the model, When a request arrives, Then it is handled.",
                "BARCAN-TAG-02", LeanValue.essential, "clear",
                "API connectivity", "100% of requests handled", false);
        MLPredictionServiceClient.EpicPlan epic = new MLPredictionServiceClient.EpicPlan(
                null, "Order Feature (No Frontend)", "When a customer places an order, I want it modeled and handled, so it works end-to-end.",
                "Must-Be", "clear", "N/A", "N/A", 0, List.of(modelSlice, backendSlice));

        boolean built = projectFlowService.buildTaskGraphFromSlices(project, List.of(brief), List.of(epic));
        assertThat(built).isTrue();

        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        TaskEntity modelTask = taskByRole(tasks, "BARCAN-TAG-08");
        TaskEntity backendTask = taskByRole(tasks, "BARCAN-TAG-02");

        modelTask.setStatus(TaskStatus.review);
        taskRepository.saveAndFlush(modelTask);

        projectFlowService.dispatchQueuedTasks(project.getId());

        TaskEntity refreshedBackend = taskRepository.findById(backendTask.getId()).orElseThrow();
        assertThat(refreshedBackend.getStatus()).isEqualTo(TaskStatus.queued);
        assertThat(refreshedBackend.getPayload() == null
                || !refreshedBackend.getPayload().path("earlyUnblockedSpecTask").asBoolean(false)).isTrue();
    }

    private TaskEntity taskByRole(List<TaskEntity> tasks, String roleTag) {
        return tasks.stream()
                .filter(t -> t.getRole() != null && roleTag.equals(t.getRole().getTag()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No task found for role " + roleTag + " in: " + tasks));
    }

    @Test
    void buildTaskGraphFromSlicesBatchKeepsEachSourceWishlistAsAnIndependentGraph() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Batch Independence Project");
        project.setSlug("batch-independence-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("batch-independence-repo");
        project = projectRepository.saveAndFlush(project);

        WishlistEntity briefA = new WishlistEntity();
        briefA.setProjectId(project.getId());
        briefA.setSource(WishlistSource.client);
        briefA.setContent("Brief A: a data model for widgets.");
        briefA.setStatus(WishlistStatus.compiling);
        briefA = wishlistRepository.saveAndFlush(briefA);

        WishlistEntity briefB = new WishlistEntity();
        briefB.setProjectId(project.getId());
        briefB.setSource(WishlistSource.client);
        briefB.setContent("Brief B: an unrelated API contract for gadgets.");
        briefB.setStatus(WishlistStatus.compiling);
        briefB = wishlistRepository.saveAndFlush(briefB);

        MLPredictionServiceClient.TaskSliceMetadata sliceA = new MLPredictionServiceClient.TaskSliceMetadata(
                "Widget data model", "Model widgets.",
                "Given a widget, When it is created, Then it is persisted.",
                "BARCAN-TAG-08", LeanValue.essential, "clear",
                "Data integrity", "100% persisted", false);
        MLPredictionServiceClient.TaskSliceMetadata sliceB = new MLPredictionServiceClient.TaskSliceMetadata(
                "Gadget API contract", "Define the gadget API contract.",
                "Given the contract, When published, Then both sides build against it.",
                "BARCAN-TAG-12", LeanValue.essential, "clear",
                "Contract drift", "0 drift", false);
        MLPredictionServiceClient.EpicPlan epicA = new MLPredictionServiceClient.EpicPlan(
                null, "Widgets", "When managing widgets, I want them modeled, so they persist.",
                "Must-Be", "clear", "N/A", "N/A", 0, List.of(sliceA));
        MLPredictionServiceClient.EpicPlan epicB = new MLPredictionServiceClient.EpicPlan(
                null, "Gadgets", "When integrating gadgets, I want a shared contract, so both sides build against it.",
                "Must-Be", "clear", "N/A", "N/A", 1, List.of(sliceB));

        boolean built = projectFlowService.buildTaskGraphFromSlices(
                project, List.of(briefA, briefB), List.of(epicA, epicB));
        assertThat(built).isTrue();

        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        TaskEntity modelTask = taskByRole(tasks, "BARCAN-TAG-08");
        TaskEntity contractTask = taskByRole(tasks, "BARCAN-TAG-12");

        // Batching is a dispatch-efficiency optimization, not a merge - two unrelated briefs' tasks must
        // never end up depending on each other, or sharing a feature, just because they shared one
        // compiler session.
        assertThat(modelTask.getDependsOn()).isNull();
        assertThat(contractTask.getDependsOn()).isNull();
        assertThat(modelTask.getFeatureId()).isNotEqualTo(contractTask.getFeatureId());

        assertThat(wishlistRepository.findById(briefA.getId()).orElseThrow().getStatus())
                .isEqualTo(WishlistStatus.converted_to_task);
        assertThat(wishlistRepository.findById(briefB.getId()).orElseThrow().getStatus())
                .isEqualTo(WishlistStatus.converted_to_task);
    }

    @Test
    void buildTaskGraphFromSlicesBatchSkipsASourceWishlistAlreadyFinishedByAnotherSession() {
        ProjectEntity project = new ProjectEntity();
        project.setName("Batch Idempotency Project");
        project.setSlug("batch-idempotency-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("batch-idempotency-repo");
        project = projectRepository.saveAndFlush(project);

        WishlistEntity alreadyDone = new WishlistEntity();
        alreadyDone.setProjectId(project.getId());
        alreadyDone.setSource(WishlistSource.client);
        alreadyDone.setContent("Already finished by another session before this one completed.");
        // Simulates another compiler session in the same batch having already finished this one.
        alreadyDone.setStatus(WishlistStatus.converted_to_task);
        alreadyDone = wishlistRepository.saveAndFlush(alreadyDone);

        WishlistEntity stillOpen = new WishlistEntity();
        stillOpen.setProjectId(project.getId());
        stillOpen.setSource(WishlistSource.client);
        stillOpen.setContent("Still open - this one should actually get built.");
        stillOpen.setStatus(WishlistStatus.compiling);
        stillOpen = wishlistRepository.saveAndFlush(stillOpen);

        MLPredictionServiceClient.TaskSliceMetadata sliceForDone = new MLPredictionServiceClient.TaskSliceMetadata(
                "Should never be built", "Should never be built.",
                "Given this brief is already done, When processed, Then nothing new is created.",
                "BARCAN-TAG-11", LeanValue.essential, "clear",
                "N/A", "N/A", false);
        MLPredictionServiceClient.TaskSliceMetadata sliceForOpen = new MLPredictionServiceClient.TaskSliceMetadata(
                "Should be built", "Should be built.",
                "Given this brief is still open, When processed, Then a task is created.",
                "BARCAN-TAG-02", LeanValue.essential, "clear",
                "N/A", "N/A", false);
        MLPredictionServiceClient.EpicPlan epicForDone = new MLPredictionServiceClient.EpicPlan(
                null, "Should Never Build", "When already done, I want nothing new, so no duplicate work happens.",
                "Must-Be", "clear", "N/A", "N/A", 0, List.of(sliceForDone));
        MLPredictionServiceClient.EpicPlan epicForOpen = new MLPredictionServiceClient.EpicPlan(
                null, "Should Build", "When still open, I want a task created, so the work proceeds.",
                "Must-Be", "clear", "N/A", "N/A", 1, List.of(sliceForOpen));

        boolean built = projectFlowService.buildTaskGraphFromSlices(
                project, List.of(alreadyDone, stillOpen), List.of(epicForDone, epicForOpen));
        assertThat(built).isTrue();

        List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        assertThat(tasks.stream().anyMatch(t -> t.getRole() != null && "BARCAN-TAG-11".equals(t.getRole().getTag())))
                .as("the already-finished source wishlist must not be re-decomposed")
                .isFalse();
        assertThat(taskByRole(tasks, "BARCAN-TAG-02")).isNotNull();
    }

    @Test
    void dispatchBatchedWishlistCompilerRespectsFeatureWipLimit() {
        // Read from configuration rather than hard-coded, so raising the limit again moves the fixture with
        // it instead of silently turning this test into one that cannot fail.
        final int FEATURE_WIP_LIMIT = featureWipLimit;
        ProjectEntity project = new ProjectEntity();
        project.setName("Feature WIP Limit Project");
        project.setSlug("feature-wip-limit-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("feature-wip-limit-repo");
        project = projectRepository.saveAndFlush(project);

        FeatureEntity feature = new FeatureEntity();
        feature.setProjectId(project.getId());
        feature = featureRepository.saveAndFlush(feature);
        UUID sharedFeatureId = feature.getId();

        // One more than the limit, on purpose: the fixture has to exceed the limit or the assertion below
        // cannot fail. When this test was written the limit was 3 and 4 candidates crossed it; the limit is
        // now 15 (raised for 13-role parallelism), so 4 candidates would all be admitted under any limit
        // >= 4 and the test would pass while measuring nothing.
        List<WishlistEntity> candidates = new java.util.ArrayList<>();
        for (int i = 0; i < FEATURE_WIP_LIMIT + 1; i++) {
            WishlistEntity concern = new WishlistEntity();
            concern.setProjectId(project.getId());
            concern.setSource(WishlistSource.role);
            concern.setSourceRoleTag("BARCAN-TAG-03");
            concern.setFeatureId(sharedFeatureId);
            concern.setContent("Design reviewer concern (non-blocking) on design/approved/x: concern #" + i);
            concern.setStatus(WishlistStatus.pending);
            candidates.add(wishlistRepository.saveAndFlush(concern));
        }

        int admitted = projectFlowService.dispatchBatchedWishlistCompiler(project, candidates);

        // orchestration.wip-limit-feature-in-flight is 15 (raised from 3 on 2026-08-27 for 13-role
        // parallelism): with none of them already `compiling` beforehand, only 15 may be admitted in this
        // same batch - the last one must stay `pending` for a later cycle instead of the whole batch racing
        // into the compiler at once for one feature.
        assertThat(admitted).isEqualTo(FEATURE_WIP_LIMIT);
        long compilingCount = candidates.stream()
                .map(w -> wishlistRepository.findById(w.getId()).orElseThrow())
                .filter(w -> w.getStatus() == WishlistStatus.compiling)
                .count();
        assertThat(compilingCount).isEqualTo(FEATURE_WIP_LIMIT);
        long stillPending = candidates.stream()
                .map(w -> wishlistRepository.findById(w.getId()).orElseThrow())
                .filter(w -> w.getStatus() == WishlistStatus.pending)
                .count();
        assertThat(stillPending).isEqualTo(1);
    }

    /**
     * 2026-08-13 (live incident, test-forty-fourth): a wishlist bounced back to `pending` (manual claim
     * release, a retry, a bug - any means) with nothing remembering it was just dispatched moments ago used
     * to get a brand-new real Jules session opened for it on the very next cycle. Confirmed live: releasing
     * the same 3-wishlist batch repeatedly while orchestration kept running opened several real duplicate
     * "Compile 3 Wishlist" sessions against the daily Jules quota. This is the fix: a wishlist whose
     * lastCompileDispatchedAt is inside the cooldown window must stay `pending` and skip this cycle, no
     * matter how many times it was reset to pending in between.
     */
    @Test
    void aBriefWhoseCompilationIsStillRunningIsNotDispatchedAgain() {
        // Plan §4.36. This replaced a 900-second cooldown. Its own comment named what it stood for -
        // "nothing remembered that we just tried to compile this exact wishlist" - so a brief bounced back
        // to pending got a DUPLICATE real Jules session. That is a fact about a session, not a duration:
        // measured 2026-08-30, 115 compiler sessions ran from two minutes to twenty hours, mean thirty-nine,
        // against a fifteen-minute constant that was shorter than most of what it stood for.
        ProjectEntity project = new ProjectEntity();
        project.setName("Live Compilation Project");
        project.setSlug("live-compilation-project");
        project.setStatus(ProjectStatus.active);
        project.setFactoryStatus("ready_local");
        project.setRepositoryName("live-compilation-repo");
        project = projectRepository.saveAndFlush(project);

        WishlistEntity beingCompiled = new WishlistEntity();
        beingCompiled.setProjectId(project.getId());
        beingCompiled.setSource(WishlistSource.client);
        beingCompiled.setContent("A live session is compiling this one; a second must not be opened.");
        beingCompiled.setStatus(WishlistStatus.pending);
        beingCompiled = wishlistRepository.saveAndFlush(beingCompiled);

        WishlistEntity untouched = new WishlistEntity();
        untouched.setProjectId(project.getId());
        untouched.setSource(WishlistSource.client);
        untouched.setContent("Nothing is compiling this one; normal admission.");
        untouched.setStatus(WishlistStatus.pending);
        untouched = wishlistRepository.saveAndFlush(untouched);

        // A carrier that is already terminal - the measured case (§4.24, §4.29) - whose session is alive.
        TaskEntity carrier = new TaskEntity();
        carrier.setProject(project);
        carrier.setRole(roleRepository.findById("BARCAN-TAG-09").orElseThrow());
        carrier.setTitle("Compile 1 wishlist(s) into task graph (live)");
        carrier.setDescription("carrier");
        carrier.setStatus(TaskStatus.done);
        com.fasterxml.jackson.databind.node.ObjectNode payload =
                new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        payload.put(ProjectFlowService.WISHLIST_COMPILER_PAYLOAD_KEY, "wishlist_compiler");
        payload.putArray(ProjectFlowService.WISHLIST_COMPILER_WISHLIST_IDS_KEY)
                .add(beingCompiled.getId().toString());
        carrier.setPayload(payload);
        carrier = taskRepository.saveAndFlush(carrier);

        JulesSessionEntity liveSession = new JulesSessionEntity();
        liveSession.setTaskId(carrier.getId());
        liveSession.setExternalSessionId("sessions/live-one");
        liveSession.setStatus("running");
        julesSessionRepository.saveAndFlush(liveSession);

        int admitted = projectFlowService.dispatchBatchedWishlistCompiler(
                project, List.of(beingCompiled, untouched));

        assertThat(admitted).isEqualTo(1);
        assertThat(wishlistRepository.findById(beingCompiled.getId()).orElseThrow().getStatus())
                .as("its compilation is still running - a second real Jules session must not be opened")
                .isEqualTo(WishlistStatus.pending);
        assertThat(wishlistRepository.findById(untouched.getId()).orElseThrow().getStatus())
                .as("nothing is compiling it - normal admission")
                .isEqualTo(WishlistStatus.compiling);

        // The other half, and it is not optional: once the session is over there is nothing to wait for,
        // and the brief is admitted immediately rather than serving out a timer. The carrier the admission
        // above created is finished first - otherwise the broader guard higher up this method would hold
        // every candidate for it, quite correctly, and this half would prove nothing.
        for (TaskEntity anyTask : taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())) {
            anyTask.setStatus(TaskStatus.done);
            taskRepository.saveAndFlush(anyTask);
        }
        liveSession.setStatus("closed_terminal_task");
        julesSessionRepository.saveAndFlush(liveSession);

        int admittedAfterTheSessionEnded = projectFlowService.dispatchBatchedWishlistCompiler(
                project, List.of(wishlistRepository.findById(beingCompiled.getId()).orElseThrow()));

        assertThat(admittedAfterTheSessionEnded).isEqualTo(1);
    }

    @Test
    void wishlistCompilerPromptBatchInjectsCorrectionInstructionOnlyForDesignConcerns() {
        WishlistEntity designConcern = new WishlistEntity();
        designConcern.setSource(WishlistSource.role);
        designConcern.setSourceRoleTag("BARCAN-TAG-03");
        designConcern.setContent("Design reviewer concern (non-blocking) on design/approved/20260101-mockup: contrast too low");

        WishlistEntity clientBrief = new WishlistEntity();
        clientBrief.setSource(WishlistSource.client);
        clientBrief.setContent("Build a normal new feature from scratch.");

        String prompt = projectFlowService.wishlistCompilerPromptBatch(List.of(designConcern, clientBrief), ".eneik/records/task-plan-test.json");

        assertThat(prompt).contains("CORRECTION TO ALREADY-APPROVED DESIGN");
        assertThat(prompt).contains("design/approved/20260101-mockup/mockup.html");
        // The correction annotation must be scoped to Brief #0 only - Brief #1 (a normal client brief) gets
        // no such instruction, otherwise a real new-UI request would wrongly be told not to build a mockup.
        int briefOneIndex = prompt.indexOf("Build a normal new feature from scratch.");
        int correctionIndex = prompt.indexOf("CORRECTION TO ALREADY-APPROVED DESIGN");
        assertThat(correctionIndex).isLessThan(briefOneIndex);
    }

    /**
     * Step 13 (F30/F21). Two things at once, and the second is the reason this lives here rather than in a
     * unit test of the renderer: the prompt is assembled with String.formatted, so a placeholder that does
     * not line up with its argument throws at RUNTIME and compiles perfectly. Building the real prompt is
     * the only thing that catches it.
     */
    @Test
    void wishlistCompilerPromptBatchCarriesTheSeedingObligationFromTheCorpus() {
        WishlistEntity clientBrief = new WishlistEntity();
        clientBrief.setSource(WishlistSource.client);
        clientBrief.setContent("A knowledge base of normative documents for our staff.");

        String prompt = projectFlowService.wishlistCompilerPromptBatch(
                List.of(clientBrief), ".eneik/records/task-plan-test.json");

        assertThat(prompt).contains("ACCEPTANCE FLOOR");
        assertThat(prompt)
                .as("the requirements must come from the corpus's acceptanceRule, not from a second copy "
                        + "restated in the prompt string that can drift away from it")
                .contains("it holds content sufficient to exercise every link of every declared path");
        assertThat(prompt)
                .as("F21 is only closed if the compiler is told to plan real content - lorem ipsum "
                        + "demonstrates nothing and has to be deleted before the client can be shown "
                        + "anything")
                .contains("lorem ipsum");
        assertThat(prompt)
                .as("the placeholders after the inserted one must still line up - planPath is rendered "
                        + "last and is the one an off-by-one would corrupt")
                .contains(".eneik/records/task-plan-test.json");
    }

    @Test
    void wishlistCompilerPromptBatchCarvesPhilosophicalCritiquesOutOfTheFollowUpSuppressionDirective() {
        // Operator directive, 2026-07-25: a philosophical product critique is a genuinely NEW capability, not
        // a narrow corrective follow-up - suppressing new layers for it (as the generic non-client rule does)
        // would defeat the whole feature. It must get its own bounded directive and a mandatory Kano-copy
        // instruction instead, never the generic "do NOT create a new data schema/API/UI" text.
        WishlistEntity philosophicalCritique = new WishlistEntity();
        philosophicalCritique.setSource(WishlistSource.philosophical_falsification);
        philosophicalCritique.setSourceRoleTag("BARCAN-TAG-11");
        philosophicalCritique.setContent("Philosophical product falsification - genuine critique from a named "
                + "real philosopher, evaluated against the live product. Kano: Attractive. Cynefin: complex.\n\n"
                + "Philosopher: Patricia Churchland (role BARCAN-TAG-11)\nProposal: add a trust-building onboarding tour");

        WishlistEntity ordinaryFollowUp = new WishlistEntity();
        ordinaryFollowUp.setSource(WishlistSource.coverage_gap);
        ordinaryFollowUp.setContent("Coverage audit gap: fix a typo in the existing settings page.");

        String prompt = projectFlowService.wishlistCompilerPromptBatch(
                List.of(philosophicalCritique, ordinaryFollowUp), ".eneik/records/task-plan-test.json");

        int briefZeroIndex = prompt.indexOf("Brief #0:");
        int briefOneIndex = prompt.indexOf("Brief #1:");
        String briefZeroSection = prompt.substring(briefZeroIndex, briefOneIndex);
        assertThat(briefZeroSection).contains("PHILOSOPHICAL PRODUCT CRITIQUE");
        assertThat(briefZeroSection).contains("copy it");
        assertThat(briefZeroSection).doesNotContain("FOLLOW-UP ON ALREADY-EXISTING FUNCTIONALITY");

        String briefOneSection = prompt.substring(briefOneIndex);
        assertThat(briefOneSection).contains("FOLLOW-UP ON ALREADY-EXISTING FUNCTIONALITY");
        assertThat(briefOneSection).doesNotContain("PHILOSOPHICAL PRODUCT CRITIQUE");
    }
}
