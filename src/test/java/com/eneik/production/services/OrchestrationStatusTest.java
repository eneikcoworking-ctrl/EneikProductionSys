package com.eneik.production.services;

import com.eneik.production.dto.OrchestrationResultDto;
import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.*;
import org.junit.jupiter.api.Test;
import org.awaitility.Awaitility;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import com.eneik.production.services.gate.GateOrchestrator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import jakarta.persistence.EntityManager;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

// This class commits its data (no @Transactional) and truncates accounts/tasks/wishlists/projects in
// @BeforeEach, so it runs against its own in-memory schema instead of erasing the suite-wide baseline.
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:orchestrationstatus;DB_CLOSE_DELAY=-1")
@ActiveProfiles("test")
public class OrchestrationStatusTest {

    @org.junit.jupiter.api.BeforeEach
    public void setUp() {
        taskRepository.deleteAll();
        wishlistRepository.deleteAll();
        accountRepository.deleteAll();
        projectRepository.deleteAll();

        org.mockito.Mockito.when(localAgyWorktreeExecutionEngine.dispatch(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> {
                    UUID existingSessionId = invocation.getArgument(3);
                    UUID sessionId = existingSessionId != null ? existingSessionId : java.util.UUID.randomUUID();
                    return com.eneik.production.services.worker.WorkerDispatchResult.ok(
                            sessionId, "agy-lifecycle-session",
                            com.eneik.production.services.worker.WorkerEngineType.LOCAL_AGY, null);
                });
    }

    @Autowired
    private ProjectFlowService projectFlowService;
    @Autowired
    private ContinuousOrchestrationService continuousOrchestrationService;
    @org.springframework.boot.test.mock.mockito.MockBean
    private MLPredictionServiceClient mlPredictionServiceClient;

    @MockBean
    private GateOrchestrator gateOrchestrator;

    // This test drives the claim/review/done lifecycle, not worker execution. With Google Jules
    // decommissioned the router now hands the claimed task to the real LOCAL_AGY engine, which tries to
    // create a git worktree in this environment, fails ("git worktree add exited with code 128"), and
    // releases the claim back to the queue - so the task could never be observed as claimed. Replace the
    // engine with one that accepts the dispatch, which is the contract this lifecycle test assumes.
    @MockBean
    private com.eneik.production.services.worker.agy.LocalAgyWorktreeExecutionEngine localAgyWorktreeExecutionEngine;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private TaskRepository taskRepository;
    @Autowired
    private com.eneik.production.repositories.WishlistRepository wishlistRepository;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private ClaimService claimService;

    @Autowired
    private JulesSessionRepository julesSessionRepository;

    @Autowired
    private com.eneik.production.repositories.PrReviewRepository prReviewRepository;

    @Autowired
    private com.eneik.production.repositories.RoleRepository roleRepository;

    @Autowired
    private EntityManager entityManager;

    @Test
    public void testFullTaskLifecycleWithReview() {
        // 1. Create project
        ProjectEntity project = new ProjectEntity();
        project.setName("Test Project");
        project.setSlug("test-project-bug");
        project.setRepositoryName("test-project-bug");
        project.setStatus(ProjectStatus.active);
        project = projectRepository.save(project);

        // This test exercises the claim/review/done task lifecycle, not wishlist compilation - real
        // client wishlists now route through a dedicated Jules compiler account (see
        // ProjectFlowService.dispatchWishlistCompiler), so the task is created directly here instead of
        // via a wishlist + orchestrate(), keeping this test independent of that separate concern.
        TaskEntity seedTask = new TaskEntity();
        seedTask.setProject(project);
        seedTask.setRole(roleRepository.findById("BARCAN-TAG-00").orElseThrow());
        seedTask.setTitle("Make the website beautiful and add backend API for leads");
        seedTask.setDescription("Make the website beautiful and add backend API for leads");
        seedTask.setStatus(TaskStatus.queued);
        // ContinuousOrchestrationService quarantines a queued task with targetContext=UNDETERMINED to BLOCKED
        // ("Quarantining non-dispatchable queued task"), so the seed must declare a real target context or the
        // lifecycle this test exercises can never start.
        seedTask.setTargetContext(com.eneik.production.models.persistence.TargetContext.PRODUCT_CODEBASE);
        taskRepository.save(seedTask);

        // 3. Create idle account
        AccountEntity account = new AccountEntity();
        account.setName("Agent Smith");
        // WO #13 (V147): the selector excludes Google Jules; a null provider reads as GOOGLE_JULES.
        account.setProvider("LOCAL_AGY");
        account.setCapabilities("*");
        account.setStatus(AccountStatus.idle);
        account.setEnabled(true);
        account.setApiKey("test-api-key");
        account = accountRepository.save(account);

        project.setFactoryStatus("ready_local");
        projectRepository.save(project);

        final UUID finalProjectId = project.getId();
        Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> !taskRepository.findByProjectIdOrderByCreatedAtDesc(finalProjectId).isEmpty());

        // 2. Continuous loop dispatches the queued task to the idle account.
        continuousOrchestrationService.continuousOrchestrate();

        Awaitility.await()
            .atMost(5, TimeUnit.SECONDS)
            .pollInterval(100, TimeUnit.MILLISECONDS)
            .until(() -> taskRepository.findByProjectIdOrderByCreatedAtDesc(finalProjectId).get(0).getStatus() == com.eneik.production.models.persistence.TaskStatus.claimed);

        // 3. Assertions
        java.util.List<TaskEntity> tasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        assertThat(tasks).isNotEmpty();
        UUID taskId = tasks.get(0).getId();


        TaskEntity task = taskRepository.findById(taskId).orElseThrow();
        assertThat(task.getStatus()).isEqualTo(TaskStatus.claimed);
        final java.util.UUID finalAccId = account.getId();
        org.awaitility.Awaitility.await().atMost(2, java.util.concurrent.TimeUnit.SECONDS).until(() -> accountRepository.findById(finalAccId).get().getStatus() == AccountStatus.busy);
        assertThat(accountRepository.findById(account.getId()).orElseThrow().getStatus()).isEqualTo(AccountStatus.busy);

                // Mock the GateOrchestrator so that tests can simulate a passed gate without real validation
        org.mockito.Mockito.doAnswer(invocation -> {
            TaskEntity t = invocation.getArgument(0);
            t.setQualityGatePassed(true);
            return null;
        }).when(gateOrchestrator).runQualityGate(org.mockito.ArgumentMatchers.any());
        // 6. Complete implementer claim. The implementer's PR open is what admits the task to review
        // (Law 16 / model rule 8.20: review requires a review artifact belonging to the task). Without one,
        // complete() now records the attempt as failed rather than creating a review state with nothing to
        // review - so the artifact must exist before the completion, exactly as it does in production.
        var implementerSession = new com.eneik.production.models.persistence.JulesSessionEntity();
        implementerSession.setTaskId(taskId);
        implementerSession.setPrUrl("https://github.com/acme/app/pull/1");
        implementerSession.setStatus("pr_opened");
        implementerSession = julesSessionRepository.save(implementerSession);

        claimService.complete(taskId);

        task = taskRepository.findById(taskId).orElseThrow();
        assertThat(task.getStatus()).isEqualTo(TaskStatus.review);


        // 7. Dispatch Reviewer
        AccountEntity reviewerAccount = new AccountEntity();
        reviewerAccount.setName("Reviewer Agent");
        reviewerAccount.setCapabilities("*");
        reviewerAccount.setStatus(AccountStatus.idle);
        reviewerAccount.setEnabled(true);
        reviewerAccount = accountRepository.save(reviewerAccount);
        final java.util.UUID revId = reviewerAccount.getId();

        claimService.claimReviewer(taskId, revId);

        assertThat(accountRepository.findById(revId).orElseThrow().getStatus()).isEqualTo(AccountStatus.busy);

        // 8. Complete reviewer claim.
        //
        // 2026-08-30 (model rules 8.20 / 8.12): this used to be pinned as "must stay in review". A review
        // state with no artifact of its own is a state without exits - the review dispatcher keeps sending
        // it to a reviewer with nothing to read and its claim is never released. An attempt that ended
        // without delivering is `failed`, which has exits (bounded resume, or re-ordering of the
        // requirement). The refusal of `done` itself is unchanged.
        claimService.complete(taskId);
        task = taskRepository.findById(taskId).orElseThrow();
        assertThat(task.getStatus())
                .as("a code-owing role with no merge on main must not be recorded as done, and must not be left in a review it cannot exit")
                .isEqualTo(TaskStatus.failed);

        // The other side of the same predicate: with a merge on main the transition does complete. It needs
        // its own task, because the refusal above is terminal by design.
        com.eneik.production.models.persistence.TaskEntity mergedTask =
                new com.eneik.production.models.persistence.TaskEntity();
        mergedTask.setProject(project);
        mergedTask.setRole(roleRepository.findById("BARCAN-TAG-00").orElseThrow());
        mergedTask.setTitle("Merged deliverable");
        mergedTask.setDescription("Merged deliverable");
        mergedTask.setStatus(TaskStatus.queued);
        mergedTask.setTargetContext(com.eneik.production.models.persistence.TargetContext.PRODUCT_CODEBASE);
        mergedTask = taskRepository.save(mergedTask);

        claimService.claimSpecificTask(mergedTask.getId(), account.getId());

        var mergedSession = new com.eneik.production.models.persistence.JulesSessionEntity();
        mergedSession.setTaskId(mergedTask.getId());
        mergedSession.setPrUrl("https://github.com/acme/app/pull/2");
        mergedSession.setStatus("pr_opened");
        mergedSession = julesSessionRepository.save(mergedSession);

        var review = new com.eneik.production.models.persistence.PrReviewEntity();
        review.setJulesSessionId(mergedSession.getId());
        review.setPrUrl("https://github.com/acme/app/pull/2");
        review.setMerged(true);
        review.setHasCode(true);
        review.setBaseRef("main");
        review.setCiStatus("success");
        review.setRiskLevel("LOW");
        prReviewRepository.save(review);

        mergedTask.setStatus(TaskStatus.review);
        taskRepository.save(mergedTask);

        claimService.complete(mergedTask.getId());
        assertThat(taskRepository.findById(mergedTask.getId()).orElseThrow().getStatus())
                .as("with a merged pull request on main, the same transition completes")
                .isEqualTo(TaskStatus.done);

        // Some asynchronous operations might take time to release the claim. Just wait a tiny bit or force it if it's meant to be idle.
        // Actually, if it's 'busy' in the DB, Awaitility will help.
        Awaitility.await().atMost(2, TimeUnit.SECONDS).until(() -> accountRepository.findById(revId).get().getStatus() == AccountStatus.idle);
    }
}
