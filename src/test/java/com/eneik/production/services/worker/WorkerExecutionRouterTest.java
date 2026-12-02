package com.eneik.production.services.worker;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.AccountStatus;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.JulesSessionRepository;
import com.eneik.production.services.settings.SystemSettingsService;
import com.eneik.production.services.worker.agy.LocalAgyWorktreeExecutionEngine;
import com.eneik.production.services.worker.deepseek.DeepSeekBudgetGuardClient;
import com.eneik.production.services.worker.deepseek.DeepSeekQuotaExhaustedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Popperian falsification barriers for WO #21 (Mechanism #23, D002/D003/D013/D008):
 * Provider isolation in WorkerExecutionRouter so non-DEEPSEEK accounts (LOCAL_AGY / remotecli*)
 * are never dispatched to DeepSeek or poisoned into AccountStatus.api_blocked on DeepSeek 401/429.
 */
class WorkerExecutionRouterTest {

    private DeepSeekWorktreeExecutionEngine mockDeepSeek;
    private JulesExecutionEngine mockJules;
    private LocalAgyWorktreeExecutionEngine mockLocalAgy;
    private SystemSettingsService mockSettings;
    private AccountRepository mockAccountRepo;
    private JulesSessionRepository mockSessionRepo;
    private WorkerExecutionRouter router;
    private TaskEntity task;

    @BeforeEach
    void setUp() {
        mockDeepSeek = mock(DeepSeekWorktreeExecutionEngine.class);
        mockJules = mock(JulesExecutionEngine.class);
        mockLocalAgy = mock(LocalAgyWorktreeExecutionEngine.class);
        mockSettings = mock(SystemSettingsService.class);
        mockAccountRepo = mock(AccountRepository.class);
        mockSessionRepo = mock(JulesSessionRepository.class);

        router = new WorkerExecutionRouter(
                mockDeepSeek,
                mockJules,
                mockLocalAgy,
                mockSettings,
                mockAccountRepo,
                mockSessionRepo
        );

        task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("WO #21 Provider Isolation Task");
    }

    @Test
    @DisplayName("Gate 21-1 (HYBRID): LOCAL_AGY account is never passed to DeepSeek, never poisoned to api_blocked on 401, and falls back intact to LOCAL_AGY")
    void gate21_1_hybridNeverPassesOrPoisonsLocalAgyAccount() {
        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn("HYBRID");
        when(mockSettings.effectiveValue("deepseek_api_key")).thenReturn("sk-global-deepseek-key");

        AccountEntity localAgyAccount = new AccountEntity();
        localAgyAccount.setId(UUID.randomUUID());
        localAgyAccount.setName("remotecli3");
        localAgyAccount.setProvider("LOCAL_AGY");
        localAgyAccount.setStatus(AccountStatus.idle);
        localAgyAccount.setEnabled(true);
        localAgyAccount.setApiKey("non-deepseek-key");

        when(mockAccountRepo.findAll()).thenReturn(List.of(localAgyAccount));
        when(mockDeepSeek.dispatch(eq(task), any(), eq("IMPLEMENTER")))
                .thenThrow(new DeepSeekQuotaExhaustedException("HTTP 401 Authentication Fails", 401));

        WorkerDispatchResult agyOk = WorkerDispatchResult.ok(
                UUID.randomUUID(), "local-agy-session-21", WorkerEngineType.LOCAL_AGY, null);
        when(mockLocalAgy.dispatch(task, localAgyAccount, "IMPLEMENTER")).thenReturn(agyOk);

        WorkerDispatchResult result = router.dispatch(task, localAgyAccount, "IMPLEMENTER");

        assertTrue(result.success());
        assertEquals(WorkerEngineType.LOCAL_AGY, result.engineType());

        ArgumentCaptor<AccountEntity> deepSeekAccountCaptor = ArgumentCaptor.forClass(AccountEntity.class);
        verify(mockDeepSeek).dispatch(eq(task), deepSeekAccountCaptor.capture(), eq("IMPLEMENTER"));
        assertNull(deepSeekAccountCaptor.getValue(),
                "LOCAL_AGY account must never be forwarded into deepSeekEngine.dispatch(...)");

        assertEquals(AccountStatus.idle, localAgyAccount.getStatus(),
                "LOCAL_AGY account must NOT be poisoned to api_blocked by DeepSeek 401");
        verify(mockAccountRepo, never()).save(localAgyAccount);
        verify(mockLocalAgy).dispatch(task, localAgyAccount, "IMPLEMENTER");
        verifyNoInteractions(mockJules);
    }

    @Test
    @DisplayName("Gate 21-1b (HYBRID with pool): when passed LOCAL_AGY account while an idle DEEPSEEK account exists, DeepSeek uses the DEEPSEEK account and only blocks it on 429 while LOCAL_AGY stays intact")
    void gate21_1b_hybridSelectsIdleDeepSeekAccountAndProtectsCallerLocalAgyAccount() {
        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn("HYBRID");

        AccountEntity localAgyAccount = new AccountEntity();
        localAgyAccount.setId(UUID.randomUUID());
        localAgyAccount.setName("remotecli5");
        localAgyAccount.setProvider("LOCAL_AGY");
        localAgyAccount.setStatus(AccountStatus.idle);
        localAgyAccount.setEnabled(true);
        localAgyAccount.setApiKey("local-agy-token");

        AccountEntity deepSeekAccount = new AccountEntity();
        deepSeekAccount.setId(UUID.randomUUID());
        deepSeekAccount.setName("deepseek-pool-1");
        deepSeekAccount.setProvider("DEEPSEEK");
        deepSeekAccount.setStatus(AccountStatus.idle);
        deepSeekAccount.setEnabled(true);
        deepSeekAccount.setApiKey("sk-deepseek-real");

        when(mockAccountRepo.findAll()).thenReturn(List.of(localAgyAccount, deepSeekAccount));
        when(mockDeepSeek.dispatch(task, deepSeekAccount, "IMPLEMENTER"))
                .thenThrow(new DeepSeekQuotaExhaustedException("HTTP 429 Rate Limit", 429));

        WorkerDispatchResult agyOk = WorkerDispatchResult.ok(
                UUID.randomUUID(), "local-agy-session-22", WorkerEngineType.LOCAL_AGY, null);
        when(mockLocalAgy.dispatch(task, localAgyAccount, "IMPLEMENTER")).thenReturn(agyOk);

        WorkerDispatchResult result = router.dispatch(task, localAgyAccount, "IMPLEMENTER");

        assertTrue(result.success());
        verify(mockDeepSeek).dispatch(task, deepSeekAccount, "IMPLEMENTER");
        assertEquals(AccountStatus.api_blocked, deepSeekAccount.getStatus());
        verify(mockAccountRepo).save(deepSeekAccount);

        assertEquals(AccountStatus.idle, localAgyAccount.getStatus(),
                "Caller LOCAL_AGY account must remain idle");
        verify(mockAccountRepo, never()).save(localAgyAccount);
        verify(mockLocalAgy).dispatch(task, localAgyAccount, "IMPLEMENTER");
    }

    @Test
    @DisplayName("Gate 21-1c (DEEPSEEK_WORKTREE): non-DEEPSEEK account is never forwarded to deepSeekEngine.dispatch")
    void gate21_1c_deepseekWorktreeModeIsolatesNonDeepSeekAccount() {
        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn("DEEPSEEK_WORKTREE");

        AccountEntity localAgyAccount = new AccountEntity();
        localAgyAccount.setName("remotecli7");
        localAgyAccount.setProvider("LOCAL_AGY");
        localAgyAccount.setStatus(AccountStatus.idle);
        localAgyAccount.setEnabled(true);
        localAgyAccount.setApiKey("non-deepseek-key");

        when(mockAccountRepo.findAll()).thenReturn(List.of(localAgyAccount));
        WorkerDispatchResult dsOk = WorkerDispatchResult.ok(
                UUID.randomUUID(), "deepseek-session-1", WorkerEngineType.DEEPSEEK_WORKTREE, null);
        when(mockDeepSeek.dispatch(eq(task), isNull(), eq("IMPLEMENTER"))).thenReturn(dsOk);

        WorkerDispatchResult result = router.dispatch(task, localAgyAccount, "IMPLEMENTER");

        assertTrue(result.success());
        verify(mockDeepSeek).dispatch(task, null, "IMPLEMENTER");
        verify(mockDeepSeek, never()).dispatch(task, localAgyAccount, "IMPLEMENTER");
    }

    @Test
    @DisplayName("Gate 21-2: Genuine DEEPSEEK account is still marked api_blocked and saved on DeepSeekQuotaExhaustedException (401/429)")
    void gate21_2_genuineDeepSeekAccountIsBlockedOn401And429() {
        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn("HYBRID");

        for (int statusCode : new int[]{401, 429}) {
            reset(mockDeepSeek, mockLocalAgy, mockAccountRepo);

            AccountEntity deepSeekAccount = new AccountEntity();
            deepSeekAccount.setId(UUID.randomUUID());
            deepSeekAccount.setName("deepseek-primary-" + statusCode);
            deepSeekAccount.setProvider("DEEPSEEK");
            deepSeekAccount.setStatus(AccountStatus.idle);
            deepSeekAccount.setEnabled(true);
            deepSeekAccount.setApiKey("sk-real-deepseek-key");

            when(mockAccountRepo.findAll()).thenReturn(List.of(deepSeekAccount));
            when(mockDeepSeek.dispatch(task, deepSeekAccount, "IMPLEMENTER"))
                    .thenThrow(new DeepSeekQuotaExhaustedException("HTTP " + statusCode, statusCode));
            when(mockLocalAgy.dispatch(task, null, "IMPLEMENTER"))
                    .thenReturn(WorkerDispatchResult.ok(UUID.randomUUID(), "agy-" + statusCode, WorkerEngineType.LOCAL_AGY, null));

            WorkerDispatchResult result = router.dispatch(task, deepSeekAccount, "IMPLEMENTER");

            assertTrue(result.success());
            assertEquals(AccountStatus.api_blocked, deepSeekAccount.getStatus(),
                    "Genuine DEEPSEEK account must be marked api_blocked on HTTP " + statusCode);
            assertNotNull(deepSeekAccount.getStatusChangedAt());
            verify(mockAccountRepo).save(deepSeekAccount);
            verify(mockLocalAgy).dispatch(task, null, "IMPLEMENTER");
            verify(mockLocalAgy, never()).dispatch(task, deepSeekAccount, "IMPLEMENTER");
        }
    }

    @Test
    @DisplayName("Gate 24-1 (D003/D010): HYBRID failover from DEEPSEEK (quota or error) routes to idle LOCAL_AGY account or null, never api_blocked DEEPSEEK")
    void gate24_1_hybridFailoverFromDeepSeekRoutesToIdleLocalAgyOrNull() {
        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn("HYBRID");

        AccountEntity deepSeekAccount = new AccountEntity();
        deepSeekAccount.setId(UUID.randomUUID());
        deepSeekAccount.setName("deepseek-primary");
        deepSeekAccount.setProvider("DEEPSEEK");
        deepSeekAccount.setStatus(AccountStatus.idle);
        deepSeekAccount.setEnabled(true);
        deepSeekAccount.setApiKey("sk-deepseek-key");

        AccountEntity busyLocalAgy = new AccountEntity();
        busyLocalAgy.setId(UUID.randomUUID());
        busyLocalAgy.setName("remotecli3");
        busyLocalAgy.setProvider("LOCAL_AGY");
        busyLocalAgy.setStatus(AccountStatus.busy);
        busyLocalAgy.setEnabled(true);

        AccountEntity idleLocalAgy = new AccountEntity();
        idleLocalAgy.setId(UUID.randomUUID());
        idleLocalAgy.setName("remotecli4");
        idleLocalAgy.setProvider("LOCAL_AGY");
        idleLocalAgy.setStatus(AccountStatus.idle);
        idleLocalAgy.setEnabled(true);

        // Case A: DeepSeekQuotaExhaustedException with idle LOCAL_AGY in pool -> passes idleLocalAgy
        when(mockAccountRepo.findAll()).thenReturn(List.of(deepSeekAccount, busyLocalAgy, idleLocalAgy));
        when(mockDeepSeek.dispatch(task, deepSeekAccount, "IMPLEMENTER"))
                .thenThrow(new DeepSeekQuotaExhaustedException("HTTP 429", 429));
        when(mockLocalAgy.dispatch(task, idleLocalAgy, "IMPLEMENTER"))
                .thenReturn(WorkerDispatchResult.ok(UUID.randomUUID(), "agy-fallback-1", WorkerEngineType.LOCAL_AGY, null));

        WorkerDispatchResult quotaResult = router.dispatch(task, deepSeekAccount, "IMPLEMENTER");
        assertTrue(quotaResult.success());
        assertEquals(AccountStatus.api_blocked, deepSeekAccount.getStatus());
        verify(mockLocalAgy).dispatch(task, idleLocalAgy, "IMPLEMENTER");
        verify(mockLocalAgy, never()).dispatch(task, deepSeekAccount, "IMPLEMENTER");
        verify(mockLocalAgy, never()).dispatch(task, busyLocalAgy, "IMPLEMENTER");

        // Case B: Generic DeepSeek runtime exception with no idle LOCAL_AGY -> passes null (never DEEPSEEK)
        reset(mockDeepSeek, mockLocalAgy, mockAccountRepo);
        deepSeekAccount.setStatus(AccountStatus.idle);
        when(mockAccountRepo.findAll()).thenReturn(List.of(deepSeekAccount, busyLocalAgy));
        when(mockDeepSeek.dispatch(task, deepSeekAccount, "IMPLEMENTER"))
                .thenThrow(new RuntimeException("DeepSeek timeout"));
        when(mockLocalAgy.dispatch(task, null, "IMPLEMENTER"))
                .thenReturn(WorkerDispatchResult.ok(UUID.randomUUID(), "agy-fallback-2", WorkerEngineType.LOCAL_AGY, null));

        WorkerDispatchResult errResult = router.dispatch(task, deepSeekAccount, "IMPLEMENTER");
        assertTrue(errResult.success());
        verify(mockLocalAgy).dispatch(task, null, "IMPLEMENTER");
        verify(mockLocalAgy, never()).dispatch(task, deepSeekAccount, "IMPLEMENTER");
    }

    @Test
    @DisplayName("Gate 24-1b (D003): LOCAL_AGY and LOCAL_AGY_CLI modes never forward DEEPSEEK account to localAgyEngine")
    void gate24_1b_explicitLocalAgyModesIsolateDeepSeekAccount() {
        AccountEntity deepSeekAccount = new AccountEntity();
        deepSeekAccount.setId(UUID.randomUUID());
        deepSeekAccount.setName("deepseek-primary");
        deepSeekAccount.setProvider("DEEPSEEK");
        deepSeekAccount.setStatus(AccountStatus.api_blocked);
        deepSeekAccount.setEnabled(true);

        AccountEntity idleLocalAgy = new AccountEntity();
        idleLocalAgy.setId(UUID.randomUUID());
        idleLocalAgy.setName("remotecli6");
        idleLocalAgy.setProvider("LOCAL_AGY");
        idleLocalAgy.setStatus(AccountStatus.idle);
        idleLocalAgy.setEnabled(true);

        for (String modeName : new String[]{"LOCAL_AGY", "LOCAL_AGY_CLI"}) {
            reset(mockLocalAgy, mockAccountRepo);
            when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn(modeName);
            when(mockAccountRepo.findAll()).thenReturn(List.of(deepSeekAccount, idleLocalAgy));
            when(mockLocalAgy.dispatch(task, idleLocalAgy, "IMPLEMENTER"))
                    .thenReturn(WorkerDispatchResult.ok(UUID.randomUUID(), "agy-" + modeName, WorkerEngineType.LOCAL_AGY, null));

            WorkerDispatchResult res = router.dispatch(task, deepSeekAccount, "IMPLEMENTER");
            assertTrue(res.success());
            verify(mockLocalAgy).dispatch(task, idleLocalAgy, "IMPLEMENTER");
            verify(mockLocalAgy, never()).dispatch(task, deepSeekAccount, "IMPLEMENTER");
        }
    }

    @Test
    @DisplayName("isLocalAgyAccount predicate strictly accepts LOCAL_AGY / LOCAL_AGY_CLI (case-insensitive) and rejects DEEPSEEK/JULES")
    void isLocalAgyAccountPredicateStrictness() {
        assertFalse(WorkerExecutionRouter.isLocalAgyAccount(null));

        AccountEntity defaultAccount = new AccountEntity();
        assertFalse(WorkerExecutionRouter.isLocalAgyAccount(defaultAccount));

        AccountEntity deepSeek = new AccountEntity();
        deepSeek.setProvider("DEEPSEEK");
        assertFalse(WorkerExecutionRouter.isLocalAgyAccount(deepSeek));

        AccountEntity localAgyUpper = new AccountEntity();
        localAgyUpper.setProvider("LOCAL_AGY");
        assertTrue(WorkerExecutionRouter.isLocalAgyAccount(localAgyUpper));

        AccountEntity localAgyLower = new AccountEntity();
        localAgyLower.setProvider("local_agy");
        assertTrue(WorkerExecutionRouter.isLocalAgyAccount(localAgyLower));

        AccountEntity localAgyCli = new AccountEntity();
        localAgyCli.setProvider("LOCAL_AGY_CLI");
        assertTrue(WorkerExecutionRouter.isLocalAgyAccount(localAgyCli));
    }

    @Test
    @DisplayName("isDeepSeekAccount predicate strictly accepts only provider == DEEPSEEK (case-insensitive)")
    void isDeepSeekAccountPredicateStrictness() {
        assertFalse(WorkerExecutionRouter.isDeepSeekAccount(null));

        AccountEntity nullProvider = new AccountEntity();
        assertFalse(WorkerExecutionRouter.isDeepSeekAccount(nullProvider));

        AccountEntity localAgy = new AccountEntity();
        localAgy.setProvider("LOCAL_AGY");
        assertFalse(WorkerExecutionRouter.isDeepSeekAccount(localAgy));

        AccountEntity jules = new AccountEntity();
        jules.setProvider("GOOGLE_JULES");
        assertFalse(WorkerExecutionRouter.isDeepSeekAccount(jules));

        AccountEntity deepSeekUpper = new AccountEntity();
        deepSeekUpper.setProvider("DEEPSEEK");
        assertTrue(WorkerExecutionRouter.isDeepSeekAccount(deepSeekUpper));

        AccountEntity deepSeekLower = new AccountEntity();
        deepSeekLower.setProvider("deepseek");
        assertTrue(WorkerExecutionRouter.isDeepSeekAccount(deepSeekLower));
    }

    @Test
    @DisplayName("HYBRID skips DeepSeek and fails over to LOCAL_AGY when budget guard denies")
    void hybridFailsOverToLocalAgyWhenBudgetGuardBlocksDeepSeek() {
        DeepSeekBudgetGuardClient mockBudgetGuard = mock(DeepSeekBudgetGuardClient.class);
        WorkerExecutionRouter guardedRouter = new WorkerExecutionRouter(
                mockDeepSeek,
                mockJules,
                mockLocalAgy,
                mockSettings,
                mockAccountRepo,
                mockSessionRepo,
                mockBudgetGuard
        );

        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn("HYBRID");
        when(mockSettings.effectiveValue("deepseek_api_key")).thenReturn("sk-global-deepseek-key");
        when(mockBudgetGuard.canUseDeepSeek(DeepSeekBudgetGuardClient.DEFAULT_ESTIMATED_TOKENS))
                .thenReturn(new DeepSeekBudgetGuardClient.BudgetDecision(false, "deepseek_daily_tokens_limit(4000000/4000000)"));

        AccountEntity localAgyAccount = new AccountEntity();
        localAgyAccount.setId(UUID.randomUUID());
        localAgyAccount.setName("remotecli4");
        localAgyAccount.setProvider("LOCAL_AGY");
        localAgyAccount.setStatus(AccountStatus.idle);
        localAgyAccount.setEnabled(true);

        when(mockLocalAgy.dispatch(task, localAgyAccount, "IMPLEMENTER"))
                .thenReturn(WorkerDispatchResult.ok(UUID.randomUUID(), "agy-budget-failover", WorkerEngineType.LOCAL_AGY, null));

        WorkerDispatchResult result = guardedRouter.dispatch(task, localAgyAccount, "IMPLEMENTER");

        assertTrue(result.success());
        assertEquals(WorkerEngineType.LOCAL_AGY, result.engineType());
        verify(mockBudgetGuard).canUseDeepSeek(DeepSeekBudgetGuardClient.DEFAULT_ESTIMATED_TOKENS);
        verify(mockDeepSeek, never()).dispatch(any(), any(), any());
        verify(mockLocalAgy).dispatch(task, localAgyAccount, "IMPLEMENTER");
    }

    @Test
    @DisplayName("DEEPSEEK_WORKTREE returns DEEPSEEK_BUDGET_GUARD_BLOCKED without dispatching when budget guard denies")
    void deepseekWorktreeReturnsBlockedWhenBudgetGuardDenies() {
        DeepSeekBudgetGuardClient mockBudgetGuard = mock(DeepSeekBudgetGuardClient.class);
        WorkerExecutionRouter guardedRouter = new WorkerExecutionRouter(
                mockDeepSeek,
                mockJules,
                mockLocalAgy,
                mockSettings,
                mockAccountRepo,
                mockSessionRepo,
                mockBudgetGuard
        );

        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn("DEEPSEEK_WORKTREE");
        when(mockBudgetGuard.canUseDeepSeek(DeepSeekBudgetGuardClient.DEFAULT_ESTIMATED_TOKENS))
                .thenReturn(new DeepSeekBudgetGuardClient.BudgetDecision(false, "deepseek_daily_tokens_limit(4000000/4000000)"));

        WorkerDispatchResult result = guardedRouter.dispatch(task, null, "IMPLEMENTER");

        assertFalse(result.success());
        assertEquals(WorkerEngineType.DEEPSEEK_WORKTREE, result.engineType());
        assertTrue(result.errorMessage().startsWith("DEEPSEEK_BUDGET_GUARD_BLOCKED:"));
        assertTrue(result.errorMessage().contains("deepseek_daily_tokens_limit(4000000/4000000)"));
        verify(mockBudgetGuard).canUseDeepSeek(DeepSeekBudgetGuardClient.DEFAULT_ESTIMATED_TOKENS);
        verify(mockDeepSeek, never()).dispatch(any(), any(), any());
    }

    @Test
    @DisplayName("HYBRID notifies budget guard markExhausted on DeepSeekQuotaExhaustedException before LOCAL_AGY failover")
    void hybridMarksBudgetGuardExhaustedOnDeepSeekQuotaError() {
        DeepSeekBudgetGuardClient mockBudgetGuard = mock(DeepSeekBudgetGuardClient.class);
        WorkerExecutionRouter guardedRouter = new WorkerExecutionRouter(
                mockDeepSeek,
                mockJules,
                mockLocalAgy,
                mockSettings,
                mockAccountRepo,
                mockSessionRepo,
                mockBudgetGuard
        );

        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn("HYBRID");
        when(mockSettings.effectiveValue("deepseek_api_key")).thenReturn("sk-global-deepseek-key");
        when(mockBudgetGuard.canUseDeepSeek(DeepSeekBudgetGuardClient.DEFAULT_ESTIMATED_TOKENS))
                .thenReturn(new DeepSeekBudgetGuardClient.BudgetDecision(true, "ok"));
        when(mockDeepSeek.dispatch(eq(task), any(), eq("IMPLEMENTER")))
                .thenThrow(new DeepSeekQuotaExhaustedException("Insufficient Balance", 402));

        AccountEntity localAgyAccount = new AccountEntity();
        localAgyAccount.setName("remotecli3");
        localAgyAccount.setProvider("LOCAL_AGY");
        localAgyAccount.setStatus(AccountStatus.idle);
        localAgyAccount.setEnabled(true);

        when(mockLocalAgy.dispatch(task, localAgyAccount, "IMPLEMENTER"))
                .thenReturn(WorkerDispatchResult.ok(UUID.randomUUID(), "agy-fallback", WorkerEngineType.LOCAL_AGY, null));

        WorkerDispatchResult result = guardedRouter.dispatch(task, localAgyAccount, "IMPLEMENTER");

        assertTrue(result.success());
        verify(mockBudgetGuard).markExhausted(contains("HTTP 402"));
        verify(mockLocalAgy).dispatch(task, localAgyAccount, "IMPLEMENTER");
    }

    @Test
    @DisplayName("HYBRID failover DeepSeek -> LOCAL_AGY preserves existingSessionId across both engines")
    void hybridFailoverPreservesExistingSessionIdAcrossBothEngines() {
        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn("HYBRID");
        when(mockSettings.effectiveValue("deepseek_api_key")).thenReturn("sk-global-deepseek-key");

        UUID canonicalSessionId = UUID.randomUUID();
        AccountEntity localAgyAccount = new AccountEntity();
        localAgyAccount.setId(UUID.randomUUID());
        localAgyAccount.setName("remotecli3");
        localAgyAccount.setProvider("LOCAL_AGY");
        localAgyAccount.setStatus(AccountStatus.idle);
        localAgyAccount.setEnabled(true);

        when(mockDeepSeek.dispatch(eq(task), any(), eq("IMPLEMENTER"), eq(canonicalSessionId)))
                .thenThrow(new DeepSeekQuotaExhaustedException("HTTP 402 Insufficient Balance", 402));
        when(mockLocalAgy.dispatch(task, localAgyAccount, "IMPLEMENTER", canonicalSessionId))
                .thenReturn(WorkerDispatchResult.completed(
                        canonicalSessionId,
                        "local-agy-reused",
                        WorkerEngineType.LOCAL_AGY,
                        "https://github.com/owner/repo/pull/41"));

        WorkerDispatchResult result = router.dispatch(task, localAgyAccount, "IMPLEMENTER", canonicalSessionId);

        assertTrue(result.success());
        assertEquals(canonicalSessionId, result.sessionId());
        assertEquals(WorkerEngineType.LOCAL_AGY, result.engineType());
        verify(mockDeepSeek).dispatch(eq(task), any(), eq("IMPLEMENTER"), eq(canonicalSessionId));
        verify(mockLocalAgy).dispatch(task, localAgyAccount, "IMPLEMENTER", canonicalSessionId);
        verify(mockDeepSeek, never()).dispatch(any(), any(), any());
        verify(mockLocalAgy, never()).dispatch(any(), any(), any());
    }

    @Test
    @DisplayName("WO #52 (D001/D013): unset worker_engine_mode defaults to LOCAL_AGY and routes directly to LocalAgy without DeepSeek")
    void unsetWorkerEngineModeDefaultsToLocalAgy() {
        when(mockSettings.effectiveValue("worker_engine_mode")).thenReturn(null);

        AccountEntity localAgyAccount = new AccountEntity();
        localAgyAccount.setId(UUID.randomUUID());
        localAgyAccount.setName("remotecli3");
        localAgyAccount.setProvider("LOCAL_AGY");
        localAgyAccount.setStatus(AccountStatus.idle);
        localAgyAccount.setEnabled(true);

        when(mockLocalAgy.dispatch(task, localAgyAccount, "IMPLEMENTER"))
                .thenReturn(WorkerDispatchResult.ok(UUID.randomUUID(), "local-agy-default", WorkerEngineType.LOCAL_AGY, null));

        assertEquals(WorkerEngineType.LOCAL_AGY, router.resolveEngineMode());

        WorkerDispatchResult result = router.dispatch(task, localAgyAccount, "IMPLEMENTER");
        assertTrue(result.success());
        assertEquals(WorkerEngineType.LOCAL_AGY, result.engineType());
        verify(mockLocalAgy).dispatch(task, localAgyAccount, "IMPLEMENTER");
        verifyNoInteractions(mockDeepSeek);
        verifyNoInteractions(mockJules);
    }
}
