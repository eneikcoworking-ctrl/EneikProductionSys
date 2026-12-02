package com.eneik.production.services.github;

import com.eneik.production.config.GithubConfig;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.ProjectStatus;
import com.eneik.production.services.settings.SystemSettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class GitHubPullRequestServiceTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void checkRunsRequireAtLeastOneCompletedGreenCheck() throws Exception {
        GitHubPullRequestService.PullRequestChecks result = GitHubPullRequestService.evaluateCheckRuns(
                objectMapper.readTree("[]"));

        assertFalse(result.successful());
        assertEquals("pending", result.status());
    }

    @Test
    void checkRunsFailClosedWhenAnyCheckIsRed() throws Exception {
        JsonNode checks = objectMapper.readTree("""
                [
                  {"name":"quality","status":"completed","conclusion":"failure"},
                  {"name":"lint","status":"completed","conclusion":"success"}
                ]
                """);

        GitHubPullRequestService.PullRequestChecks result = GitHubPullRequestService.evaluateCheckRuns(checks);

        assertFalse(result.successful());
        assertEquals("failure", result.status());
        assertTrue(result.detail().contains("quality=failure"));
    }

    @Test
    void checkRunsStayPendingUntilEveryCheckCompletes() throws Exception {
        JsonNode checks = objectMapper.readTree("""
                [
                  {"name":"quality","status":"in_progress","conclusion":""},
                  {"name":"lint","status":"completed","conclusion":"success"}
                ]
                """);

        GitHubPullRequestService.PullRequestChecks result = GitHubPullRequestService.evaluateCheckRuns(checks);

        assertFalse(result.successful());
        assertEquals("pending", result.status());
    }

    @Test
    void checkRunsAcceptSuccessNeutralAndSkippedConclusions() throws Exception {
        JsonNode checks = objectMapper.readTree("""
                [
                  {"name":"quality","status":"completed","conclusion":"success"},
                  {"name":"advisory","status":"completed","conclusion":"neutral"},
                  {"name":"optional","status":"completed","conclusion":"skipped"}
                ]
                """);

        GitHubPullRequestService.PullRequestChecks result = GitHubPullRequestService.evaluateCheckRuns(checks);

        assertTrue(result.successful());
        assertEquals("success", result.status());
    }

    @Test
    void pullRequestOwnershipRequiresExactSessionTokenInBranch() {
        GitHubPullRequestService.GitHubPullRequest pullRequest = new GitHubPullRequestService.GitHubPullRequest(
                "https://github.com/org/repo/pull/21",
                21,
                "Implement schema",
                "jules/sessions-12568286363758467645-schema",
                "jules",
                false,
                "main",
                false,
                java.time.Instant.now());

        assertTrue(GitHubPullRequestService.matchesSessionToken(
                pullRequest, "sessions/12568286363758467645"));
        assertFalse(GitHubPullRequestService.matchesSessionToken(
                pullRequest, "sessions/10145587924572151150"));
        assertFalse(GitHubPullRequestService.matchesSessionToken(pullRequest, "skipped"));
    }

    /**
     * Regression coverage for the 2026-08-04 incident (test-forty-first task 1fbb3086): findOpenPullRequestBySession
     * used to fall back to matching ANY open PR whose branch/title merely looked like a compiler/task-plan
     * pattern once the exact-token match failed - it silently attributed an unrelated compiler session's PR
     * to a completely different, long-dead session with no PR of its own. That fallback is now removed
     * entirely; a session with no exact token match in any open PR's branch must get back empty, even when
     * an unrelated compiler-pattern PR exists in the same project.
     */
    @Test
    void findOpenPullRequestBySessionNeverFallsBackToAnUnrelatedCompilerPatternPr() {
        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        GitHubPullRequestService service = org.mockito.Mockito.spy(new GitHubPullRequestService(
                mock(GithubConfig.class), settingsService, objectMapper, mock(GitHubApiBudgetService.class)));

        GitHubPullRequestService.GitHubPullRequest unrelatedCompilerPr = new GitHubPullRequestService.GitHubPullRequest(
                "https://github.com/org/repo/pull/52",
                52,
                "Compile 1 Wishlist",
                "task-plan-500b9d0c-9092139308873395481",
                "jules",
                false,
                "main",
                false,
                java.time.Instant.now());
        GitHubPullRequestService.PullRequestSnapshot snapshot = new GitHubPullRequestService.PullRequestSnapshot(
                true, "org", "repo", java.util.List.of(unrelatedCompilerPr), java.util.List.of(), null);

        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setStatus(ProjectStatus.active);
        org.mockito.Mockito.doReturn(snapshot).when(service).pullRequestSnapshot(project);

        var result = service.findOpenPullRequestBySession(project, "sessions/8898497391970975137");

        assertTrue(result.isEmpty());
    }

    // --- GitHub budget guard (2026-07-31): single choke point for every project-aware caller -------------

    @Test
    void pullRequestSnapshotIsUnavailableForANonActiveProjectWithoutTouchingSettings() {
        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        GitHubPullRequestService service = new GitHubPullRequestService(
                mock(GithubConfig.class), settingsService, objectMapper, mock(GitHubApiBudgetService.class));
        ProjectEntity frozenProject = new ProjectEntity();
        frozenProject.setId(UUID.randomUUID());
        frozenProject.setStatus(ProjectStatus.frozen);

        GitHubPullRequestService.PullRequestSnapshot snapshot = service.pullRequestSnapshot(frozenProject);

        assertFalse(snapshot.available());
        verifyNoInteractions(settingsService);
    }

    @Test
    void fetchOpenPullRequestsReturnsEmptyForANonActiveProject() {
        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        GitHubPullRequestService service = new GitHubPullRequestService(
                mock(GithubConfig.class), settingsService, objectMapper, mock(GitHubApiBudgetService.class));
        ProjectEntity acceptedProject = new ProjectEntity();
        acceptedProject.setId(UUID.randomUUID());
        acceptedProject.setStatus(ProjectStatus.accepted);

        assertTrue(service.fetchOpenPullRequests(acceptedProject).isEmpty());
        verifyNoInteractions(settingsService);
    }

    @Test
    void parseDirectoryFileNamesExtractsOnlyFiles() throws Exception {
        JsonNode entries = objectMapper.readTree("""
                [
                  {"name":"feature-a.openapi.yaml","type":"file"},
                  {"name":"subfolder","type":"dir"},
                  {"name":"feature-b.openapi.yaml","type":"file"}
                ]
                """);
        java.util.Set<String> files = GitHubPullRequestService.parseDirectoryFileNames(entries);
        assertEquals(java.util.Set.of("feature-a.openapi.yaml", "feature-b.openapi.yaml"), files);
    }

    @Test
    void parseDirectoryFileNamesReturnsEmptyForNullOrNonArray() {
        assertTrue(GitHubPullRequestService.parseDirectoryFileNames(null).isEmpty());
        assertTrue(GitHubPullRequestService.parseDirectoryFileNames(objectMapper.createObjectNode()).isEmpty());
    }

    @Test
    void missingClassifierCausesWriteSitesToFailClosedImmediately() {
        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        GitHubPullRequestService service = new GitHubPullRequestService(
                mock(GithubConfig.class), settingsService, objectMapper, mock(GitHubApiBudgetService.class),
                (com.eneik.production.services.CodeChangeClassifier) null);

        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setStatus(ProjectStatus.active);

        // All 4 writing sites must return false without ever touching settings or network
        assertFalse(service.commitFile(project, "src/App.java", "test".getBytes(), "msg"));
        assertFalse(service.upsertFile(project, "src/App.java", "test".getBytes(), "msg"));
        assertFalse(service.resolveFileConflictWithMain(project, "feature", "src/App.java"));
        assertFalse(service.resolveProductCodeConflictWithMain(project, "feature", "src/App.java"));

        verifyNoInteractions(settingsService);
    }

    @Test
    void presentClassifierEnablesGuardAndReachesNextValidationStage() {
        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        com.eneik.production.services.CodeChangeClassifier classifier =
                mock(com.eneik.production.services.CodeChangeClassifier.class);
        GitHubPullRequestService service = new GitHubPullRequestService(
                mock(GithubConfig.class), settingsService, objectMapper, mock(GitHubApiBudgetService.class), classifier);

        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setStatus(ProjectStatus.active);

        org.mockito.Mockito.when(classifier.isFactoryRecordFile("src/App.java")).thenReturn(false);
        org.mockito.Mockito.when(classifier.isFactoryRecordFile(".eneik/task-plan.json")).thenReturn(true);

        // Factory record is refused by classifier guard without touching settings
        assertFalse(service.commitFile(project, ".eneik/task-plan.json", "{}".getBytes(), "msg"));
        verifyNoInteractions(settingsService);

        // Non-factory file passes classifier guard and proceeds to settings check
        org.mockito.Mockito.when(settingsService.effectiveBoolean("github_enabled")).thenReturn(false);
        assertFalse(service.commitFile(project, "src/App.java", "content".getBytes(), "msg"));
        org.mockito.Mockito.verify(settingsService).effectiveBoolean("github_enabled");
    }

    @Test
    void buildFlywayCollisionBriefDetectsDuplicateVersionsTablesAndTestReferences() {
        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        GitHubPullRequestService service = org.mockito.Mockito.spy(new GitHubPullRequestService(
                mock(GithubConfig.class), settingsService, objectMapper, mock(GitHubApiBudgetService.class)));

        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setStatus(ProjectStatus.active);

        org.mockito.Mockito.doReturn(java.util.Optional.of(java.util.Set.of(
                "V1__init.sql",
                "V20261129223435304__dispatch.sql",
                "V20261129223435304__ab_run.sql"
        ))).when(service).listDirectoryFiles(project, "main", "src/main/resources/db/migration");

        org.mockito.Mockito.doReturn(java.util.List.of(
                "src/test/java/com/eneik/SchemaContractTest.java",
                "src/test/java/com/eneik/OtherTest.java"
        )).when(service).listFilePaths(project, "main", "src/test/");

        org.mockito.Mockito.doReturn(java.util.Optional.of(
                "CREATE TABLE IF NOT EXISTS dispatch_attempt (id UUID PRIMARY KEY);"))
                .when(service).fetchFileContent(project, "main", "src/main/resources/db/migration/V20261129223435304__dispatch.sql");
        org.mockito.Mockito.doReturn(java.util.Optional.of(
                "CREATE TABLE public.ab_run (id UUID PRIMARY KEY);"))
                .when(service).fetchFileContent(project, "main", "src/main/resources/db/migration/V20261129223435304__ab_run.sql");
        org.mockito.Mockito.doReturn(java.util.Optional.of(
                "assertTrue(files.contains(\"V20261129223435304__dispatch.sql\"));"))
                .when(service).fetchFileContent(project, "main", "src/test/java/com/eneik/SchemaContractTest.java");
        org.mockito.Mockito.doReturn(java.util.Optional.of("class OtherTest {}"))
                .when(service).fetchFileContent(project, "main", "src/test/java/com/eneik/OtherTest.java");

        java.util.Optional<GitHubPullRequestService.FlywayCollisionBrief> briefOpt =
                service.buildFlywayCollisionBrief(project, "main");
        assertTrue(briefOpt.isPresent());
        GitHubPullRequestService.FlywayCollisionBrief brief = briefOpt.get();
        assertTrue(brief.hasCollisions());
        assertEquals(1, brief.groups().size());
        GitHubPullRequestService.FlywayCollisionGroup group = brief.groups().get(0);
        assertEquals("V20261129223435304", group.versionPrefix());
        assertEquals(2, group.files().size());

        String formatted = brief.formatBrief();
        assertTrue(formatted.contains("V20261129223435304__ab_run.sql"));
        assertTrue(formatted.contains("V20261129223435304__dispatch.sql"));
        assertTrue(formatted.contains("dispatch_attempt"));
        assertTrue(formatted.contains("ab_run"));
        assertTrue(formatted.contains("src/test/java/com/eneik/SchemaContractTest.java"));
        assertTrue(formatted.contains("STRICTLY FORBIDDEN"));
    }

    @Test
    void buildFlywayCollisionBriefReturnsEmptyWhenNoDuplicateVersionsExist() {
        SystemSettingsService settingsService = mock(SystemSettingsService.class);
        GitHubPullRequestService service = org.mockito.Mockito.spy(new GitHubPullRequestService(
                mock(GithubConfig.class), settingsService, objectMapper, mock(GitHubApiBudgetService.class)));

        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setStatus(ProjectStatus.active);

        org.mockito.Mockito.doReturn(java.util.Optional.of(java.util.Set.of(
                "V1__init.sql",
                "V2__users.sql"
        ))).when(service).listDirectoryFiles(project, "main", "src/main/resources/db/migration");

        assertTrue(service.buildFlywayCollisionBrief(project, "main").isEmpty());
    }
}
