package com.eneik.production.services.quality;

import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.services.github.GitHubPullRequestService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Circuit breaker tracking the health of a project's main branch CI.
 * Distinguishes inherited base-branch failures from PR-introduced failures,
 * prevents duplicate recovery task storms while main is red, and fails open
 * when GitHub check telemetry is unavailable.
 */
@Service
public class MainHealthCircuitBreaker {
    private static final Logger log = LoggerFactory.getLogger(MainHealthCircuitBreaker.class);
    static final Duration CACHE_TTL = Duration.ofSeconds(120);

    private final GitHubPullRequestService gitHubPullRequestService;
    private final Clock clock;
    private final ConcurrentHashMap<String, CachedMainHealth> cache = new ConcurrentHashMap<>();

    private record CachedMainHealth(boolean broken, Set<String> failureSignatures, Instant checkedAt) {}

    @Autowired
    public MainHealthCircuitBreaker(GitHubPullRequestService gitHubPullRequestService) {
        this(gitHubPullRequestService, Clock.systemUTC());
    }

    MainHealthCircuitBreaker(GitHubPullRequestService gitHubPullRequestService, Clock clock) {
        this.gitHubPullRequestService = gitHubPullRequestService;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public boolean isMainBroken(ProjectEntity project) {
        if (project == null || gitHubPullRequestService == null) {
            return false;
        }
        return getOrRefresh(project).broken();
    }

    public Set<String> baseFailureSignatures(ProjectEntity project) {
        if (project == null || gitHubPullRequestService == null) {
            return Set.of();
        }
        return getOrRefresh(project).failureSignatures();
    }

    public boolean isInheritedFailure(ProjectEntity project, GitHubPullRequestService.PullRequestChecks prChecks) {
        if (project == null || prChecks == null || !prChecks.available() || prChecks.successful()) {
            return false;
        }
        if (!"failure".equalsIgnoreCase(prChecks.status())) {
            return false;
        }
        CachedMainHealth health = getOrRefresh(project);
        if (!health.broken() || health.failureSignatures().isEmpty()) {
            return false;
        }
        Set<String> prFailures = parseFailureSignatures(prChecks.detail());
        if (prFailures.isEmpty()) {
            return false;
        }
        return health.failureSignatures().containsAll(prFailures);
    }

    public void invalidate(ProjectEntity project) {
        if (project != null) {
            cache.remove(projectKey(project));
        }
    }

    private CachedMainHealth getOrRefresh(ProjectEntity project) {
        String key = projectKey(project);
        Instant now = clock.instant();
        CachedMainHealth cached = cache.get(key);
        if (cached != null && Duration.between(cached.checkedAt(), now).compareTo(CACHE_TTL) < 0) {
            return cached;
        }
        CachedMainHealth fresh = fetchMainHealth(project, now);
        cache.put(key, fresh);
        return fresh;
    }

    private CachedMainHealth fetchMainHealth(ProjectEntity project, Instant now) {
        try {
            GitHubPullRequestService.PullRequestChecks checks = gitHubPullRequestService.branchChecks(project, "main");
            if (checks == null || !checks.available()) {
                log.warn("MAIN_HEALTH_BREAKER state=fail_open project={} reason={}",
                        project.getName(), checks == null ? "null_checks" : checks.detail());
                return new CachedMainHealth(false, Set.of(), now);
            }
            if ("failure".equalsIgnoreCase(checks.status())) {
                Set<String> signatures = parseFailureSignatures(checks.detail());
                log.warn("MAIN_HEALTH_BREAKER state=broken source=failure project={} signatures={}",
                        project.getName(), signatures);
                return new CachedMainHealth(true, signatures, now);
            }
            return new CachedMainHealth(false, Set.of(), now);
        } catch (Exception e) {
            log.warn("MAIN_HEALTH_BREAKER state=fail_open project={} reason={}",
                    project.getName(), e.getMessage());
            return new CachedMainHealth(false, Set.of(), now);
        }
    }

    static Set<String> parseFailureSignatures(String detail) {
        if (detail == null || detail.isBlank()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String part : detail.split(",")) {
            String normalized = part.trim().toLowerCase(Locale.ROOT);
            if (!normalized.isEmpty()) {
                result.add(normalized);
            }
        }
        return result.isEmpty() ? Set.of() : Collections.unmodifiableSet(result);
    }

    private static String projectKey(ProjectEntity project) {
        if (project.getId() != null) {
            return project.getId().toString();
        }
        return String.valueOf(project.getName());
    }
}
