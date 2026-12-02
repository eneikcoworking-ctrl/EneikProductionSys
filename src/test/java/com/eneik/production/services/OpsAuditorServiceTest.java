package com.eneik.production.services;

import org.mockito.ArgumentCaptor;
import com.eneik.production.models.persistence.WishlistSource;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.ProjectStatus;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.models.persistence.WishlistEntity;
import com.eneik.production.models.persistence.WishlistStatus;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.repositories.WishlistRepository;
import com.eneik.production.services.settings.SystemSettingsService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Testimony-vs-evidence, applied to the embedded auditor itself (2026-07-25): the auditor only gathers
 * INDEPENDENTLY VERIFIED evidence, and re-validates every precondition at execution time before acting -
 * these tests cover exactly that contract, not Gemini's own reasoning (which is out of process/untestable
 * here; the whitelist + precondition re-check is what has to be trustworthy regardless of what Gemini says).
 */
class OpsAuditorServiceTest {

    private ProjectRepository projectRepository;
    private WishlistRepository wishlistRepository;
    private TaskRepository taskRepository;
    private SystemSettingsService settingsService;
    private MLPredictionServiceClient mlPredictionServiceClient;
    private GeminiContextService geminiContextService;
    private ClientDeliverableReadinessService readinessService;
    private OpsAuditorService service;

    private void setUp() {
        projectRepository = mock(ProjectRepository.class);
        wishlistRepository = mock(WishlistRepository.class);
        taskRepository = mock(TaskRepository.class);
        settingsService = mock(SystemSettingsService.class);
        mlPredictionServiceClient = mock(MLPredictionServiceClient.class);
        geminiContextService = mock(GeminiContextService.class);
        readinessService = mock(ClientDeliverableReadinessService.class);
        when(geminiContextService.buildLatentSemanticMemoryBlock(anyString())).thenReturn("");
        service = new OpsAuditorService(projectRepository, wishlistRepository, taskRepository, settingsService,
                mlPredictionServiceClient, geminiContextService, readinessService, null);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "self", service);
    }

    private ProjectEntity project() {
        ProjectEntity p = new ProjectEntity();
        p.setId(UUID.randomUUID());
        p.setName("audited-project");
        p.setStatus(ProjectStatus.active);
        return p;
    }

    @Test
    void doesNothingWhenFeatureFlagIsOff() {
        setUp();
        ProjectEntity project = project();
        when(projectRepository.findAll()).thenReturn(List.of(project));

        service.runAuditCycle();

        verify(wishlistRepository, never()).findByProjectId(any());
        verify(mlPredictionServiceClient, never()).chatCritical(anyString(), anyString());
    }

    @Test
    void skipsGeminiCallWhenNoOrphanedWishlistEvidenceExists() {
        setUp();
        ProjectEntity project = project();
        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of());

        service.runAuditCycle();

        verify(mlPredictionServiceClient, never()).chatCritical(anyString(), anyString());
    }

    @Test
    void dismissesOrphanedWishlistWhenGeminiDecidesToAndPreconditionStillHolds() {
        setUp();
        ProjectEntity project = project();
        UUID wishlistId = UUID.randomUUID();
        WishlistEntity wishlist = new WishlistEntity();
        wishlist.setId(wishlistId);
        wishlist.setProjectId(project.getId());
        wishlist.setStatus(WishlistStatus.converted_to_task);
        wishlist.setCompiledByRole("BARCAN-TAG-09");

        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);
        failedTask.setJulesDispatchStatus("Duplicate of another task");

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of(wishlist));
        when(wishlistRepository.findById(wishlistId)).thenReturn(java.util.Optional.of(wishlist));
        when(taskRepository.findBySourceWishlistIdIn(List.of(wishlistId))).thenReturn(List.of(failedTask));
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [{"tool": "dismissOrphanedWishlist", "args": {"wishlistId": "%s", "reasoning": "all derived tasks terminally failed, duplicate work"}}]}
                """.formatted(wishlistId));

        service.runAuditCycle();

        verify(wishlistRepository).save(wishlist);
        assertEquals(WishlistStatus.dismissed, wishlist.getStatus());
    }

    @Test
    void doesNotDismissWhenGeminiFlagsForHumanReviewInstead() {
        setUp();
        ProjectEntity project = project();
        UUID wishlistId = UUID.randomUUID();
        WishlistEntity wishlist = new WishlistEntity();
        wishlist.setId(wishlistId);
        wishlist.setProjectId(project.getId());
        wishlist.setStatus(WishlistStatus.converted_to_task);
        wishlist.setCompiledByRole("BARCAN-TAG-09");

        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of(wishlist));
        when(taskRepository.findBySourceWishlistIdIn(List.of(wishlistId))).thenReturn(List.of(failedTask));
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [{"tool": "flagForHumanReview", "args": {"subjectId": "%s", "reasoning": "not confident this is truly superseded"}}]}
                """.formatted(wishlistId));

        service.runAuditCycle();

        // Updated 2026-08-23 with F3. What this test pins is that flagging does not DISMISS the subject,
        // and that still holds exactly: the wishlist keeps its status untouched. `never().save(any())` was
        // a coarse stand-in for that claim and stopped being true when the tool gained a consequence - the
        // auditor now files a NEW finding, which is the opposite of discarding the old one. Before, it
        // wrote one log line addressed to a human this system does not have, and the subject left the flow
        // permanently: measured on test-fiftieth, task UI Slice Fd6672c6 sat failed and flagged with
        // nothing in the factory able to move it.
        assertEquals(WishlistStatus.converted_to_task, wishlist.getStatus(),
                "flagging must not dismiss or otherwise alter the subject it could not resolve");

        ArgumentCaptor<WishlistEntity> filed = ArgumentCaptor.forClass(WishlistEntity.class);
        verify(wishlistRepository).save(filed.capture());
        assertEquals(WishlistSource.auditor_unresolved, filed.getValue().getSource());
        assertTrue(filed.getValue().getContent().contains(wishlistId.toString()),
                "the finding must name the subject the auditor could not resolve");
        assertTrue(filed.getValue().getContent().contains("not confident this is truly superseded"),
                "and must carry the auditor's own words rather than a summary of them");
    }

    @Test
    void reVerifiesPreconditionAtExecutionTimeAndIgnoresStaleDecision() {
        // Between evidence-gathering and Gemini's response, a fresh task succeeded for the same wishlist -
        // the precondition ("all derived tasks terminally failed") no longer holds. Even though Gemini
        // (working from the now-stale evidence snapshot) said dismiss, execution must re-check and refuse.
        setUp();
        ProjectEntity project = project();
        UUID wishlistId = UUID.randomUUID();
        WishlistEntity wishlist = new WishlistEntity();
        wishlist.setId(wishlistId);
        wishlist.setProjectId(project.getId());
        wishlist.setStatus(WishlistStatus.converted_to_task);
        wishlist.setCompiledByRole("BARCAN-TAG-09");

        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of(wishlist));
        when(wishlistRepository.findById(wishlistId)).thenReturn(java.util.Optional.of(wishlist));
        // First call (evidence gathering) sees only the failed task; second call (precondition re-check at
        // execution time) sees a fresh successful task too - simulates a real race between gathering and acting.
        TaskEntity succeededTask = new TaskEntity();
        succeededTask.setId(UUID.randomUUID());
        succeededTask.setStatus(TaskStatus.done);
        when(taskRepository.findBySourceWishlistIdIn(List.of(wishlistId)))
                .thenReturn(List.of(failedTask))
                .thenReturn(List.of(failedTask, succeededTask));
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [{"tool": "dismissOrphanedWishlist", "args": {"wishlistId": "%s", "reasoning": "looked orphaned at evidence time"}}]}
                """.formatted(wishlistId));

        service.runAuditCycle();

        verify(wishlistRepository, never()).save(any(WishlistEntity.class));
        assertEquals(WishlistStatus.converted_to_task, wishlist.getStatus());
    }

    @Test
    void unknownToolNameIsIgnoredNotExecuted() {
        setUp();
        ProjectEntity project = project();
        UUID wishlistId = UUID.randomUUID();
        WishlistEntity wishlist = new WishlistEntity();
        wishlist.setId(wishlistId);
        wishlist.setProjectId(project.getId());
        wishlist.setStatus(WishlistStatus.converted_to_task);
        wishlist.setCompiledByRole("BARCAN-TAG-09");

        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of(wishlist));
        when(taskRepository.findBySourceWishlistIdIn(List.of(wishlistId))).thenReturn(List.of(failedTask));
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [{"tool": "deleteProject", "args": {"wishlistId": "%s", "reasoning": "trying to escape the whitelist"}}]}
                """.formatted(wishlistId));

        service.runAuditCycle();

        verify(wishlistRepository, never()).save(any(WishlistEntity.class));
    }

    private com.eneik.production.models.persistence.RoleEntity role(String tag) {
        com.eneik.production.models.persistence.RoleEntity r = new com.eneik.production.models.persistence.RoleEntity();
        r.setTag(tag);
        return r;
    }

    @Test
    void createsTargetedRecoveryTaskCopyingRoleFeatureAndSemanticKeyWhenGeminiDecidesToAndPreconditionHolds() {
        setUp();
        ProjectEntity project = project();
        UUID featureId = UUID.randomUUID();
        com.eneik.production.models.persistence.RoleEntity failedRole = role("BARCAN-TAG-08");

        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);
        failedTask.setRole(failedRole);
        failedTask.setFeatureId(featureId);
        failedTask.setTitle("Data Schema");
        failedTask.setDescription("Original brief");
        failedTask.setJulesDispatchStatus("Blocked task retired by iteration-admission poka-yoke; no child work created");
        com.fasterxml.jackson.databind.node.ObjectNode originalPayload = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        originalPayload.put("ems_semantic_key", "proj|BARCAN-TAG-08|data schema jtbd");
        failedTask.setPayload(originalPayload);

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(failedTask));
        when(readinessService.isAuxiliaryTask(failedTask)).thenReturn(false);
        when(readinessService.isDependencySatisfied(failedTask)).thenReturn(false);
        when(taskRepository.findById(failedTask.getId())).thenReturn(java.util.Optional.of(failedTask));
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [{"tool": "createTargetedRecoveryTask", "args": {"subjectId": "%s", "reasoning": "transient failure, worth retrying"}}]}
                """.formatted(failedTask.getId()));
        org.mockito.ArgumentCaptor<TaskEntity> savedCaptor = org.mockito.ArgumentCaptor.forClass(TaskEntity.class);
        when(taskRepository.save(savedCaptor.capture())).thenAnswer(inv -> inv.getArgument(0));

        service.runAuditCycle();

        TaskEntity saved = savedCaptor.getValue();
        assertEquals("BARCAN-TAG-08", saved.getRole().getTag());
        assertEquals(featureId, saved.getFeatureId());
        assertEquals(TaskStatus.queued, saved.getStatus());
        assertEquals("proj|BARCAN-TAG-08|data schema jtbd", saved.getPayload().path("ems_semantic_key").asText());
        assertEquals(failedTask.getId().toString(), saved.getPayload().path("recoversFailedTaskId").asText());
    }

    @Test
    void skipsRecoveryTaskWhenReplacementAlreadyExistsAtExecutionTime() {
        // Between evidence-gathering and Gemini's response, a real replacement already merged -
        // isDependencySatisfied re-checked at execution time must catch this and refuse, not trust the
        // stale evidence snapshot Gemini reasoned from.
        setUp();
        ProjectEntity project = project();
        com.eneik.production.models.persistence.RoleEntity failedRole = role("BARCAN-TAG-08");
        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);
        failedTask.setRole(failedRole);
        failedTask.setFeatureId(UUID.randomUUID());

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(failedTask));
        when(readinessService.isAuxiliaryTask(failedTask)).thenReturn(false);
        // False during evidence-gathering (so it's surfaced to Gemini at all), true by the time
        // createTargetedRecoveryTask re-checks at execution - simulates a real replacement merging in
        // between the two, which the execution-time re-check must catch rather than trusting the snapshot.
        when(readinessService.isDependencySatisfied(failedTask)).thenReturn(false, true);
        when(taskRepository.findById(failedTask.getId())).thenReturn(java.util.Optional.of(failedTask));
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [{"tool": "createTargetedRecoveryTask", "args": {"subjectId": "%s", "reasoning": "looked stuck at evidence time"}}]}
                """.formatted(failedTask.getId()));

        service.runAuditCycle();

        verify(taskRepository, never()).save(any(TaskEntity.class));
    }

    /**
     * 2026-08-08 (engineering invariant #14, live incident test-forty-third): gatherOrphanedDependencyChainEvidence
     * used to require a CURRENTLY queued/blocked dependent pointing at the failed task before it would ever
     * surface it - a leaf-level failed task nothing else ever depended on was invisible forever, no matter
     * how many audit cycles ran. It now surfaces any failed task with no live replacement, dependent or not.
     */
    @Test
    void surfacesAFailedTaskWithNoDependentsAtAllAsOrphanedEvidence() {
        setUp();
        ProjectEntity project = project();
        com.eneik.production.models.persistence.RoleEntity failedRole = role("BARCAN-TAG-11");
        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);
        failedTask.setRole(failedRole);
        failedTask.setFeatureId(UUID.randomUUID());
        failedTask.setTitle("UI Slice, nobody depends on this");

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of());
        // No dependent anywhere in the task list - just the failed task itself.
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(failedTask));
        when(readinessService.isAuxiliaryTask(failedTask)).thenReturn(false);
        when(readinessService.isDependencySatisfied(failedTask)).thenReturn(false);
        when(taskRepository.findById(failedTask.getId())).thenReturn(java.util.Optional.of(failedTask));
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [{"tool": "createTargetedRecoveryTask", "args": {"subjectId": "%s", "reasoning": "orphaned leaf task, worth retrying"}}]}
                """.formatted(failedTask.getId()));
        org.mockito.ArgumentCaptor<TaskEntity> savedCaptor = org.mockito.ArgumentCaptor.forClass(TaskEntity.class);
        when(taskRepository.save(savedCaptor.capture())).thenAnswer(inv -> inv.getArgument(0));

        service.runAuditCycle();

        assertEquals(failedTask.getId().toString(), savedCaptor.getValue().getPayload().path("recoversFailedTaskId").asText());
    }

    /**
     * 2026-08-08 (same incident): a failed task whose dependent already went ahead and finished (e.g. an
     * early-unblock path let it proceed without waiting) used to look "not stuck" and so was never surfaced
     * either - even though the failed task's own real scope was never delivered. Being terminally failed
     * with no live replacement is itself sufficient evidence, independent of any dependent's own status.
     */
    @Test
    void surfacesAFailedTaskEvenWhenItsOnlyDependentAlreadyProceededWithoutIt() {
        setUp();
        ProjectEntity project = project();
        com.eneik.production.models.persistence.RoleEntity failedRole = role("BARCAN-TAG-11");
        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);
        failedTask.setRole(failedRole);
        failedTask.setFeatureId(UUID.randomUUID());
        failedTask.setTitle("UI Slice, dependent moved on without it");

        TaskEntity dependent = new TaskEntity();
        dependent.setId(UUID.randomUUID());
        dependent.setStatus(TaskStatus.done);
        dependent.setDependsOn(failedTask);

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(dependent, failedTask));
        when(readinessService.isAuxiliaryTask(failedTask)).thenReturn(false);
        when(readinessService.isDependencySatisfied(failedTask)).thenReturn(false);
        when(taskRepository.findById(failedTask.getId())).thenReturn(java.util.Optional.of(failedTask));
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [{"tool": "createTargetedRecoveryTask", "args": {"subjectId": "%s", "reasoning": "dependent proceeded but real scope still missing"}}]}
                """.formatted(failedTask.getId()));
        org.mockito.ArgumentCaptor<TaskEntity> savedCaptor = org.mockito.ArgumentCaptor.forClass(TaskEntity.class);
        when(taskRepository.save(savedCaptor.capture())).thenAnswer(inv -> inv.getArgument(0));

        service.runAuditCycle();

        assertEquals(failedTask.getId().toString(), savedCaptor.getValue().getPayload().path("recoversFailedTaskId").asText());
    }

    @Test
    void neverSurfacesAnAuxiliaryFailedTaskAsOrphanedEvidence() {
        // A DECISION-stage/complex-Cynefin failure was never counted toward feature-completion readiness -
        // recovering it buys nothing, and would just be noise Gemini has to reason about for no reason.
        setUp();
        ProjectEntity project = project();
        com.eneik.production.models.persistence.RoleEntity failedRole = role("BARCAN-TAG-09");
        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);
        failedTask.setRole(failedRole);
        failedTask.setFeatureId(UUID.randomUUID());

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(failedTask));
        when(readinessService.isAuxiliaryTask(failedTask)).thenReturn(true);

        service.runAuditCycle();

        verify(mlPredictionServiceClient, never()).chatCritical(anyString(), anyString());
        verify(taskRepository, never()).save(any(TaskEntity.class));
    }

    @Test
    void gate26_1_batchesEvidenceAndExecutesAllBatchesWithConciseReasoningDirective() {
        setUp();
        ProjectEntity project = project();
        int totalItems = 12;
        java.util.List<WishlistEntity> wishlists = new java.util.ArrayList<>();
        for (int i = 0; i < totalItems; i++) {
            UUID wishlistId = UUID.randomUUID();
            WishlistEntity w = new WishlistEntity();
            w.setId(wishlistId);
            w.setProjectId(project.getId());
            w.setStatus(WishlistStatus.converted_to_task);
            w.setCompiledByRole("BARCAN-TAG-09");
            wishlists.add(w);

            TaskEntity failedTask = new TaskEntity();
            failedTask.setId(UUID.randomUUID());
            failedTask.setStatus(TaskStatus.failed);
            failedTask.setJulesDispatchStatus("terminal failure #" + i);

            when(wishlistRepository.findById(wishlistId)).thenReturn(java.util.Optional.of(w));
            when(taskRepository.findBySourceWishlistIdIn(List.of(wishlistId))).thenReturn(List.of(failedTask));
        }

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(wishlists);
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of());
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenAnswer(inv -> {
            String prompt = inv.getArgument(0, String.class);
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("subjectId=([0-9a-f\\-]{36})")
                    .matcher(prompt);
            StringBuilder decisionsJson = new StringBuilder("{\"decisions\": [");
            boolean first = true;
            while (matcher.find()) {
                if (!first) {
                    decisionsJson.append(", ");
                }
                first = false;
                decisionsJson.append("{\"tool\": \"dismissOrphanedWishlist\", \"args\": {\"wishlistId\": \"")
                        .append(matcher.group(1))
                        .append("\", \"reasoning\": \"all derived tasks failed\"}}");
            }
            decisionsJson.append("]}");
            return decisionsJson.toString();
        });

        service.runAuditCycle();

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(mlPredictionServiceClient, org.mockito.Mockito.times(3))
                .chatCritical(promptCaptor.capture(), anyString());

        List<String> prompts = promptCaptor.getAllValues();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        int[] expectedBatchSizes = {OpsAuditorService.MAX_EVIDENCE_PER_BATCH, OpsAuditorService.MAX_EVIDENCE_PER_BATCH, 2};
        for (int b = 0; b < prompts.size(); b++) {
            String prompt = prompts.get(b);
            assertTrue(prompt.contains("<= 120 characters"),
                    "audit prompt must instruct concise reasoning <= 120 characters");
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("subjectId=([0-9a-f\\-]{36})")
                    .matcher(prompt);
            int count = 0;
            while (matcher.find()) {
                count++;
                seenIds.add(matcher.group(1));
            }
            assertEquals(expectedBatchSizes[b], count, "batch " + b + " evidence count mismatch");
        }
        assertEquals(totalItems, seenIds.size(), "every gathered evidence item must be sent in exactly one batch");
        for (WishlistEntity w : wishlists) {
            assertEquals(WishlistStatus.dismissed, w.getStatus(),
                    "every batched wishlist decision must be executed");
        }
    }

    @Test
    void gate26_2_salvagesCompleteDecisionsFromTruncatedJsonAndDiscardsIncompleteTail() {
        setUp();
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        String truncatedResponse = """
                {"decisions": [
                  {"tool": "dismissOrphanedWishlist", "args": {"wishlistId": "%s", "reasoning": "all derived {tasks} \\"failed\\""}},
                  {"tool": "createTargetedRecoveryTask", "args": {"subjectId": "%s", "reasoning": "transient failure"}},
                  {"tool": "dismissOrphanedWishlist", "args": {"wishlistId": "trunc
                """.formatted(id1, id2);

        List<OpsAuditorService.AuditorDecision> decisions = service.parseDecisions(truncatedResponse);

        assertEquals(2, decisions.size());
        assertEquals("dismissOrphanedWishlist", decisions.get(0).tool());
        assertEquals(id1.toString(), decisions.get(0).subjectId());
        assertEquals("all derived {tasks} \"failed\"", decisions.get(0).reasoning());
        assertEquals("createTargetedRecoveryTask", decisions.get(1).tool());
        assertEquals(id2.toString(), decisions.get(1).subjectId());
        assertEquals("transient failure", decisions.get(1).reasoning());
    }

    @Test
    void gate26_2_executesSalvagedDecisionsFromTruncatedResponseEndToEnd() {
        setUp();
        ProjectEntity project = project();
        WishlistEntity w1 = new WishlistEntity();
        w1.setId(UUID.randomUUID());
        w1.setProjectId(project.getId());
        w1.setStatus(WishlistStatus.converted_to_task);
        w1.setCompiledByRole("BARCAN-TAG-09");

        WishlistEntity w2 = new WishlistEntity();
        w2.setId(UUID.randomUUID());
        w2.setProjectId(project.getId());
        w2.setStatus(WishlistStatus.converted_to_task);
        w2.setCompiledByRole("BARCAN-TAG-09");

        WishlistEntity w3 = new WishlistEntity();
        w3.setId(UUID.randomUUID());
        w3.setProjectId(project.getId());
        w3.setStatus(WishlistStatus.converted_to_task);
        w3.setCompiledByRole("BARCAN-TAG-09");

        for (WishlistEntity w : List.of(w1, w2, w3)) {
            TaskEntity failed = new TaskEntity();
            failed.setId(UUID.randomUUID());
            failed.setStatus(TaskStatus.failed);
            when(wishlistRepository.findById(w.getId())).thenReturn(java.util.Optional.of(w));
            when(taskRepository.findBySourceWishlistIdIn(List.of(w.getId()))).thenReturn(List.of(failed));
        }

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of(w1, w2, w3));
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of());
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [
                  {"tool": "dismissOrphanedWishlist", "args": {"wishlistId": "%s", "reasoning": "all tasks failed"}},
                  {"tool": "dismissOrphanedWishlist", "args": {"wishlistId": "%s", "reasoning": "all tasks failed"}},
                  {"tool": "dismissOrphanedWishlist", "args": {"wishlistId": "%s", "reasoning": "truncated before closing
                """.formatted(w1.getId(), w2.getId(), w3.getId().toString().substring(0, 8)));

        service.runAuditCycle();

        assertEquals(WishlistStatus.dismissed, w1.getStatus());
        assertEquals(WishlistStatus.dismissed, w2.getStatus());
        assertEquals(WishlistStatus.converted_to_task, w3.getStatus(),
                "truncated 3rd decision must be discarded rather than executed");
    }

    @Test
    void gate26_3_returnsEmptyListSafelyForEmptyOrMalformedResponses() {
        setUp();
        List<String> invalidResponses = java.util.Arrays.asList(
                null,
                "",
                "   ",
                "not json at all",
                "{broken json without close",
                "{}",
                "{\"decisions\": []}",
                "{\"decisions\": \"not-an-array\"}",
                "{\"decisions\": [{\"tool\": \"dismissOrphanedWishlist\", \"args\": {\"wishlistId\": \"trunc",
                "{\"other\": [{\"tool\": \"dismissOrphanedWishlist\", \"args\": {\"wishlistId\": \"11111111-1111-1111-1111-111111111111\"}}]}"
        );

        for (String raw : invalidResponses) {
            List<OpsAuditorService.AuditorDecision> parsed = service.parseDecisions(raw);
            assertTrue(parsed.isEmpty(), "expected empty decisions for input: " + raw);
        }
    }

    @Test
    void deduplicatesRepeatedRecoveryPrefixesCaseInsensitively() {
        assertEquals(
                "Recovery: Data Schema (3e433e)",
                OpsAuditorService.buildRecoveryTitle("Recovery: Recovery: Recovery: Data Schema (3e433e)")
        );
        assertEquals(
                "Recovery: Data Schema",
                OpsAuditorService.buildRecoveryTitle("  recovery:   RECOVERY:Data Schema  ")
        );
        assertEquals(
                "Recovery: Unnamed task",
                OpsAuditorService.buildRecoveryTitle(null)
        );
        assertEquals(
                "Recovery: Unnamed task",
                OpsAuditorService.buildRecoveryTitle("   ")
        );
        assertEquals(
                "Recovery: Unnamed task",
                OpsAuditorService.buildRecoveryTitle("Recovery: recovery:   ")
        );
    }

    @Test
    void capsRecoveryTitleToDatabaseColumnLimit() {
        String longPlainTitle = "Data Schema Migration and Verification Pipeline for Multi-Region Analytics Cluster v2";
        String cappedPlain = OpsAuditorService.buildRecoveryTitle(longPlainTitle);
        assertTrue(cappedPlain.startsWith(OpsAuditorService.RECOVERY_TITLE_PREFIX));
        assertTrue(cappedPlain.length() <= OpsAuditorService.MAX_TASK_TITLE_LENGTH);
        assertTrue(!cappedPlain.substring(OpsAuditorService.RECOVERY_TITLE_PREFIX.length())
                .toLowerCase().startsWith("recovery:"));

        String longPrefixedTitle = "Recovery: Recovery: Recovery: Recovery: Recovery: Recovery: " + longPlainTitle;
        String cappedPrefixed = OpsAuditorService.buildRecoveryTitle(longPrefixedTitle);
        assertEquals(cappedPlain, cappedPrefixed);
        assertTrue(cappedPrefixed.length() <= OpsAuditorService.MAX_TASK_TITLE_LENGTH);
    }

    @Test
    void createsTargetedRecoveryTaskWithDeduplicatedAndBoundedTitle() {
        setUp();
        ProjectEntity project = project();
        UUID featureId = UUID.randomUUID();
        com.eneik.production.models.persistence.RoleEntity failedRole = role("BARCAN-TAG-08");

        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);
        failedTask.setRole(failedRole);
        failedTask.setFeatureId(featureId);
        failedTask.setTitle("Recovery: Recovery: Recovery: Recovery: Recovery: Recovery: Data Schema (3e433e12-4567-89ab-cdef-0123456789ab)");
        failedTask.setDescription("Original brief");

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of());
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(failedTask));
        when(readinessService.isAuxiliaryTask(failedTask)).thenReturn(false);
        when(readinessService.isDependencySatisfied(failedTask)).thenReturn(false);
        when(taskRepository.findById(failedTask.getId())).thenReturn(java.util.Optional.of(failedTask));
        when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                {"decisions": [{"tool": "createTargetedRecoveryTask", "args": {"subjectId": "%s", "reasoning": "retry failed recovery"}}]}
                """.formatted(failedTask.getId()));
        ArgumentCaptor<TaskEntity> savedCaptor = ArgumentCaptor.forClass(TaskEntity.class);
        when(taskRepository.save(savedCaptor.capture())).thenAnswer(inv -> inv.getArgument(0));

        service.runAuditCycle();

        TaskEntity saved = savedCaptor.getValue();
        assertEquals("Recovery: Data Schema (3e433e12-4567-89ab-cdef-0123456789ab)", saved.getTitle());
        assertTrue(saved.getTitle().length() <= OpsAuditorService.MAX_TASK_TITLE_LENGTH);
        assertTrue(saved.getTitle().startsWith(OpsAuditorService.RECOVERY_TITLE_PREFIX));
        assertTrue(!saved.getTitle().substring(OpsAuditorService.RECOVERY_TITLE_PREFIX.length())
                .toLowerCase().startsWith("recovery:"));
    }

    @Test
    void skipsTargetedRecoveryTaskWhenMainBranchIsBrokenAndAllowsWhenGreen() {
        setUp();
        ProjectEntity project = project();
        UUID featureId = UUID.randomUUID();
        com.eneik.production.models.persistence.RoleEntity failedRole = role("BARCAN-TAG-06");

        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);
        failedTask.setRole(failedRole);
        failedTask.setFeatureId(featureId);
        failedTask.setTitle("Test Coverage");
        failedTask.setDescription("Original brief");

        var breaker = mock(com.eneik.production.services.quality.MainHealthCircuitBreaker.class);
        service.setMainHealthCircuitBreaker(breaker);

        when(taskRepository.findById(failedTask.getId())).thenReturn(java.util.Optional.of(failedTask));
        when(readinessService.isDependencySatisfied(failedTask)).thenReturn(false);
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.of(failedTask));
        when(taskRepository.save(any(TaskEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        var decision = new OpsAuditorService.AuditorDecision(
                "createTargetedRecoveryTask", failedTask.getId().toString(), "retry test coverage");

        when(breaker.isMainBroken(project)).thenReturn(true);
        boolean createdWhenRed = service.createTargetedRecoveryTask(project, decision);
        assertTrue(!createdWhenRed);
        verify(taskRepository, never()).save(any(TaskEntity.class));

        when(breaker.isMainBroken(project)).thenReturn(false);
        boolean createdWhenGreen = service.createTargetedRecoveryTask(project, decision);
        assertTrue(createdWhenGreen);
        verify(taskRepository).save(any(TaskEntity.class));
    }

    @Test
    void threeConsecutiveRecoveriesYieldThreeDistinctFlywayVersionsAndOneOpenPr() {
        setUp();
        ProjectEntity project = project();
        UUID featureId = UUID.randomUUID();
        com.eneik.production.models.persistence.RoleEntity failedRole = role("BARCAN-TAG-08");

        var ghPrService = mock(com.eneik.production.services.github.GitHubPullRequestService.class);
        service.setGitHubPullRequestService(ghPrService);

        java.util.Set<String> openPrBranches = new java.util.LinkedHashSet<>();
        java.util.List<String> versions = new java.util.ArrayList<>();
        java.util.regex.Pattern flywayPattern = java.util.regex.Pattern.compile("use exactly (V\\d+)\\.");

        TaskEntity current = new TaskEntity();
        current.setId(UUID.randomUUID());
        current.setProject(project);
        current.setStatus(TaskStatus.failed);
        current.setRole(failedRole);
        current.setFeatureId(featureId);
        current.setTitle("Data Schema");
        current.setDescription(
                "MANDATORY Flyway version (old): IF this task ends up needing a migration, use exactly V20261101000000001. Do NOT scan the migration directory and pick your own number.\n\n"
                        + "Actual feature brief: create users table.");
        openPrBranches.add("worker/" + current.getId());

        when(settingsService.effectiveBoolean("ops_auditor_enabled")).thenReturn(true);
        when(projectRepository.findAll()).thenReturn(List.of(project));
        when(wishlistRepository.findByProjectId(project.getId())).thenReturn(List.of());
        when(readinessService.isAuxiliaryTask(any())).thenReturn(false);
        when(readinessService.isDependencySatisfied(any())).thenReturn(false);
        when(ghPrService.closeOpenPullRequestsForTask(any(), any(), any(), anyString())).thenAnswer(inv -> {
            TaskEntity closedTask = inv.getArgument(1);
            openPrBranches.remove("worker/" + closedTask.getId());
            return 1;
        });

        java.util.List<TaskEntity> history = new java.util.ArrayList<>();
        history.add(current);

        for (int attempt = 1; attempt <= 3; attempt++) {
            TaskEntity failedTarget = current;
            when(taskRepository.findById(failedTarget.getId())).thenReturn(java.util.Optional.of(failedTarget));
            when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId())).thenReturn(List.copyOf(history));
            when(mlPredictionServiceClient.chatCritical(anyString(), anyString())).thenReturn("""
                    {"decisions": [{"tool": "createTargetedRecoveryTask", "args": {"subjectId": "%s", "reasoning": "attempt %d"}}]}
                    """.formatted(failedTarget.getId(), attempt));
            when(taskRepository.save(any(TaskEntity.class))).thenAnswer(inv -> {
                TaskEntity saved = inv.getArgument(0);
                if (saved.getId() == null) {
                    saved.setId(UUID.randomUUID());
                }
                return saved;
            });

            service.runAuditCycle();

            ArgumentCaptor<TaskEntity> captor = ArgumentCaptor.forClass(TaskEntity.class);
            verify(taskRepository, org.mockito.Mockito.times(attempt)).save(captor.capture());
            TaskEntity recovery = captor.getValue();

            String desc = recovery.getDescription();
            assertTrue(!desc.contains("V20261101000000001"), "Inherited Flyway version must be stripped");
            java.util.regex.Matcher m = flywayPattern.matcher(desc);
            assertTrue(m.find(), "Recovery must contain a fresh MANDATORY Flyway version");
            versions.add(m.group(1));
            assertTrue(!m.find(), "Recovery must contain exactly one MANDATORY Flyway version block");

            openPrBranches.add("worker/" + recovery.getId());
            assertEquals(1, openPrBranches.size(), "Exactly 1 open PR must remain after recovery #" + attempt);

            recovery.setStatus(TaskStatus.failed);
            history.add(recovery);
            current = recovery;
        }

        assertEquals(3, new java.util.HashSet<>(versions).size(),
                "3 consecutive recoveries must reserve 3 distinct Flyway versions, got: " + versions);
    }

    @Test
    void deduplicatesRecoveryByFeatureAndRoleWhenOpenTaskExistsWithoutRecoversKey() {
        setUp();
        ProjectEntity project = project();
        UUID featureId = UUID.randomUUID();
        com.eneik.production.models.persistence.RoleEntity sharedRole = role("BARCAN-TAG-06");

        TaskEntity failedTask = new TaskEntity();
        failedTask.setId(UUID.randomUUID());
        failedTask.setStatus(TaskStatus.failed);
        failedTask.setRole(sharedRole);
        failedTask.setFeatureId(featureId);
        failedTask.setTitle("Test Coverage");

        TaskEntity openSibling = new TaskEntity();
        openSibling.setId(UUID.randomUUID());
        openSibling.setStatus(TaskStatus.in_progress);
        openSibling.setRole(sharedRole);
        openSibling.setFeatureId(featureId);
        openSibling.setTitle("Test Coverage");

        when(taskRepository.findById(failedTask.getId())).thenReturn(java.util.Optional.of(failedTask));
        when(readinessService.isDependencySatisfied(failedTask)).thenReturn(false);
        when(taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId()))
                .thenReturn(List.of(failedTask, openSibling));

        var decision = new OpsAuditorService.AuditorDecision(
                "createTargetedRecoveryTask", failedTask.getId().toString(), "retry");
        boolean created = service.createTargetedRecoveryTask(project, decision);

        assertTrue(!created, "Must not create duplicate recovery when open task exists for same (featureId, role)");
        verify(taskRepository, never()).save(any(TaskEntity.class));
    }
}
