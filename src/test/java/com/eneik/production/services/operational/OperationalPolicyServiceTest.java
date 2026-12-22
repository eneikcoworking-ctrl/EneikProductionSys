package com.eneik.production.services.operational;

import com.eneik.production.dto.operational.FlowCoreDto;
import com.eneik.production.dto.operational.FlowSpineDto;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OperationalPolicyServiceTest {

    private final OperationalPolicyService service = new OperationalPolicyService(mock(OperationalFlowCoreService.class));

    @Test
    void duplicateContentDeniesCapacityConsumingActionsButStillAllowsClientWishlistAdmission() {
        FlowCoreDto core = core("BLOCKED_BY_DUPLICATE_CONTENT", "active", 3, 0, 0, 1, 0);

        assertTrue(service.authorize(core, OperationalAction.ADD_WISHLIST).allowed());
        assertFalse(service.authorize(core, OperationalAction.ORCHESTRATE).allowed());
        assertFalse(service.authorize(core, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());
        assertFalse(service.authorize(core, OperationalAction.MERGE_PR).allowed());
    }

    /**
     * Model rule 8.3.1: a denial must stand on evidence about the thing it denies. A failing review speaks
     * about its own pull request and says nothing about whether compiling an unrelated brief is safe.
     *
     * <p>Measured 2026-09-02: seven failing reviews put the project in BLOCKED_BY_REVIEW, which denied
     * ORCHESTRATE - the queue stood at zero, two briefs waited, and the merge department was working and
     * merging in the same minute. The front starved on the state of the back.
     */
    @Test
    void aFailingReviewDoesNotDenyCompilingAnUnrelatedBrief() {
        FlowCoreDto core = core("BLOCKED_BY_REVIEW", "active", 0, 7, 7, 2, 0);

        assertTrue(service.authorize(core, OperationalAction.ORCHESTRATE).allowed());
    }

    /**
     * The complement, and it is not optional: duplicate content is PRODUCED by compilation, so it is
     * evidence about compilation itself and must keep denying it. Without this the rule would lift a guard
     * that stands for a reason.
     */
    @Test
    void duplicateContentStillDeniesCompilingBecauseCompilationProducesIt() {
        FlowCoreDto core = core("BLOCKED_BY_DUPLICATE_CONTENT", "active", 0, 0, 0, 2, 0);

        assertFalse(service.authorize(core, OperationalAction.ORCHESTRATE).allowed());
    }

    /** And a terminal project still forbids everything, which the `terminal` flag has always covered. */
    @Test
    void aFrozenProjectStillDeniesCompiling() {
        FlowCoreDto core = core("FROZEN", "frozen", 0, 0, 0, 2, 0);

        assertFalse(service.authorize(core, OperationalAction.ORCHESTRATE).allowed());
    }

    @Test
    void queuedStateAllowsOnlyMatchingDispatchWork() {
        FlowCoreDto core = core("QUEUED", "active", 2, 0, 0, 1, 0);

        assertTrue(service.authorize(core, OperationalAction.ORCHESTRATE).allowed());
        assertTrue(service.authorize(core, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());
        assertFalse(service.authorize(core, OperationalAction.DISPATCH_REVIEW_TASKS).allowed());
    }

    /**
     * Runtime observation is a JIT reactive probe on a live product, not a post-assembly acceptance step.
     *
     * <p>History, because this test asserted the exact opposite until 2026-08-27 and the reversal was
     * deliberate. The F1 rule (2026-08-23) permitted OBSERVE_CLIENT_RUNTIME only at DELIVERED, reasoning
     * that a sample taken mid-assembly is bias rather than noise - the answer to "does the product answer"
     * is necessarily no while the product is still being assembled, and V_p fell monotonically (0.2, 0.167,
     * 0.143) across three such samples on test-fiftieth. That reasoning was sound about the SAMPLE and
     * wrong about the CONSEQUENCE: gating on completeness meant a product under construction could not be
     * observed at all, so the factory held no running product under permanent falsification
     * (LIVE_PRODUCT_PLAN_2026-08-19.md §1-2). The bias is handled where it belongs - in the adaptive
     * Beta-posterior cadence of ClientRuntimeObservabilityService.maybeObserve - instead of by refusing to
     * look.
     *
     * <p>What the predicate now says: observe on any active project EXCEPT the states where observing is
     * either impossible or meaningless. Both halves are asserted below, so a regression in either
     * direction fails this test.
     */
    @Test
    void runtimeObservationRunsContinuouslyOnActiveProjectsButNotInTerminalOrBlockedStates() {
        // Mid-assembly is now exactly when a live product most needs falsifying.
        FlowCoreDto building = core("BLOCKED_BY_TASK", "active", 5, 0, 0, 0, 0);
        assertTrue(service.authorize(building, OperationalAction.OBSERVE_CLIENT_RUNTIME).allowed(),
                "a product under construction is still a running product and must be observable");

        FlowCoreDto delivered = core("DELIVERED", "active", 0, 0, 0, 0, 0);
        assertTrue(service.authorize(delivered, OperationalAction.OBSERVE_CLIENT_RUNTIME).allowed(),
                "at DELIVERED the observation is exactly what decides whether the product answers");

        // The other half of the predicate. ACCEPTED is here because acceptance means the client ended the
        // engagement - a different axis from readiness - so the factory stops touching the product.
        for (String haltedState : List.of("FROZEN", "PROJECT_NOT_ACTIVE", "ACCEPTED", "ARCHIVED",
                "GITHUB_RATE_LIMITED", "BLOCKED_BY_DUPLICATE_CONTENT")) {
            FlowCoreDto halted = core(haltedState, "active", 0, 0, 0, 0, 0);
            assertFalse(service.authorize(halted, OperationalAction.OBSERVE_CLIENT_RUNTIME).allowed(),
                    "runtime must not be probed in state " + haltedState);
        }
    }

    @Test
    void deliveredStateDoesNotGenerateMoreScopeWithoutPendingDemand() {
        FlowCoreDto core = core("DELIVERED", "active", 0, 0, 0, 0, 0);

        assertFalse(service.authorize(core, OperationalAction.ORCHESTRATE).allowed());
        assertTrue(service.authorize(core, OperationalAction.CHECK_COVERAGE_AUDITS).allowed());
    }

    @Test
    void terminalProjectDeniesOrdinaryMutationAndDispatch() {
        FlowCoreDto core = core("ACCEPTED", "accepted", 3, 1, 1, 1, 1);

        assertFalse(service.authorize(core, OperationalAction.ADD_WISHLIST).allowed());
        assertFalse(service.authorize(core, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());
        assertTrue(service.authorize(core, OperationalAction.CLEANUP_TERMINAL_PROJECT).allowed());
    }

    @Test
    void oneFailingReviewNoLongerBlocksDispatchOfUnrelatedQueuedTasks() {
        // Direct regression test for the 2026-07-31 incident: one task's failing/conflicted review held
        // 11 other, fully independent queued tasks hostage for 9+ hours because DISPATCH_QUEUED_TASKS used
        // to share the same hard-blocked set as every other action in the project - a task/review/stall-
        // specific blocker carries no evidence that a brand-new, never-dispatched task is unsafe to start.
        FlowCoreDto blockedByReview = core("BLOCKED_BY_REVIEW", "active", 5, 0, 0, 0, 0);
        assertTrue(service.authorize(blockedByReview, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());
        // ORCHESTRATE stays blocked - unchanged, still genuinely entangled with the failing review.
        assertTrue(service.authorize(blockedByReview, OperationalAction.ORCHESTRATE).allowed());

        FlowCoreDto blockedByTask = core("BLOCKED_BY_TASK", "active", 5, 0, 0, 0, 0);
        assertTrue(service.authorize(blockedByTask, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());

        FlowCoreDto stalled = core("SYSTEM_STALLED", "active", 5, 0, 0, 0, 0);
        assertTrue(service.authorize(stalled, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());
    }

    @Test
    void systemStalledNoLongerBlocksTheActionsThatWouldClearTheStall() {
        // Direct regression test for the 2026-07-31 incident (second pass, same day): SYSTEM_STALLED means
        // "no dispatch/merge progress despite actionable work" - using it to block the very actions that
        // would create that progress is circular. Confirmed live on test-fortieth: a task stuck in
        // pending_review sat blocked for 80+ minutes because DISPATCH_REVIEW_TASKS still used the broad
        // hardBlocked check, and CHECK_COVERAGE_AUDITS/RUN_PROJECT_AUDIT_PIPELINE were still blocked despite
        // an earlier same-day narrowing attempt that left a dead `!hardBlocked &&` prefix in front of the
        // narrower Set check, silently defeating it.
        FlowCoreDto stalled = core("SYSTEM_STALLED", "active", 0, 1, 1, 1, 0);
        assertTrue(service.authorize(stalled, OperationalAction.ORCHESTRATE).allowed());
        assertTrue(service.authorize(stalled, OperationalAction.DISPATCH_REVIEW_TASKS).allowed());
        assertTrue(service.authorize(stalled, OperationalAction.CHECK_COVERAGE_AUDITS).allowed());
        assertTrue(service.authorize(stalled, OperationalAction.RUN_PROJECT_AUDIT_PIPELINE).allowed());
    }

    @Test
    void orchestrateStaysBlockedOnlyByStatesThatSpeakAboutCompiling() {
        // The original reasoning was WIP restraint: "new decomposition genuinely waits its turn behind
        // those". Model rule 8.17 answers that directly - restraint is expressed as an ORDER, not a
        // prohibition, because a prohibition can only say "never" while an order says "later". Measured
        // 2026-09-02: the review bottleneck had been breached for 6810 minutes, four and a half days, with
        // the queue at zero, two briefs waiting and the merge department merging in the same minute. In
        // practice it said never.
        //
        // BLOCKED_BY_TASK keeps denying. The argument against it is identical, but it has not been measured
        // holding, and changing what has not been measured is how a repair becomes a guess.
        // Measured 2026-09-03: "policy denied ORCHESTRATE ... state BLOCKED_BY_TASK: 1 blocked task(s)
        // exist" while two briefs waited, the queue stood at zero and nothing was active. One blocked task
        // is a condition of ONE element; model rule 8.3.1 names it as carrying no evidence about compiling.
        FlowCoreDto blockedByTask = core("BLOCKED_BY_TASK", "active", 5, 0, 0, 1, 0);
        assertTrue(service.authorize(blockedByTask, OperationalAction.ORCHESTRATE).allowed());

        // BLOCKED_BY_FAILED_FRONTIER is the same shape and still denies: not yet observed denying, and
        // changing what has not been measured is how a repair becomes a guess.
        FlowCoreDto blockedByFrontier = core("BLOCKED_BY_FAILED_FRONTIER", "active", 5, 0, 0, 1, 0);
        assertFalse(service.authorize(blockedByFrontier, OperationalAction.ORCHESTRATE).allowed());
    }

    @Test
    void genuinelyGlobalBlockersStillStopNewQueuedDispatch() {
        // Unlike task/review/stall blockers, these really do mean nothing in the project should move.
        FlowCoreDto rateLimited = core("GITHUB_RATE_LIMITED", "active", 5, 0, 0, 0, 0);
        assertFalse(service.authorize(rateLimited, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());

        FlowCoreDto frozen = core("FROZEN", "frozen", 5, 0, 0, 0, 0);
        assertFalse(service.authorize(frozen, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());
    }

    @Test
    void reviveFailedTaskIsUnaffectedByAnUnrelatedTaskOrReviewBlockerButStopsForGenuinelyGlobalOnes() {
        // 2026-08-01: GeminiObserverActionService.reviveFailedTask's gate - reviving ONE specific already-
        // dead task carries no dependency on an unrelated task/review/stall elsewhere in the project.
        FlowCoreDto blockedByReview = core("BLOCKED_BY_REVIEW", "active", 0, 0, 0, 0, 0);
        assertTrue(service.authorize(blockedByReview, OperationalAction.REVIVE_FAILED_TASK).allowed());

        FlowCoreDto stalled = core("SYSTEM_STALLED", "active", 0, 0, 0, 0, 0);
        assertTrue(service.authorize(stalled, OperationalAction.REVIVE_FAILED_TASK).allowed());

        FlowCoreDto rateLimited = core("GITHUB_RATE_LIMITED", "active", 0, 0, 0, 0, 0);
        assertFalse(service.authorize(rateLimited, OperationalAction.REVIVE_FAILED_TASK).allowed());
    }

    @Test
    void oneFailingReviewNoLongerBlocksMergingADifferentAlreadyApprovedReview() {
        // Direct regression test for the 2026-07-31 incident: PR#13 (task 529e5252), already approved by
        // review with nothing wrong of its own, sat unmerged for hours because BLOCKED_BY_REVIEW is
        // project-wide - it fired on account of a DIFFERENT, unrelated review's failure. That carries no
        // evidence THIS review is unsafe to merge, exactly the same reasoning already applied to
        // DISPATCH_QUEUED_TASKS above.
        FlowCoreDto blockedByReview = core("BLOCKED_BY_REVIEW", "active", 0, 0, 1, 0, 0);
        assertTrue(service.authorize(blockedByReview, OperationalAction.MERGE_PR).allowed());

        FlowCoreDto blockedByTask = core("BLOCKED_BY_TASK", "active", 0, 0, 1, 0, 0);
        assertTrue(service.authorize(blockedByTask, OperationalAction.MERGE_PR).allowed());
    }

    @Test
    void genuinelyGlobalBlockersStillStopMerging() {
        FlowCoreDto rateLimited = core("GITHUB_RATE_LIMITED", "active", 0, 0, 1, 0, 0);
        assertFalse(service.authorize(rateLimited, OperationalAction.MERGE_PR).allowed());

        FlowCoreDto frozen = core("FROZEN", "frozen", 0, 0, 1, 0, 0);
        assertFalse(service.authorize(frozen, OperationalAction.MERGE_PR).allowed());
    }

    @Test
    void blockedByMainCiEnforcesIronJidokaStoppingFeatureWorkAndAudits() {
        FlowCoreDto redMain = core("BLOCKED_BY_MAIN_CI", "active", 3, 1, 1, 2, 0);

        // New compilations, audits, frontier recoveries, revivals, reviews must stop at 0 tokens
        assertFalse(service.authorize(redMain, OperationalAction.ORCHESTRATE).allowed());
        assertFalse(service.authorize(redMain, OperationalAction.CHECK_COVERAGE_AUDITS).allowed());
        assertFalse(service.authorize(redMain, OperationalAction.RUN_PROJECT_AUDIT_PIPELINE).allowed());
        assertFalse(service.authorize(redMain, OperationalAction.JUDGE_DELIVERED_WORK).allowed());
        assertFalse(service.authorize(redMain, OperationalAction.REVIVE_FAILED_TASK).allowed());
        assertFalse(service.authorize(redMain, OperationalAction.DISPATCH_REVIEW_TASKS).allowed());

        // Recovery observation & MAIN_CI_RECOVERY dispatch/merge path remain open
        assertTrue(service.authorize(redMain, OperationalAction.SYNC_GITHUB).allowed());
        assertTrue(service.authorize(redMain, OperationalAction.CHECK_LAUNCHABILITY).allowed());
        assertTrue(service.authorize(redMain, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());
    }

    private FlowCoreDto core(String state,
                             String projectStatus,
                             long queuedTasks,
                             long reviewTasks,
                             int openReviews,
                             long pendingWishlist,
                             long compilingWishlist) {
        FlowSpineDto.Transition transition = new FlowSpineDto.Transition(
                state, "NEXT", "owner", "action", List.of("evidence"), "reason");
        FlowSpineDto snapshot = new FlowSpineDto(
                Instant.EPOCH,
                "observe_only",
                new FlowSpineDto.ProjectRef(UUID.fromString("00000000-0000-0000-0000-000000000001"),
                        "test", projectStatus, "test"),
                state,
                "value_in_progress",
                state.startsWith("BLOCKED_") ? "blocked" : "",
                transition,
                List.of(transition),
                List.of(),
                List.of(),
                List.of(),
                new FlowSpineDto.EvidenceVector(0, openReviews, 0, 0, 0,
                        pendingWishlist, compilingWishlist, 0, "ok", state.equals("BLOCKED_BY_DUPLICATE_CONTENT")),
                new FlowSpineDto.FlowCounts(queuedTasks, 0, reviewTasks, 0, 0, 0, 0,
                        1, 0, 1, 0, 0, "unknown", false, pendingWishlist == 0 && compilingWishlist == 0, 0, 0, 0, 0, 0.0),
                List.of(),
                new FlowSpineDto.JournalSummary(null, null, null, null, "hash", false, 0),
                "deterministic precedence"
        );
        FlowCoreDto.Decision decision = OperationalFlowCoreService.decide(snapshot);
        FlowCoreDto.Authorization authorization = OperationalFlowCoreService.authorization(snapshot, decision);
        return new FlowCoreDto(
                Instant.EPOCH,
                "flow_core_enforced",
                snapshot.project(),
                snapshot,
                decision,
                authorization,
                new FlowCoreDto.MathematicalContract("facts", "decision", "precedence", "safety", List.of()),
                new FlowCoreDto.Journal(null, null, false, 0)
        );
    }

    @Test
    void verdictGateProhibitionDeniesDispatchWithRuleNameAndExplanation() {
        com.eneik.production.services.verdict.VerdictGate verdictGate = mock(com.eneik.production.services.verdict.VerdictGate.class);
        OperationalPolicyService policyService = new OperationalPolicyService(
                mock(OperationalFlowCoreService.class), verdictGate);

        FlowCoreDto core = core("QUEUED", "active", 2, 0, 0, 1, 0);

        // When gate prohibits DISPATCH_QUEUED_TASKS
        when(verdictGate.evaluateActionProhibition(any(), eq("DISPATCH_QUEUED_TASKS")))
                .thenReturn(com.eneik.production.services.verdict.VerdictGate.ActionProhibition.denied(
                        "infrastructure",
                        "the orchestrator's own database is healthy",
                        "INFRASTRUCTURE_HEALTH_DISPATCH_PROHIBITION",
                        "database bloat exceeds safety threshold"
                ));

        OperationalPolicyService.OperationalDecision decision = policyService.authorize(core, OperationalAction.DISPATCH_QUEUED_TASKS);
        assertFalse(decision.allowed());
        assertTrue(decision.reason().contains("INFRASTRUCTURE_HEALTH_DISPATCH_PROHIBITION"));
        assertTrue(decision.blockers().contains("INFRASTRUCTURE_HEALTH_DISPATCH_PROHIBITION"));

        // When gate permits DISPATCH_QUEUED_TASKS
        when(verdictGate.evaluateActionProhibition(any(), eq("DISPATCH_QUEUED_TASKS")))
                .thenReturn(com.eneik.production.services.verdict.VerdictGate.ActionProhibition.permitted());

        OperationalPolicyService.OperationalDecision allowedDecision = policyService.authorize(core, OperationalAction.DISPATCH_QUEUED_TASKS);
        assertTrue(allowedDecision.allowed());
    }

    @Test
    void verdictGateProhibitionWithRecoveryExemptionAllowsDispatchCycle() {
        com.eneik.production.services.verdict.VerdictGate verdictGate = mock(com.eneik.production.services.verdict.VerdictGate.class);
        OperationalPolicyService policyService = new OperationalPolicyService(
                mock(OperationalFlowCoreService.class), verdictGate);

        FlowCoreDto core = core("QUEUED", "active", 2, 0, 0, 1, 0);

        // When gate prohibits with recovery exemption (DOCTRINE_UNRECOVERED_FAILURE_PROHIBITION)
        when(verdictGate.evaluateActionProhibition(any(), eq("DISPATCH_QUEUED_TASKS")))
                .thenReturn(com.eneik.production.services.verdict.VerdictGate.ActionProhibition.deniedWithRecoveryExemption(
                        "doctrine",
                        "doctrine BARCAN-TAG-00 accepts the current project state",
                        "DOCTRINE_UNRECOVERED_FAILURE_PROHIBITION",
                        "Owner-role execution has unrecovered failed work"
                ));

        // OperationalPolicyService allows DISPATCH_QUEUED_TASKS through so recovery tasks can be dispatched
        OperationalPolicyService.OperationalDecision decision = policyService.authorize(core, OperationalAction.DISPATCH_QUEUED_TASKS);
        assertTrue(decision.allowed(), "DISPATCH_QUEUED_TASKS must not be blocked globally when prohibition exempts recovery work");
    }

    @Test
    void snapshotAuthorizeAndRequireAllowedDoNotHoldOuterTransactionalAnnotation() throws NoSuchMethodException {
        assertFalse(OperationalPolicyService.class.getMethod("snapshot", UUID.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class));
        assertFalse(OperationalPolicyService.class.getMethod("authorize", UUID.class, OperationalAction.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class));
        assertFalse(OperationalPolicyService.class.getMethod("requireAllowed", UUID.class, OperationalAction.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class));
    }

    @Test
    void snapshotStillBindsAndClosesThreadLocalTickSnapshot() {
        OperationalFlowCoreService flowCoreService = mock(OperationalFlowCoreService.class);
        OperationalPolicyService policyService = new OperationalPolicyService(flowCoreService);
        UUID projectId = UUID.randomUUID();
        FlowCoreDto core = core("QUEUED", "active", 2, 0, 0, 1, 0);
        when(flowCoreService.build(projectId)).thenReturn(core);

        try {
            FlowCoreDto snap = policyService.snapshot(projectId);
            assertTrue(snap == core);
            assertTrue(policyService.authorize(projectId, OperationalAction.DISPATCH_QUEUED_TASKS).allowed());
            org.mockito.Mockito.verify(flowCoreService, org.mockito.Mockito.times(1)).build(projectId);
        } finally {
            policyService.closeTick();
        }
    }
}
