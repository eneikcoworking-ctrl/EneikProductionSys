package com.eneik.production.services.quality;

import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.services.github.GitHubPullRequestService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MainHealthCircuitBreakerTest {

    private static class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant initial) {
            this.now = initial;
        }

        void advanceSeconds(long seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private ProjectEntity project() {
        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setName("eneik-factory-v2");
        return project;
    }

    @Test
    void returnsBrokenAndCachesWithinTtlWhenMainChecksFail() {
        GitHubPullRequestService gitHub = mock(GitHubPullRequestService.class);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        MainHealthCircuitBreaker breaker = new MainHealthCircuitBreaker(gitHub, clock);
        ProjectEntity project = project();

        when(gitHub.branchChecks(project, "main")).thenReturn(
                new GitHubPullRequestService.PullRequestChecks(
                        true, false, "failure", "CI / build=failure, CI / test=failure"));

        assertTrue(breaker.isMainBroken(project));
        assertEquals(Set.of("ci / build=failure", "ci / test=failure"), breaker.baseFailureSignatures(project));
        verify(gitHub, times(1)).branchChecks(project, "main");

        clock.advanceSeconds(60);
        assertTrue(breaker.isMainBroken(project));
        verify(gitHub, times(1)).branchChecks(project, "main");

        clock.advanceSeconds(61);
        when(gitHub.branchChecks(project, "main")).thenReturn(
                new GitHubPullRequestService.PullRequestChecks(
                        true, true, "success", "All GitHub check-runs completed successfully"));
        assertFalse(breaker.isMainBroken(project));
        verify(gitHub, times(2)).branchChecks(project, "main");
    }

    @Test
    void failsOpenWhenGitHubApiIsUnavailableOrThrows() {
        GitHubPullRequestService gitHub = mock(GitHubPullRequestService.class);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        MainHealthCircuitBreaker breaker = new MainHealthCircuitBreaker(gitHub, clock);
        ProjectEntity project = project();

        when(gitHub.branchChecks(project, "main")).thenReturn(
                new GitHubPullRequestService.PullRequestChecks(false, false, "unavailable", "GitHub timeout"));
        assertFalse(breaker.isMainBroken(project));

        clock.advanceSeconds(121);
        when(gitHub.branchChecks(project, "main")).thenThrow(new RuntimeException("network unreachable"));
        assertFalse(breaker.isMainBroken(project));
    }

    @Test
    void distinguishesInheritedFailuresFromPrIntroducedFailures() {
        GitHubPullRequestService gitHub = mock(GitHubPullRequestService.class);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        MainHealthCircuitBreaker breaker = new MainHealthCircuitBreaker(gitHub, clock);
        ProjectEntity project = project();

        when(gitHub.branchChecks(project, "main")).thenReturn(
                new GitHubPullRequestService.PullRequestChecks(
                        true, false, "failure", "MeasurementStorageMigrationTest=failure"));

        var inheritedOnly = new GitHubPullRequestService.PullRequestChecks(
                true, false, "failure", "MeasurementStorageMigrationTest=failure");
        assertTrue(breaker.isInheritedFailure(project, inheritedOnly));

        var ownFailure = new GitHubPullRequestService.PullRequestChecks(
                true, false, "failure", "MeasurementStorageMigrationTest=failure, NewRegressionTest=failure");
        assertFalse(breaker.isInheritedFailure(project, ownFailure));

        var unrelatedFailure = new GitHubPullRequestService.PullRequestChecks(
                true, false, "failure", "OtherTest=failure");
        assertFalse(breaker.isInheritedFailure(project, unrelatedFailure));
    }
}
