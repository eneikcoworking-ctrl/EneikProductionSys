package com.eneik.production.services.worker;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.repositories.JulesSessionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Popperian falsification tests for {@link SovereignSessionResolver}:
 * verifies in-place canonical session reset, absence of findByTaskId heuristics,
 * and safe worktree token extraction.
 */
class SovereignSessionResolverTest {

    @Test
    @DisplayName("existingSessionId != null reuses and resets session in-place while preserving worktreeToken")
    void existingSessionIdReusesAndResetsInPlacePreservingWorktreeToken() {
        JulesSessionRepository sessionRepository = mock(JulesSessionRepository.class);
        UUID sessionId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID token = UUID.randomUUID();
        AccountEntity account = new AccountEntity();
        account.setId(UUID.randomUUID());

        JulesSessionEntity existing = new JulesSessionEntity();
        existing.setId(sessionId);
        existing.setTaskId(taskId);
        existing.setWorkerEngine("DEEPSEEK_WORKTREE");
        existing.setExternalSessionId("deepseek-wt-" + token);
        existing.setStatus("failed");
        existing.setBelnapStatus(BelnapStatus.FALSE.name());
        existing.setClosureReason("Previous quota failure");
        existing.setClosedAt(Instant.now().minusSeconds(60));
        existing.setWorktreePath("/tmp/stale-worktree");

        when(sessionRepository.findById(sessionId)).thenReturn(Optional.of(existing));
        when(sessionRepository.save(any(JulesSessionEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        SovereignSessionResolver.ResolvedSession resolved = SovereignSessionResolver.resolveOrCreateSession(
                sessionRepository, taskId, account, sessionId, "LOCAL_AGY", "local-agy-");

        assertNotNull(resolved);
        assertSame(existing, resolved.session());
        assertEquals(token, resolved.worktreeToken());
        assertEquals("LOCAL_AGY", resolved.session().getWorkerEngine());
        assertEquals("local-agy-" + token, resolved.session().getExternalSessionId());
        assertEquals(account.getId(), resolved.session().getAccountId());
        assertEquals("running", resolved.session().getStatus());
        assertEquals(BelnapStatus.NEITHER.name(), resolved.session().getBelnapStatus());
        assertNull(resolved.session().getClosureReason());
        assertNull(resolved.session().getClosedAt());
        assertNull(resolved.session().getWorktreePath());
        assertNotNull(resolved.session().getUpdatedAt());
        assertNotNull(resolved.session().getLastProgressAt());
        verify(sessionRepository).findById(sessionId);
        verify(sessionRepository, never()).findByTaskId(any());
        verify(sessionRepository).save(existing);
    }

    @Test
    @DisplayName("existingSessionId == null creates a new clean session without calling findByTaskId")
    void nullExistingSessionIdCreatesFreshSessionWithoutFindByTaskId() {
        JulesSessionRepository sessionRepository = mock(JulesSessionRepository.class);
        UUID taskId = UUID.randomUUID();
        AccountEntity account = new AccountEntity();
        account.setId(UUID.randomUUID());

        when(sessionRepository.save(any(JulesSessionEntity.class))).thenAnswer(inv -> {
            JulesSessionEntity s = inv.getArgument(0);
            s.setId(UUID.randomUUID());
            return s;
        });

        SovereignSessionResolver.ResolvedSession resolved = SovereignSessionResolver.resolveOrCreateSession(
                sessionRepository, taskId, account, null, "DEEPSEEK_WORKTREE", "deepseek-");

        assertNotNull(resolved);
        assertNotNull(resolved.session());
        assertNotNull(resolved.worktreeToken());
        assertEquals(taskId, resolved.session().getTaskId());
        assertEquals(account.getId(), resolved.session().getAccountId());
        assertEquals("DEEPSEEK_WORKTREE", resolved.session().getWorkerEngine());
        assertEquals("deepseek-" + resolved.worktreeToken(), resolved.session().getExternalSessionId());
        assertEquals("queued", resolved.session().getStatus());
        assertEquals(BelnapStatus.NEITHER.name(), resolved.session().getBelnapStatus());
        assertNotNull(resolved.session().getCreatedAt());
        assertNotNull(resolved.session().getUpdatedAt());
        assertNotNull(resolved.session().getLastProgressAt());
        verify(sessionRepository, never()).findById(any());
        verify(sessionRepository, never()).findByTaskId(any());
        verify(sessionRepository).save(any(JulesSessionEntity.class));
    }

    @Test
    @DisplayName("missing existingSessionId falls back to fresh session without calling findByTaskId")
    void missingExistingSessionIdCreatesFreshSessionWithoutFindByTaskId() {
        JulesSessionRepository sessionRepository = mock(JulesSessionRepository.class);
        UUID taskId = UUID.randomUUID();
        UUID missingSessionId = UUID.randomUUID();

        when(sessionRepository.findById(missingSessionId)).thenReturn(Optional.empty());
        when(sessionRepository.save(any(JulesSessionEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        SovereignSessionResolver.ResolvedSession resolved = SovereignSessionResolver.resolveOrCreateSession(
                sessionRepository, taskId, null, missingSessionId, "LOCAL_AGY", "local-agy-");

        assertNotNull(resolved);
        assertEquals(taskId, resolved.session().getTaskId());
        assertEquals("queued", resolved.session().getStatus());
        assertEquals("local-agy-" + resolved.worktreeToken(), resolved.session().getExternalSessionId());
        verify(sessionRepository).findById(missingSessionId);
        verify(sessionRepository, never()).findByTaskId(any());
    }

    @Test
    @DisplayName("extractWorktreeToken parses valid UUID tokens and safely generates UUID on invalid input")
    void extractWorktreeTokenParsesValidAndHandlesInvalid() {
        UUID token = UUID.randomUUID();

        assertEquals(token, SovereignSessionResolver.extractWorktreeToken("local-agy-" + token));
        assertEquals(token, SovereignSessionResolver.extractWorktreeToken("deepseek-wt-" + token));
        assertEquals(token, SovereignSessionResolver.extractWorktreeToken("deepseek-" + token));
        assertEquals(token, SovereignSessionResolver.extractWorktreeToken("sovereign-" + token));

        UUID fromMalformed = SovereignSessionResolver.extractWorktreeToken("local-agy-not-a-uuid");
        UUID fromUnknownPrefix = SovereignSessionResolver.extractWorktreeToken("other-" + token);
        UUID fromNull = SovereignSessionResolver.extractWorktreeToken(null);

        assertNotNull(fromMalformed);
        assertNotNull(fromUnknownPrefix);
        assertNotEquals(token, fromUnknownPrefix);
        assertNotNull(fromNull);
    }
}
