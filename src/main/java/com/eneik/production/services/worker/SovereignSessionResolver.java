package com.eneik.production.services.worker;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.repositories.JulesSessionRepository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Single source of truth for resolving, resetting, or creating a canonical sovereign worker
 * session and extracting its worktree token without task-level lookup heuristics.
 */
public final class SovereignSessionResolver {

    private static final List<String> KNOWN_EXTERNAL_ID_PREFIXES = List.of(
            "local-agy-",
            "deepseek-wt-",
            "deepseek-",
            "sovereign-"
    );

    private SovereignSessionResolver() {
    }

    public record ResolvedSession(JulesSessionEntity session, UUID worktreeToken) {
    }

    public static UUID extractWorktreeToken(String externalSessionId) {
        if (externalSessionId != null) {
            for (String prefix : KNOWN_EXTERNAL_ID_PREFIXES) {
                if (externalSessionId.startsWith(prefix)) {
                    try {
                        return UUID.fromString(externalSessionId.substring(prefix.length()));
                    } catch (IllegalArgumentException ignored) {
                        return UUID.randomUUID();
                    }
                }
            }
        }
        return UUID.randomUUID();
    }

    public static ResolvedSession resolveOrCreateSession(
            JulesSessionRepository sessionRepository,
            UUID taskId,
            AccountEntity account,
            UUID existingSessionId,
            String workerEngine,
            String externalIdPrefix
    ) {
        if (existingSessionId != null) {
            JulesSessionEntity existing = sessionRepository.findById(existingSessionId).orElse(null);
            if (existing != null) {
                UUID worktreeToken = extractWorktreeToken(existing.getExternalSessionId());
                Instant now = Instant.now();
                existing.setWorkerEngine(workerEngine);
                existing.setExternalSessionId(externalIdPrefix + worktreeToken);
                if (account != null) {
                    existing.setAccountId(account.getId());
                }
                existing.setStatus("running");
                existing.setBelnapStatus(BelnapStatus.NEITHER.name());
                existing.setClosureReason(null);
                existing.setClosedAt(null);
                existing.setWorktreePath(null);
                existing.setUpdatedAt(now);
                existing.setLastProgressAt(now);
                JulesSessionEntity saved = sessionRepository.save(existing);
                return new ResolvedSession(saved != null ? saved : existing, worktreeToken);
            }
        }

        UUID worktreeToken = UUID.randomUUID();
        Instant now = Instant.now();
        JulesSessionEntity session = new JulesSessionEntity();
        session.setTaskId(taskId);
        if (account != null) {
            session.setAccountId(account.getId());
        }
        session.setWorkerEngine(workerEngine);
        session.setExternalSessionId(externalIdPrefix + worktreeToken);
        session.setStatus("queued");
        session.setBelnapStatus(BelnapStatus.NEITHER.name());
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        session.setLastProgressAt(now);
        JulesSessionEntity saved = sessionRepository.save(session);
        return new ResolvedSession(saved != null ? saved : session, worktreeToken);
    }
}
