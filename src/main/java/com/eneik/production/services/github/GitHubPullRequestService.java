package com.eneik.production.services.github;

import com.eneik.production.config.GithubConfig;
import com.eneik.production.models.persistence.JulesSessionEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.ProjectStatus;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.services.settings.SystemSettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class GitHubPullRequestService {
    private static final Logger log = LoggerFactory.getLogger(GitHubPullRequestService.class);

    private final GithubConfig githubConfig;
    private final SystemSettingsService settingsService;
    private final ObjectMapper objectMapper;
    private final GitHubApiBudgetService githubApiBudgetService;
    private final HttpClient httpClient;

    // Per-tick / short-TTL snapshot cache (Task 25: Property 4 - PR list fetched at most once per tick across all consumers)
    private final java.util.Map<java.util.UUID, CachedSnapshot> projectSnapshotCache = new java.util.concurrent.ConcurrentHashMap<>();
    private java.time.Clock clock = java.time.Clock.systemUTC();

    record CachedSnapshot(PullRequestSnapshot snapshot, Instant fetchedAt) {}

    public void setClock(java.time.Clock clock) {
        this.clock = clock != null ? clock : java.time.Clock.systemUTC();
    }

    public void invalidateSnapshotCache(java.util.UUID projectId) {
        if (projectId != null) {
            projectSnapshotCache.remove(projectId);
        }
    }

    public void invalidateSnapshotCache(String owner, String repo) {
        if (owner == null || repo == null) {
            return;
        }
        projectSnapshotCache.entrySet().removeIf(entry -> {
            PullRequestSnapshot s = entry.getValue().snapshot();
            return s != null && owner.equalsIgnoreCase(s.owner()) && repo.equalsIgnoreCase(s.repo());
        });
    }

    public void clearSnapshotCache() {
        projectSnapshotCache.clear();
    }

    private Duration getSnapshotTtl() {
        if (settingsService != null) {
            try {
                String customSeconds = settingsService.effectiveValue("github_pr_snapshot_ttl_seconds");
                if (customSeconds != null && !customSeconds.isBlank()) {
                    return Duration.ofSeconds(Long.parseLong(customSeconds.trim()));
                }
            } catch (Exception ignored) {}
        }
        return Duration.ofSeconds(20);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GitHubPullRequestService(GithubConfig githubConfig,
                                    SystemSettingsService settingsService,
                                    ObjectMapper objectMapper,
                                    GitHubApiBudgetService githubApiBudgetService,
                                    com.eneik.production.services.CodeChangeClassifier codeChangeClassifier) {
        this(githubConfig, settingsService, objectMapper, githubApiBudgetService, null, codeChangeClassifier);
    }

    public GitHubPullRequestService(GithubConfig githubConfig,
                                    SystemSettingsService settingsService,
                                    ObjectMapper objectMapper,
                                    GitHubApiBudgetService githubApiBudgetService) {
        this(githubConfig, settingsService, objectMapper, githubApiBudgetService, null, null);
    }

    public GitHubPullRequestService(GithubConfig githubConfig,
                            SystemSettingsService settingsService,
                            ObjectMapper objectMapper,
                            GitHubApiBudgetService githubApiBudgetService,
                            HttpClient httpClient) {
        this(githubConfig, settingsService, objectMapper, githubApiBudgetService, httpClient, null);
    }

    public GitHubPullRequestService(GithubConfig githubConfig,
                            SystemSettingsService settingsService,
                            ObjectMapper objectMapper,
                            GitHubApiBudgetService githubApiBudgetService,
                            HttpClient httpClient,
                            com.eneik.production.services.CodeChangeClassifier codeChangeClassifier) {
        this.githubConfig = githubConfig;
        this.settingsService = settingsService;
        this.objectMapper = objectMapper;
        this.githubApiBudgetService = githubApiBudgetService;
        // Bounded connect timeout (2026-07-24/25 incident) - see JulesApiClient for the full incident note;
        // same fix applied uniformly across every outbound HTTP client in the codebase.
        this.httpClient = httpClient != null ? httpClient : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
        this.codeChangeClassifier = codeChangeClassifier;
        if (codeChangeClassifier == null) {
            log.error("CRITICAL CONFIGURATION DEFECT: CodeChangeClassifier is null in GitHubPullRequestService! "
                    + "Law 2 File Channel prohibition cannot be verified (Prescription 18: TRUTH_STATUS_TABLE / D012).");
        }
    }

    /**
     * Phase follow-up (2026-07-21, operator directive): generalizes the persistent-worker "principle of
     * charity" check (already-parseable result file = real progress) to real implementer sessions, which
     * have no single result file to check - the closest analogous ground truth is "did a new commit land
     * on this branch since our own tracking last saw progress". Confirmed live: a session can push a real,
     * complete, working commit while Jules's own external API keeps reporting RUNNING indefinitely - our
     * lastProgressAt only advances on a status transition, so genuine progress like this is otherwise
     * invisible before a force-unblock circuit breaker closes the session as "stalled".
     */
    public Optional<java.time.Instant> latestCommitTime(ProjectEntity project, String branch) {
        if (project == null || branch == null || branch.isBlank()) {
            return Optional.empty();
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return Optional.empty();
        }
        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/commits?sha=" + encode(branch) + "&per_page=1";
            HttpRequest request = baseRequest(urlPath, token).GET().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() != 200) {
                log.warn("GitHub latest-commit lookup failed for {}/{} branch={}: status={}",
                        repoRef.owner(), repoRef.repo(), branch, response.statusCode());
                return Optional.empty();
            }
            JsonNode commits = objectMapper.readTree(response.body());
            if (!commits.isArray() || commits.isEmpty()) {
                return Optional.empty();
            }
            String dateText = commits.get(0).path("commit").path("committer").path("date").asText("");
            if (dateText.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(java.time.Instant.parse(dateText));
        } catch (Exception e) {
            log.warn("Could not fetch latest commit time for branch {} in project {}: {}", branch, project.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 2026-08-04 (live incident, test-forty-first task 1fbb3086): this used to fall back to matching ANY
     * open PR whose branch/title merely looked like a compiler/task-plan pattern once the exact-token
     * match failed - added 2026-07-22 (a5c5b96) on the premise that compiler PR branches don't reliably
     * embed their own session's token. Confirmed live that premise doesn't hold: PR#52
     * ("task-plan-500b9d0c-9092139308873395481") does embed a real session token, just not the one asking
     * - the fallback silently attributed an unrelated compiler session's PR to task 1fbb3086's long-dead
     * session, which had no PR of its own, marking it falsely "done" with zero real deliverable.
     * Soundness (a match is only ever correct) and completeness (a session's real PR is eventually found)
     * are not equally costly to get wrong here: a false negative just means waiting one more poll cycle -
     * cheap, and now bounded by the sessionCompleted/Davidson-trust-window closure added the same day this
     * comment was written. A false positive silently corrupts task status, the dependency graph, and every
     * readiness metric downstream of it - there is no cheap recovery from that. Only the exact-token match
     * is sound; keeping it as the only branch is a deliberate choice, not an oversight. If a genuine case
     * ever surfaces where a session's own PR really doesn't carry its token, the correct fix is parsing
     * Jules's own "for task [id]" self-reference out of the PR body (a fact Jules states about itself,
     * same evidentiary tier as an activity's own sessionCompleted field) and matching against the
     * session's own recorded Jules task id - not guessing from keywords in someone else's branch name.
     */
    public Optional<GitHubPullRequest> findOpenPullRequestBySession(ProjectEntity project, String externalSessionId) {
        String sessionToken = sessionToken(externalSessionId);
        if (project == null) {
            return Optional.empty();
        }
        PullRequestSnapshot snapshot = pullRequestSnapshot(project);
        if (!snapshot.available()) {
            return Optional.empty();
        }

        if (sessionToken != null && !sessionToken.isBlank()) {
            for (GitHubPullRequest pr : snapshot.open()) {
                if (pr.headRef() != null && pr.headRef().contains(sessionToken)) {
                    return Optional.of(pr);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Live incident, 2026-07-25 (feature-thread closeout): a feature's last task's own PR can merge
     * directly into main and get its branch deleted (standard --delete-branch convention), leaving the
     * feature thread's own accumulation branch equally gone. `AutoMergeService.progressCloseout` kept
     * retrying `createPullRequest(thread.branchName, "main", ...)` forever, HTTP 422 "head invalid" every
     * cycle, because it had no way to tell "genuinely transient failure" from "this branch will never come
     * back, there is nothing left to close out". This lets the caller ask directly instead of inferring it
     * from a failed PR-create call.
     */
    public boolean branchExists(ProjectEntity project, String branch) {
        if (project == null || branch == null || branch.isBlank() || !settingsService.effectiveBoolean("github_enabled")) {
            return true; // unknown - default to "assume it exists" so callers don't treat a config/flag gap as evidence of deletion
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return true;
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return true;
        }
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/branches/" + encode(branch);
            HttpRequest request = baseRequest(path, token).GET().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 200) {
                return true;
            }
            if (response.statusCode() == 404) {
                return false;
            }
            // Any other status (rate limit, transient 5xx, etc.) is inconclusive - do not treat it as proof
            // of deletion, that would risk closing out a feature whose branch is actually still there.
            log.warn("GitHub branch-existence check inconclusive for {}/{} branch={}: status={} body={}",
                    repoRef.owner(), repoRef.repo(), branch, response.statusCode(), preview(response.body()));
            return true;
        } catch (Exception e) {
            log.warn("Could not check branch existence for {} in project {}: {}", branch, project.getId(), e.getMessage());
            return true;
        }
    }

    /**
     * Branch-level counterpart of findOpenPullRequestBySession (testimony-vs-evidence Phase 1, 2026-07-25):
     * a session can push real, complete work to its own branch and never open a PR for it (confirmed live
     * twice now - PR#72 and PR#77 incidents, see feedback_jules_status_not_source_of_truth memory) - neither
     * findOpenPullRequestBySession nor the PR-based evidence checks that call it can see that work, since
     * they only ever look at PRs. Same sessionToken/substring-match convention as findOpenPullRequestBySession,
     * applied to raw branch names instead of PR headRefs.
     */
    public Optional<String> findBranchBySession(ProjectEntity project, String externalSessionId) {
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String sessionToken = sessionToken(externalSessionId);
        if (sessionToken == null || sessionToken.isBlank()) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return Optional.empty();
        }
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/branches?per_page=100";
            HttpRequest request = baseRequest(path, token).GET().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() != 200) {
                log.warn("GitHub branch lookup failed for {}/{}: status={} body={}",
                        repoRef.owner(), repoRef.repo(), response.statusCode(), preview(response.body()));
                return Optional.empty();
            }
            JsonNode branches = objectMapper.readTree(response.body());
            if (!branches.isArray()) {
                return Optional.empty();
            }
            for (JsonNode branch : branches) {
                String name = branch.path("name").asText("");
                if (!name.isBlank() && name.contains(sessionToken)) {
                    return Optional.of(name);
                }
            }
            return Optional.empty();
        } catch (Exception e) {
            log.warn("Could not fetch branches for project {} while looking for session {}: {}",
                    project.getId(), externalSessionId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Closed-and-NOT-merged counterpart of findOpenPullRequestBySession (testimony-vs-evidence Phase 2,
     * 2026-07-25): a task can be left orphaned in a non-terminal status when its PR gets closed without
     * merging through a path the orchestrator never observes (e.g. an operator closing it directly on
     * GitHub - confirmed live, task ca41509f/PR#78). No new HTTP call needed - pullRequestSnapshot already
     * fetches the closed-PR list; this just searches it with the same matching convention.
     */
    public Optional<GitHubPullRequest> findClosedUnmergedPullRequestBySession(ProjectEntity project, String externalSessionId) {
        if (project == null) {
            return Optional.empty();
        }
        PullRequestSnapshot snapshot = pullRequestSnapshot(project);
        if (!snapshot.available()) {
            return Optional.empty();
        }
        for (GitHubPullRequest pr : snapshot.closed()) {
            if (!pr.merged() && matchesSessionToken(pr, externalSessionId)) {
                return Optional.of(pr);
            }
        }
        return Optional.empty();
    }

    /**
     * Merged counterpart of findClosedUnmergedPullRequestBySession (testimony-vs-evidence Phase 3,
     * 2026-07-30): a session's own locally-tracked status can miss the RUNNING -> pr_opened transition
     * entirely - that mapping only fires when a poll happens to land on Jules reporting SUCCEEDED - even
     * though the PR it opened was found, reviewed, and merged through the completely normal pipeline.
     * Without this, evidence checks only ever look for an OPEN PR, see none (because it's already merged
     * and closed), and wrongly conclude no PR was ever opened - retrying a doomed "open a new PR" call
     * against a branch already fully contained in main forever. No new HTTP call needed - pullRequestSnapshot
     * already fetches the closed-PR list, which includes merged ones; this just searches it.
     */
    public Optional<GitHubPullRequest> findMergedPullRequestBySession(ProjectEntity project, String externalSessionId) {
        if (project == null) {
            return Optional.empty();
        }
        PullRequestSnapshot snapshot = pullRequestSnapshot(project);
        if (!snapshot.available()) {
            return Optional.empty();
        }
        for (GitHubPullRequest pr : snapshot.closed()) {
            if (pr.merged() && matchesSessionToken(pr, externalSessionId)) {
                return Optional.of(pr);
            }
        }
        return Optional.empty();
    }

    public PullRequestSnapshot pullRequestSnapshot(ProjectEntity project) {
        if (project == null) {
            return PullRequestSnapshot.unavailable("", "", "Project is not selected");
        }
        // GitHub budget guard (2026-07-31): a single choke point, not one check per caller - every current
        // and future caller of this method (findOpenPullRequestBySession, findMergedPullRequestBySession,
        // findClosedUnmergedPullRequestBySession, BranchGarbageCollectorService, ...) is protected from
        // spending real GitHub calls on a project that isn't active, without needing to remember the check
        // itself. Confirmed live (2026-07-30/31): frozen/accepted projects' leftover work was consuming the
        // large majority of the shared rate-limit budget every hour.
        if (!project.isOperational()) {
            return PullRequestSnapshot.unavailable("", "", "Project is not active");
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            RepoRef repoRef = repoRef(project);
            return PullRequestSnapshot.unavailable(repoRef.owner(), repoRef.repo(), "GitHub integration is disabled");
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            RepoRef repoRef = repoRef(project);
            return PullRequestSnapshot.unavailable(repoRef.owner(), repoRef.repo(), "GitHub token is missing");
        }

        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return PullRequestSnapshot.unavailable(repoRef.owner(), repoRef.repo(), "Repository owner/name is missing");
        }

        // Task 25: Property 4 - pull request list is fetched at most once per tick across all consumers
        CachedSnapshot cached = projectSnapshotCache.get(project.getId());
        Instant now = clock.instant();
        if (cached != null && Duration.between(cached.fetchedAt(), now).compareTo(getSnapshotTtl()) < 0) {
            return cached.snapshot();
        }

        try {
            PullRequestSnapshot snapshot = new PullRequestSnapshot(
                    true,
                    repoRef.owner(),
                    repoRef.repo(),
                    fetchPullRequests(repoRef, "open", token),
                    fetchPullRequests(repoRef, "closed", token),
                    ""
            );
            projectSnapshotCache.put(project.getId(), new CachedSnapshot(snapshot, now));
            return snapshot;
        } catch (Exception e) {
            log.warn("Could not build GitHub PR snapshot for {}/{}: {}", repoRef.owner(), repoRef.repo(), e.getMessage());
            return PullRequestSnapshot.unavailable(repoRef.owner(), repoRef.repo(), e.getMessage());
        }
    }

    public PullRequestCloseReport closeOpenPullRequests(ProjectEntity project, String reason) {
        if (project == null) {
            return PullRequestCloseReport.unavailable("", "", "Project is not selected");
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            RepoRef repoRef = repoRef(project);
            return PullRequestCloseReport.unavailable(repoRef.owner(), repoRef.repo(), "GitHub integration is disabled");
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            RepoRef repoRef = repoRef(project);
            return PullRequestCloseReport.unavailable(repoRef.owner(), repoRef.repo(), "GitHub token is missing");
        }

        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return PullRequestCloseReport.unavailable(repoRef.owner(), repoRef.repo(), "Repository owner/name is missing");
        }

        invalidateSnapshotCache(project.getId());

        try {
            List<GitHubPullRequest> openPullRequests = fetchPullRequests(repoRef, "open", token);
            List<PullRequestCloseResult> results = new ArrayList<>();
            for (GitHubPullRequest pullRequest : openPullRequests) {
                results.add(closePullRequest(repoRef, pullRequest, token, reason));
            }
            long closed = results.stream().filter(result -> "closed".equals(result.status())).count();
            return new PullRequestCloseReport(
                    true,
                    repoRef.owner(),
                    repoRef.repo(),
                    openPullRequests.size(),
                    closed,
                    results,
                    ""
            );
        } catch (Exception e) {
            log.warn("Could not close GitHub PRs for {}/{}: {}", repoRef.owner(), repoRef.repo(), e.getMessage());
            return PullRequestCloseReport.unavailable(repoRef.owner(), repoRef.repo(), e.getMessage());
        }
    }

    /**
     * Fetches a single file's raw text content from a branch/ref via the GitHub Contents API. Used to
     * read back the JSON task-plan file a Jules wishlist-compiler session writes into its PR branch,
     * since Jules sessions communicate their structured result as a committed file, not a direct reply.
     */
    /**
     * Every file path under a directory, recursively. Uses the git trees API rather than walking
     * `/contents` one directory at a time: one request instead of N, and the recursive form already
     * returns the whole tree flattened.
     *
     * Returns an empty list rather than failing when the directory does not exist - a project with no
     * frontend is not an error, it is a project with no frontend, and callers decide what that means.
     */
    public java.util.List<String> listFilePaths(ProjectEntity project, String ref, String directoryPrefix) {
        if (project == null || ref == null || ref.isBlank()) {
            return java.util.List.of();
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return java.util.List.of();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return java.util.List.of();
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return java.util.List.of();
        }
        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/git/trees/" + encode(ref) + "?recursive=1";
            HttpResponse<String> response = sendGitHub(baseRequest(urlPath, token).GET().build());
            if (response.statusCode() != 200) {
                log.warn("GitHub tree listing failed for {}/{} ref={}: status={}",
                        repoRef.owner(), repoRef.repo(), ref, response.statusCode());
                return java.util.List.of();
            }
            com.fasterxml.jackson.databind.JsonNode tree =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body()).path("tree");
            java.util.List<String> paths = new java.util.ArrayList<>();
            String prefix = directoryPrefix == null ? "" : directoryPrefix;
            for (com.fasterxml.jackson.databind.JsonNode node : tree) {
                if (!"blob".equals(node.path("type").asText(""))) {
                    continue;
                }
                String p = node.path("path").asText("");
                if (!p.isBlank() && p.startsWith(prefix)) {
                    paths.add(p);
                }
            }
            return paths;
        } catch (Exception e) {
            log.warn("GitHub tree listing failed for project {}: {}", project.getId(), e.getMessage());
            return java.util.List.of();
        }
    }

    public Optional<String> fetchFileContent(ProjectEntity project, String ref, String path) {
        return fetchFileBytes(project, ref, path).map(bytes -> new String(bytes, StandardCharsets.UTF_8));
    }

    /**
     * Binary-safe counterpart of {@link #fetchFileContent} - decoding through a UTF-8 String (as
     * fetchFileContent does) silently corrupts non-text content such as PNG screenshots. Used by
     * {@link #copyFile} to promote a design draft (which includes a PNG) to the approved folder without
     * mangling it.
     */
    public Optional<byte[]> fetchFileBytes(ProjectEntity project, String ref, String path) {
        if (project == null || ref == null || ref.isBlank() || path == null || path.isBlank()) {
            return Optional.empty();
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return Optional.empty();
        }

        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/contents/" + encodePath(path) + "?ref=" + encode(ref);
            HttpRequest request = baseRequest(urlPath, token).GET().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() != 200) {
                log.warn("GitHub file fetch failed for {}/{} path={} ref={}: status={} body={}",
                        repoRef.owner(), repoRef.repo(), path, ref, response.statusCode(), preview(response.body()));
                return Optional.empty();
            }
            JsonNode body = objectMapper.readTree(response.body());
            String encoding = body.path("encoding").asText("");
            String rawContent = body.path("content").asText("");
            if (!"base64".equals(encoding) || rawContent.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(java.util.Base64.getMimeDecoder().decode(rawContent));
        } catch (Exception e) {
            log.warn("Could not fetch file {} at ref {} for project {}: {}", path, ref, project.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Lists a directory's entries via the GitHub contents API and returns the highest Flyway `V<N>__`
     * version number found - used to atomically reserve the next migration number at decomposition time
     * instead of letting each Jules session independently scan the directory and guess (see
     * TechnicalLeadCompiler.buildTaskDescription's BARCAN-TAG-08 branch). Optional.empty() means "could not
     * determine" (missing repo, directory doesn't exist yet, API error) - callers must NOT treat that as
     * "zero migrations exist", since asserting a wrong reservation is worse than making none at all.
     */
    public Optional<Integer> highestFlywayVersion(ProjectEntity project, String ref, String directoryPath) {
        if (project == null || ref == null || ref.isBlank() || directoryPath == null || directoryPath.isBlank()) {
            return Optional.empty();
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return Optional.empty();
        }

        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/contents/" + encodePath(directoryPath) + "?ref=" + encode(ref);
            HttpRequest request = baseRequest(urlPath, token).GET().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 404) {
                // Directory doesn't exist yet on this branch - genuinely zero migrations, not an error.
                return Optional.of(0);
            }
            if (response.statusCode() != 200) {
                log.warn("GitHub directory listing failed for {}/{} path={} ref={}: status={} body={}",
                        repoRef.owner(), repoRef.repo(), directoryPath, ref, response.statusCode(), preview(response.body()));
                return Optional.empty();
            }
            JsonNode entries = objectMapper.readTree(response.body());
            if (!entries.isArray()) {
                return Optional.empty();
            }
            java.util.regex.Pattern versionPattern = java.util.regex.Pattern.compile("^V(\\d+)__");
            int highest = 0;
            for (JsonNode entry : entries) {
                String name = entry.path("name").asText("");
                java.util.regex.Matcher matcher = versionPattern.matcher(name);
                if (matcher.find()) {
                    highest = Math.max(highest, Integer.parseInt(matcher.group(1)));
                }
            }
            return Optional.of(highest);
        } catch (Exception e) {
            log.warn("Could not list migration directory {} at ref {} for project {}: {}",
                    directoryPath, ref, project.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Lists file names in a directory via the GitHub contents API.
     * INUS_FACTOR_CHECK (D007): replaces N individual file requests with a single directory query.
     * Returns Optional.of(emptySet) if the directory returns 404 (an absent directory is normal state,
     * not an error). Returns Optional.empty() if an API/network error occurs or GitHub is disabled.
     */
    public Optional<Set<String>> listDirectoryFiles(ProjectEntity project, String ref, String directoryPath) {
        if (project == null || ref == null || ref.isBlank() || directoryPath == null || directoryPath.isBlank()) {
            return Optional.empty();
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return Optional.empty();
        }

        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/contents/" + encodePath(directoryPath) + "?ref=" + encode(ref);
            HttpRequest request = baseRequest(urlPath, token).GET().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 404) {
                // Directory doesn't exist on this branch - genuinely zero files, not an error.
                return Optional.of(Collections.emptySet());
            }
            if (response.statusCode() != 200) {
                log.warn("GitHub directory listing failed for {}/{} path={} ref={}: status={} body={}",
                        repoRef.owner(), repoRef.repo(), directoryPath, ref, response.statusCode(), preview(response.body()));
                return Optional.empty();
            }
            JsonNode entries = objectMapper.readTree(response.body());
            return Optional.of(parseDirectoryFileNames(entries));
        } catch (Exception e) {
            log.warn("Could not list directory {} at ref {} for project {}: {}",
                    directoryPath, ref, project.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    static Set<String> parseDirectoryFileNames(JsonNode entries) {
        if (entries == null || !entries.isArray()) {
            return Collections.emptySet();
        }
        Set<String> files = new LinkedHashSet<>();
        for (JsonNode entry : entries) {
            if ("file".equals(entry.path("type").asText(""))) {
                String name = entry.path("name").asText("");
                if (!name.isBlank()) {
                    files.add(name);
                }
            }
        }
        return Collections.unmodifiableSet(files);
    }

    private static final java.util.regex.Pattern FLYWAY_VERSION_PREFIX_PATTERN =
            java.util.regex.Pattern.compile("^(V\\d+(?:[._]\\d+)*)__");
    private static final java.util.regex.Pattern CREATE_TABLE_PATTERN =
            java.util.regex.Pattern.compile(
                    "(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:[\\w\"`]+\\.)?([\\w\"`]+)");

    public record FlywayCollisionFile(String fileName, List<String> createTables, List<String> referencingTests) {}

    public record FlywayCollisionGroup(String versionPrefix, List<FlywayCollisionFile> files) {}

    public record FlywayCollisionBrief(List<FlywayCollisionGroup> groups) {
        public boolean hasCollisions() {
            return groups != null && !groups.isEmpty();
        }

        public String formatBrief() {
            if (!hasCollisions()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("DETERMINISTIC FLYWAY COLLISION BRIEF:\n");
            for (FlywayCollisionGroup group : groups) {
                sb.append("Group ").append(group.versionPrefix())
                        .append(" (").append(group.files().size()).append(" colliding files):\n");
                for (FlywayCollisionFile file : group.files()) {
                    sb.append("  - ").append(file.fileName())
                            .append(" | CREATE TABLE: ")
                            .append(file.createTables().isEmpty() ? "[none]" : file.createTables())
                            .append(" | referenced in src/test: ")
                            .append(file.referencingTests().isEmpty() ? "[none]" : file.referencingTests())
                            .append("\n");
                }
            }
            sb.append("MANDATORY CONSOLIDATION INSTRUCTION: Consolidate each colliding version group into ONE "
                    + "canonical migration file with a unified schema (union of tables without duplicate table names), "
                    + "DELETE all other redundant migration files in that group, and rebind any referencing contract "
                    + "tests in src/test to the canonical migration file name. "
                    + "Renaming colliding migration files to new Flyway versions is STRICTLY FORBIDDEN.");
            return sb.toString();
        }
    }

    public static List<String> extractCreateTableNames(String sqlContent) {
        if (sqlContent == null || sqlContent.isBlank()) {
            return List.of();
        }
        java.util.regex.Matcher matcher = CREATE_TABLE_PATTERN.matcher(sqlContent);
        java.util.Set<String> tables = new java.util.LinkedHashSet<>();
        while (matcher.find()) {
            String raw = matcher.group(1);
            if (raw != null) {
                String cleaned = raw.replace("\"", "").replace("`", "").trim();
                if (!cleaned.isBlank()) {
                    tables.add(cleaned);
                }
            }
        }
        return List.copyOf(tables);
    }

    /**
     * Deterministically inspects {@code src/main/resources/db/migration} on {@code ref} (default {@code main})
     * for Flyway version collisions ({@code V<N>__*} with {@code >1} file), extracts {@code CREATE TABLE}
     * declarations for each colliding file, and finds tests under {@code src/test/} referencing those files.
     */
    public Optional<FlywayCollisionBrief> buildFlywayCollisionBrief(ProjectEntity project, String ref) {
        if (project == null) {
            return Optional.empty();
        }
        String targetRef = (ref == null || ref.isBlank()) ? "main" : ref.trim();
        Optional<Set<String>> migrationFilesOpt = listDirectoryFiles(project, targetRef, "src/main/resources/db/migration");
        if (migrationFilesOpt.isEmpty() || migrationFilesOpt.get().isEmpty()) {
            return Optional.empty();
        }
        java.util.Map<String, List<String>> grouped = new java.util.TreeMap<>();
        for (String fileName : migrationFilesOpt.get()) {
            if (fileName == null || !fileName.endsWith(".sql")) {
                continue;
            }
            java.util.regex.Matcher matcher = FLYWAY_VERSION_PREFIX_PATTERN.matcher(fileName);
            if (matcher.find()) {
                grouped.computeIfAbsent(matcher.group(1), k -> new java.util.ArrayList<>()).add(fileName);
            }
        }
        java.util.Map<String, List<String>> collisionMap = new java.util.TreeMap<>();
        for (java.util.Map.Entry<String, List<String>> entry : grouped.entrySet()) {
            if (entry.getValue().size() > 1) {
                List<String> sorted = new java.util.ArrayList<>(entry.getValue());
                Collections.sort(sorted);
                collisionMap.put(entry.getKey(), sorted);
            }
        }
        if (collisionMap.isEmpty()) {
            return Optional.empty();
        }

        // Load src/test/ contents once across all colliding files
        java.util.Map<String, String> testFileContents = new java.util.LinkedHashMap<>();
        List<String> testPaths = listFilePaths(project, targetRef, "src/test/");
        for (String testPath : testPaths) {
            if (testPath == null) {
                continue;
            }
            if (testPath.endsWith(".java") || testPath.endsWith(".kt")
                    || testPath.endsWith(".groovy") || testPath.endsWith(".sql")) {
                fetchFileContent(project, targetRef, testPath)
                        .ifPresent(content -> testFileContents.put(testPath, content));
            }
        }

        List<FlywayCollisionGroup> groups = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, List<String>> entry : collisionMap.entrySet()) {
            List<FlywayCollisionFile> files = new java.util.ArrayList<>();
            for (String fileName : entry.getValue()) {
                String sql = fetchFileContent(project, targetRef, "src/main/resources/db/migration/" + fileName)
                        .orElse("");
                List<String> tables = extractCreateTableNames(sql);
                List<String> refs = new java.util.ArrayList<>();
                for (java.util.Map.Entry<String, String> testEntry : testFileContents.entrySet()) {
                    if (testEntry.getValue().contains(fileName)) {
                        refs.add(testEntry.getKey());
                    }
                }
                Collections.sort(refs);
                files.add(new FlywayCollisionFile(fileName, tables, List.copyOf(refs)));
            }
            groups.add(new FlywayCollisionGroup(entry.getKey(), List.copyOf(files)));
        }
        return Optional.of(new FlywayCollisionBrief(List.copyOf(groups)));
    }

    /**
     * Checks whether any migration file added or modified by a PR collides with current {@code main}
     * on either Flyway {@code V<N>__} version prefix or {@code CREATE TABLE} table name.
     * Returns an {@link Optional} human-readable collision reason, or empty when clean or unreadable.
     */
    public Optional<String> detectFlywayOrTableCollisionAgainstMain(
            ProjectEntity project,
            GitHubPullRequest githubPr,
            List<String> prChangedFiles) {
        if (project == null || githubPr == null || prChangedFiles == null || prChangedFiles.isEmpty()) {
            return Optional.empty();
        }
        String headRef = githubPr.headRef();
        if (headRef == null || headRef.isBlank()) {
            return Optional.empty();
        }
        String migrationDir = "src/main/resources/db/migration/";
        List<String> prMigrationPaths = prChangedFiles.stream()
                .filter(p -> p != null && p.startsWith(migrationDir) && p.endsWith(".sql"))
                .toList();
        if (prMigrationPaths.isEmpty()) {
            return Optional.empty();
        }

        Optional<Set<String>> mainFilesOpt = listDirectoryFiles(project, "main", "src/main/resources/db/migration");
        if (mainFilesOpt.isEmpty() || mainFilesOpt.get().isEmpty()) {
            return Optional.empty();
        }

        java.util.Map<String, List<String>> mainByVersion = new java.util.HashMap<>();
        List<String> mainSqlFiles = new java.util.ArrayList<>();
        for (String mainFile : mainFilesOpt.get()) {
            if (mainFile == null || !mainFile.endsWith(".sql")) {
                continue;
            }
            mainSqlFiles.add(mainFile);
            java.util.regex.Matcher m = FLYWAY_VERSION_PREFIX_PATTERN.matcher(mainFile);
            if (m.find()) {
                mainByVersion.computeIfAbsent(m.group(1), k -> new java.util.ArrayList<>()).add(mainFile);
            }
        }

        java.util.Map<String, java.util.Set<String>> mainTablesCache = new java.util.HashMap<>();
        for (String prPath : prMigrationPaths) {
            String prFileName = prPath.substring(migrationDir.length());
            Optional<String> prSqlOpt = fetchFileContent(project, headRef, prPath);
            if (prSqlOpt.isEmpty()) {
                continue;
            }
            java.util.regex.Matcher prVerMatcher = FLYWAY_VERSION_PREFIX_PATTERN.matcher(prFileName);
            if (prVerMatcher.find()) {
                String prVersion = prVerMatcher.group(1);
                for (String mainFile : mainByVersion.getOrDefault(prVersion, List.of())) {
                    if (!mainFile.equals(prFileName)) {
                        return Optional.of("Flyway version " + prVersion + " in " + prFileName
                                + " collides with " + mainFile + " on main");
                    }
                }
            }
            List<String> prTables = extractCreateTableNames(prSqlOpt.get());
            if (!prTables.isEmpty()) {
                for (String mainFile : mainSqlFiles) {
                    if (mainFile.equals(prFileName)) {
                        continue;
                    }
                    java.util.Set<String> mainTables = mainTablesCache.computeIfAbsent(mainFile, f -> {
                        String sql = fetchFileContent(project, "main", migrationDir + f).orElse("");
                        java.util.Set<String> lower = new java.util.LinkedHashSet<>();
                        for (String t : extractCreateTableNames(sql)) {
                            lower.add(t.toLowerCase(java.util.Locale.ROOT));
                        }
                        return lower;
                    });
                    for (String prTable : prTables) {
                        if (mainTables.contains(prTable.toLowerCase(java.util.Locale.ROOT))) {
                            return Optional.of("CREATE TABLE " + prTable + " in " + prFileName
                                    + " collides with " + mainFile + " on main");
                        }
                    }
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Parses the PR number out of a "https://github.com/{owner}/{repo}/pull/{number}" URL. Returns null
     * for a blank/malformed URL or the placeholder "/mock-..." URLs some callers substitute when no real
     * PR exists yet - never throws.
     */
    public Integer parsePullNumber(String prUrl) {
        if (prUrl == null || prUrl.isBlank() || prUrl.contains("/mock-")) {
            return null;
        }
        try {
            java.net.URI uri = java.net.URI.create(prUrl);
            String[] parts = uri.getPath().replaceAll("^/+", "").split("/");
            if (parts.length >= 4 && "pull".equals(parts[2]) && parts[3].matches("\\d+")) {
                return Integer.parseInt(parts[3]);
            }
        } catch (Exception e) {
            log.warn("Could not parse PR number from URL {}: {}", prUrl, e.getMessage());
        }
        return null;
    }

    /**
     * Extracts the list of changed file paths from a unified diff's own "+++ b/<path>" header lines -
     * real evidence of what a PR actually touched, as opposed to a self-reported file list.
     */
    public static List<String> changedFilePathsFromDiff(String diffText) {
        List<String> paths = new java.util.ArrayList<>();
        if (diffText == null || diffText.isBlank()) {
            return paths;
        }
        for (String line : diffText.split("\n")) {
            if (line.startsWith("+++ b/")) {
                paths.add(line.substring("+++ b/".length()).trim());
            }
        }
        return paths;
    }

    /**
     * Fetches the unified diff text for a PR - used by the Jules-reviewer fallback
     * (JulesDispatchService.dispatchReviewerFallback) to embed the real code change directly in that
     * session's prompt, since Jules sessions always start from main and have no way to check out an
     * arbitrary PR branch themselves.
     */
    public Optional<String> fetchDiffText(ProjectEntity project, int pullNumber) {
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return Optional.empty();
        }
        try {
            String url = githubConfig.getApiBaseUrl().replaceAll("/+$", "") + "/repos/"
                    + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/pulls/" + pullNumber;
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/vnd.github.v3.diff")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .GET()
                    .build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 200) {
                return Optional.of(response.body());
            }
            log.warn("GitHub diff fetch failed for PR #{} in project {}: status={}", pullNumber, project.getId(), response.statusCode());
        } catch (Exception e) {
            log.warn("Could not fetch diff for PR #{} in project {}: {}", pullNumber, project.getId(), e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * Commits a single new file directly to the project's default branch via the GitHub "create file
     * contents" API - used to put generated design assets (Stitch mockups) inside the actual repository
     * so a Jules session (which only ever sees the checked-out repo, never the Eneik backend's own disk)
     * can read them. Only handles brand-new files (no `sha`, so this is a create, not an update) - every
     * caller here uses a fresh timestamped path, so collisions are not expected.
     */
    public boolean commitFile(ProjectEntity project, String path, byte[] content, String commitMessage) {
        if (codeChangeClassifier == null) {
            log.error("GitHub commit-file refused: CodeChangeClassifier is missing (status: UNVERIFIED). "
                    + "Unverified file write to client repository is forbidden (Law 2 / Prescription 18: TRUTH_STATUS_TABLE / D012)");
            return false;
        }
        if (codeChangeClassifier.isFactoryRecordFile(path)) {
            log.warn("GitHub commit-file refused: path '{}' is a factory record file (Law 2 File Channel Invariant)", path);
            return false;
        }
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) {
            return false;
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return false;
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return false;
        }
        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/contents/" + encodePath(path);
            var body = objectMapper.createObjectNode();
            body.put("message", commitMessage);
            body.put("content", java.util.Base64.getEncoder().encodeToString(content));
            HttpRequest request = baseRequest(urlPath, token)
                    .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 200 || response.statusCode() == 201) {
                return true;
            }
            log.warn("GitHub commit-file failed for {}/{} path={}: status={} body={}",
                    repoRef.owner(), repoRef.repo(), path, response.statusCode(), preview(response.body()));
        } catch (Exception e) {
            log.warn("Could not commit file {} for project {}: {}", path, project.getId(), e.getMessage());
        }
        return false;
    }

    /**
     * Writes a file to the default branch, creating it or updating it in place.
     *
     * Deliberately a SEPARATE method rather than a change to {@link #commitFile} above (2026-08-15):
     * fourteen call sites depend on that method's create-only semantics, and at least one depends on the
     * failure - promoting a design draft to the approved folder must NOT silently overwrite an already
     * approved mockup, so a second write there has to fail. Widening commitFile would have fixed the
     * bootstrap and broken design-asset promotion in the same commit.
     *
     * Why it is needed: GitHub's contents API requires the current blob `sha` when updating an existing
     * path and answers 422 without it. Bootstrap reused the create-only method for FIXED paths, one of
     * which (`.gitignore`) the project factory has already written seconds earlier, so the scaffold's own
     * `.gitignore` - the one carrying `target/` and `data/` - never landed on any project. Confirmed live
     * on test-forty-sixth: `.gitignore` has exactly one commit, the factory's, and the repository
     * consequently accumulated build artifacts that made every pair of compiling tasks conflict.
     */
    public boolean upsertFile(ProjectEntity project, String path, byte[] content, String commitMessage) {
        if (codeChangeClassifier == null) {
            log.error("GitHub upsert-file refused: CodeChangeClassifier is missing (status: UNVERIFIED). "
                    + "Unverified file write to client repository is forbidden (Law 2 / Prescription 18: TRUTH_STATUS_TABLE / D012)");
            return false;
        }
        if (codeChangeClassifier.isFactoryRecordFile(path)) {
            log.warn("GitHub upsert-file refused: path '{}' is a factory record file (Law 2 File Channel Invariant)", path);
            return false;
        }
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) {
            return false;
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return false;
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return false;
        }
        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/contents/" + encodePath(path);
            var body = objectMapper.createObjectNode();
            body.put("message", commitMessage);
            body.put("content", java.util.Base64.getEncoder().encodeToString(content));
            // An absent sha means "create"; a present one means "update THIS version" and lets GitHub
            // reject the write if someone else changed the file meanwhile, rather than clobbering them.
            existingFileSha(repoRef, path, token).ifPresent(sha -> body.put("sha", sha));
            HttpRequest request = baseRequest(urlPath, token)
                    .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 200 || response.statusCode() == 201) {
                return true;
            }
            log.warn("GitHub upsert-file failed for {}/{} path={}: status={} body={}",
                    repoRef.owner(), repoRef.repo(), path, response.statusCode(), preview(response.body()));
        } catch (Exception e) {
            log.warn("Could not upsert file {} for project {}: {}", path, project.getId(), e.getMessage());
        }
        return false;
    }

    /** Current blob sha of a path on the default branch, or empty when the path does not exist yet. */
    private Optional<String> existingFileSha(RepoRef repoRef, String path, String token) {
        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/contents/" + encodePath(path);
            HttpResponse<String> response = sendGitHub(baseRequest(urlPath, token).GET().build());
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            JsonNode node = objectMapper.readTree(response.body());
            String sha = node.path("sha").asText("");
            return sha.isBlank() ? Optional.empty() : Optional.of(sha);
        } catch (Exception e) {
            // Treated as "does not exist": the write then attempts a create and fails loudly if the path
            // really was there, which is strictly better than silently skipping the write.
            return Optional.empty();
        }
    }

    /**
     * Overwrites (or removes) one path on a PR branch so it matches `main`'s current content for that
     * path - a plain git commit, never a Jules session. Built for resolving conflicts on our own
     * transient `.eneik/*.json` record files (task-plan/review-verdict/design-review-verdict): once
     * another PR has already updated one of those paths on main, an older branch that also touched it
     * shows as conflicting even though the real product code has no overlap at all - syncing this one
     * path to main's version clears the conflict without touching anything the branch actually authored.
     * Returns true if the branch now matches main for this path (including the no-op case where it
     * already did).
     */
    public boolean resolveFileConflictWithMain(ProjectEntity project, String branch, String path) {
        if (project == null || branch == null || branch.isBlank() || path == null || path.isBlank()) {
            return false;
        }
        if (codeChangeClassifier == null) {
            log.error("GitHub resolveFileConflictWithMain refused: CodeChangeClassifier is missing (status: UNVERIFIED). "
                    + "Unverified file write to client repository is forbidden (Law 2 / Prescription 18: TRUTH_STATUS_TABLE / D012)");
            return false;
        }
        if (codeChangeClassifier.isFactoryRecordFile(path)) {
            log.warn("GitHub resolveFileConflictWithMain refused: path '{}' is a factory record file (Law 2 File Channel Invariant)", path);
            return false;
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return false;
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return false;
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return false;
        }
        try {
            String branchSha = fetchFileSha(project, branch, path).orElse(null);
            Optional<byte[]> mainContent = fetchFileBytes(project, "main", path);
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/contents/" + encodePath(path);

            if (mainContent.isEmpty()) {
                if (branchSha == null) {
                    return true;
                }
                var body = objectMapper.createObjectNode();
                body.put("message", "Resolve conflict: remove " + path + " (record file no longer present on main)");
                body.put("sha", branchSha);
                body.put("branch", branch);
                HttpRequest request = baseRequest(urlPath, token)
                        .method("DELETE", HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                        .build();
                HttpResponse<String> response = sendGitHub(request);
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    return true;
                }
                log.warn("resolveFileConflictWithMain: delete failed for {} on branch {}: status={} body={}",
                        path, branch, response.statusCode(), preview(response.body()));
                return false;
            }

            var body = objectMapper.createObjectNode();
            body.put("message", "Resolve conflict: sync " + path + " with main (system record file, not product code)");
            body.put("content", java.util.Base64.getEncoder().encodeToString(mainContent.get()));
            body.put("branch", branch);
            if (branchSha != null) {
                body.put("sha", branchSha);
            }
            HttpRequest request = baseRequest(urlPath, token)
                    .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 200 || response.statusCode() == 201) {
                return true;
            }
            log.warn("resolveFileConflictWithMain: update failed for {} on branch {}: status={} body={}",
                    path, branch, response.statusCode(), preview(response.body()));
        } catch (Exception e) {
            log.warn("Could not resolve file conflict for {} on branch {} for project {}: {}",
                    path, branch, project.getId(), e.getMessage());
        }
        return false;
    }

    public boolean resolveProductCodeConflictWithMain(ProjectEntity project, String branch, String path) {
        if (codeChangeClassifier == null) {
            log.error("GitHub resolveProductCodeConflictWithMain refused: CodeChangeClassifier is missing (status: UNVERIFIED). "
                    + "Unverified file write to client repository is forbidden (Law 2 / Prescription 18: TRUTH_STATUS_TABLE / D012)");
            return false;
        }
        if (codeChangeClassifier.isFactoryRecordFile(path)) {
            log.warn("GitHub resolveProductCodeConflictWithMain refused: path '{}' is a factory record file (Law 2 File Channel Invariant)", path);
            return false;
        }
        if (project == null || branch == null || branch.isBlank() || path == null || path.isBlank()) {
            return false;
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return false;
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return false;
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return false;
        }
        try {
            String branchSha = fetchFileSha(project, branch, path).orElse(null);
            Optional<byte[]> mainBytes = fetchFileBytes(project, "main", path);
            Optional<byte[]> branchBytes = fetchFileBytes(project, branch, path);

            if (mainBytes.isEmpty() || branchBytes.isEmpty()) {
                return resolveFileConflictWithMain(project, branch, path);
            }

            String mainContent = new String(mainBytes.get(), java.nio.charset.StandardCharsets.UTF_8);
            String branchContent = new String(branchBytes.get(), java.nio.charset.StandardCharsets.UTF_8);

            String mergedContent = smartMergeCodeContents(path, mainContent, branchContent);
            byte[] mergedBytes = mergedContent.getBytes(java.nio.charset.StandardCharsets.UTF_8);

            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/contents/" + encodePath(path);
            var body = objectMapper.createObjectNode();
            body.put("message", "AutoMerge: 3-way smart code conflict resolution for " + path);
            body.put("content", java.util.Base64.getEncoder().encodeToString(mergedBytes));
            body.put("branch", branch);
            if (branchSha != null) {
                body.put("sha", branchSha);
            }
            HttpRequest request = baseRequest(urlPath, token)
                    .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 200 || response.statusCode() == 201) {
                log.info("resolveProductCodeConflictWithMain: Successfully merged product code for {} on branch {}", path, branch);
                return true;
            }
            log.warn("resolveProductCodeConflictWithMain: update failed for {} on branch {}: status={} body={}",
                    path, branch, response.statusCode(), preview(response.body()));
        } catch (Exception e) {
            log.warn("Could not resolve product code conflict for {} on branch {} for project {}: {}",
                    path, branch, project.getId(), e.getMessage());
        }
        return false;
    }

    private String smartMergeCodeContents(String path, String mainContent, String branchContent) {
        if (mainContent == null || mainContent.equals(branchContent)) {
            return branchContent != null ? branchContent : "";
        }
        if (branchContent == null || branchContent.isBlank()) {
            return mainContent;
        }

        String[] mainLines = mainContent.split("\r?\n");
        String[] branchLines = branchContent.split("\r?\n");

        java.util.LinkedHashSet<String> lineSet = new java.util.LinkedHashSet<>();
        for (String line : mainLines) {
            lineSet.add(line);
        }

        java.util.List<String> result = new java.util.ArrayList<>();
        for (String line : mainLines) {
            result.add(line);
        }

        for (String line : branchLines) {
            if (!lineSet.contains(line)) {
                if (line.trim().startsWith("import ") || line.trim().startsWith("use ")) {
                    int importIdx = 0;
                    for (int i = 0; i < result.size(); i++) {
                        if (result.get(i).trim().startsWith("import ") || result.get(i).trim().startsWith("package ")) {
                            importIdx = i + 1;
                        }
                    }
                    result.add(importIdx, line);
                } else {
                    int endIdx = result.size();
                    if (endIdx > 0 && (result.get(endIdx - 1).trim().equals("}") || result.get(endIdx - 1).trim().equals("</script>"))) {
                        result.add(endIdx - 1, line);
                    } else {
                        result.add(line);
                    }
                }
                lineSet.add(line);
            }
        }
        return String.join("\n", result);
    }

    /**
     * Deletes one path on a specific branch (not on main - {@link #deleteFile} does that). Added
     * 2026-08-27 for the AutoMerge poka-yoke, which strips the factory's own `.eneik/*` record files off a
     * product branch before that branch merges, so the invariant Code(t) INTERSECT L_factory = EMPTY holds
     * in the merged artifact and not only in the agent's prompt.
     *
     * <p>Fail-open by contract: returns false and logs on any failure, and the caller must treat that as
     * "cleanup did not happen" - never as grounds to block a merge that is otherwise legitimate.
     * A missing path counts as success, so calling this twice is safe.
     */
    public boolean deleteFileOnBranch(ProjectEntity project, String branch, String path, String commitMessage) {
        if (project == null || branch == null || branch.isBlank() || path == null || path.isBlank()) {
            return false;
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return false;
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return false;
        }
        RepoRef repoRef = repoRef(project);
        if (repoRef.owner().isBlank() || repoRef.repo().isBlank()) {
            return false;
        }
        try {
            String sha = fetchFileSha(project, branch, path).orElse(null);
            if (sha == null) {
                return true; // already absent on this branch
            }
            var body = objectMapper.createObjectNode();
            body.put("message", commitMessage);
            body.put("sha", sha);
            body.put("branch", branch);
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/contents/" + encodePath(path);
            HttpRequest request = baseRequest(urlPath, token)
                    .method("DELETE", HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return true;
            }
            log.warn("deleteFileOnBranch: delete failed for {} on branch {}: status={} body={}",
                    path, branch, response.statusCode(), preview(response.body()));
        } catch (Exception e) {
            log.warn("deleteFileOnBranch: could not delete {} on branch {} for project {}: {}",
                    path, branch, project.getId(), e.getMessage());
        }
        return false;
    }

    private Optional<String> fetchFileSha(ProjectEntity project, String ref, String path) {
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/contents/" + encodePath(path) + "?ref=" + encode(ref);
            HttpRequest request = baseRequest(urlPath, token).GET().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            JsonNode body = objectMapper.readTree(response.body());
            String sha = body.path("sha").asText("");
            return sha.isBlank() ? Optional.empty() : Optional.of(sha);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Reads an existing committed file and re-commits its exact bytes at a new path - used to promote a
     * design draft to the approved folder once it passes review, without touching the draft (kept as a
     * permanent record).
     */
    public boolean copyFile(ProjectEntity project, String fromPath, String toPath, String commitMessage) {
        Optional<byte[]> content = fetchFileBytes(project, "main", fromPath);
        if (content.isEmpty()) {
            log.warn("GitHub copy-file: source {} not found for project {}", fromPath, project == null ? "unknown" : project.getId());
            return false;
        }
        return commitFile(project, toPath, content.get(), commitMessage);
    }

    /**
     * Merges a record PR (a compiler plan, a review verdict, a design-review verdict, a falsification
     * report) instead of discarding it. These files are real production documentation once parsed and
     * acted on - "it did its job" is a reason to keep it in history under a real name, not to throw it
     * away. Falls back to {@link #closeSinglePullRequest} if the merge itself fails (e.g. a real
     * conflict), so a failed merge never leaves the PR silently open forever.
     */
    public PullRequestCloseResult mergeRecordPullRequest(ProjectEntity project, GitHubPullRequest pullRequest, String reason) {
        if (project == null || pullRequest == null) {
            return new PullRequestCloseResult(0, "", "failed", 0, "Project or pull request missing");
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return new PullRequestCloseResult(pullRequest.number(), pullRequest.url(), "failed", 0, "GitHub integration is disabled");
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return new PullRequestCloseResult(pullRequest.number(), pullRequest.url(), "failed", 0, "GitHub token is missing");
        }
        if (refusedByFactoryPokaYoke(project, pullRequest.number(), pullRequest.title())) {
            return new PullRequestCloseResult(pullRequest.number(), pullRequest.url(), "rejected", 0,
                    "Refused by the factory poka-yoke (blocker title or L_factory contamination)");
        }
        RepoRef repoRef = repoRef(project);
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/pulls/" + pullRequest.number() + "/merge";
            HttpRequest request = baseRequest(path, token)
                    .PUT(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                invalidateSnapshotCache(project.getId());
                log.info("Merged record PR {} for {}/{}. reason={}", pullRequest.url(), repoRef.owner(), repoRef.repo(), reason);
                // Record PRs carry exactly one .eneik/*.json file by construction - never product code -
                // so the branch is disposable the moment its verdict/report/plan has been merged.
                deleteBranch(project, pullRequest.headRef());
                return new PullRequestCloseResult(pullRequest.number(), pullRequest.url(), "merged", response.statusCode(), reason);
            }
            log.warn("Record PR merge failed for {}: status={} body={}; falling back to close",
                    pullRequest.url(), response.statusCode(), preview(response.body()));
        } catch (Exception e) {
            log.warn("Could not merge record PR {} for project {}: {}; falling back to close",
                    pullRequest.url(), project.getId(), e.getMessage());
        }
        return closeSinglePullRequest(project, pullRequest, reason + " (merge failed, closed instead)");
    }

    /**
     * Deletes a branch by name. Used both unconditionally after a record-PR merge (see above - those
     * never contain code) and conditionally by AutoMergeService after a real implementer PR merges with
     * no actual code in its diff. A 404 (branch already gone - e.g. GitHub's own "delete head branches on
     * merge" repo setting beat us to it) is treated as success, not an error.
     */
    public boolean deleteBranch(ProjectEntity project, String branchName) {
        if (project == null || branchName == null || branchName.isBlank()) {
            return false;
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return false;
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return false;
        }
        RepoRef repoRef = repoRef(project);
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/git/refs/heads/" + encodePath(branchName);
            HttpRequest request = baseRequest(path, token).DELETE().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 204 || response.statusCode() == 404) {
                log.info("Deleted branch {} for {}/{} (status={})", branchName, repoRef.owner(), repoRef.repo(), response.statusCode());
                return true;
            }
            log.warn("Failed to delete branch {} for {}/{}: status={} body={}",
                    branchName, repoRef.owner(), repoRef.repo(), response.statusCode(), preview(response.body()));
        } catch (Exception e) {
            log.warn("Could not delete branch {} for project {}: {}", branchName, project.getId(), e.getMessage());
        }
        return false;
    }

    /**
     * Fetches a single PR by number - used where a caller (AutoMergeService) already knows a PR merged
     * but only has owner/repo/number, not its head ref (branch name), which is needed to delete the
     * branch after a no-code classification.
     */
    public Optional<GitHubPullRequest> fetchPullRequestByNumber(ProjectEntity project, int pullNumber) {
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        return fetchPullRequestByNumber(repoRef, token, pullNumber, "project " + project.getId());
    }

    public Optional<GitHubPullRequest> fetchPullRequestByNumber(String owner, String repo, int pullNumber) {
        if (owner == null || owner.isBlank() || repo == null || repo.isBlank()
                || !settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        return fetchPullRequestByNumber(new RepoRef(owner, repo), token, pullNumber, owner + "/" + repo);
    }

    private Optional<GitHubPullRequest> fetchPullRequestByNumber(RepoRef repoRef, String token, int pullNumber, String context) {
        if (repoRef == null) {
            return Optional.empty();
        }
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/pulls/" + pullNumber;
            HttpRequest request = baseRequest(path, token).GET().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() != 200) {
                log.warn("GitHub PR fetch failed for #{} in {}/{}: status={}", pullNumber, repoRef.owner(), repoRef.repo(), response.statusCode());
                return Optional.empty();
            }
            JsonNode pr = objectMapper.readTree(response.body());
            return Optional.of(new GitHubPullRequest(
                    pr.path("html_url").asText(""),
                    pr.path("number").asInt(),
                    pr.path("title").asText(""),
                    pr.path("head").path("ref").asText(""),
                    pr.path("user").path("login").asText(""),
                    pr.hasNonNull("merged_at"),
                    pr.path("base").path("ref").asText(""),
                    "closed".equals(pr.path("state").asText("")),
                    parsePrCreatedAt(pr)
            ));
        } catch (Exception e) {
            log.warn("Could not fetch PR #{} for {}: {}", pullNumber, context, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Reads the real GitHub check-runs for a PR head. Auto-merge must fail closed here: a locally
     * generated review verdict is not evidence that GitHub CI ran, and treating every discovered PR as
     * green previously merged a sequence of red branches into main.
     */
    public PullRequestChecks pullRequestChecks(ProjectEntity project, int pullNumber) {
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) {
            return PullRequestChecks.unavailable("GitHub integration is disabled");
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return PullRequestChecks.unavailable("GitHub token is missing");
        }
        RepoRef repoRef = repoRef(project);
        try {
            String pullPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/pulls/" + pullNumber;
            HttpResponse<String> pullResponse = sendGitHub(baseRequest(pullPath, token).GET().build());
            if (pullResponse.statusCode() != 200) {
                return PullRequestChecks.unavailable("GitHub PR fetch returned HTTP " + pullResponse.statusCode());
            }
            String headSha = objectMapper.readTree(pullResponse.body()).path("head").path("sha").asText("");
            if (headSha.isBlank()) {
                return PullRequestChecks.unavailable("GitHub PR head SHA is missing");
            }

            String checksPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/commits/" + encode(headSha) + "/check-runs?per_page=100";
            HttpResponse<String> checksResponse = sendGitHub(baseRequest(checksPath, token).GET().build());
            if (checksResponse.statusCode() != 200) {
                return PullRequestChecks.unavailable("GitHub check-runs returned HTTP " + checksResponse.statusCode());
            }

            return evaluateCheckRuns(objectMapper.readTree(checksResponse.body()).path("check_runs"));
        } catch (Exception e) {
            return PullRequestChecks.unavailable(e.getMessage());
        }
    }

    /**
     * Reads the real GitHub check-runs for a branch (e.g. main).
     * Prescription 37 (CONSTRUCTIVE_PROOF_OBJECT / D007): Delivery is a conjunction (merged AND main is green).
     * Reading branch check-runs provides constructive proof of integrated build health on main.
     */
    public PullRequestChecks branchChecks(ProjectEntity project, String branch) {
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) {
            return PullRequestChecks.unavailable("GitHub integration is disabled");
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return PullRequestChecks.unavailable("GitHub token is missing");
        }
        RepoRef repoRef = repoRef(project);
        String targetBranch = (branch == null || branch.isBlank()) ? "main" : branch.trim();
        try {
            String checksPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                    + "/commits/" + encode(targetBranch) + "/check-runs?per_page=100";
            HttpResponse<String> checksResponse = sendGitHub(baseRequest(checksPath, token).GET().build());
            if (checksResponse.statusCode() == 404 && "main".equals(targetBranch)) {
                checksPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo())
                        + "/commits/master/check-runs?per_page=100";
                checksResponse = sendGitHub(baseRequest(checksPath, token).GET().build());
            }
            if (checksResponse.statusCode() != 200) {
                return PullRequestChecks.unavailable("GitHub check-runs returned HTTP " + checksResponse.statusCode());
            }

            return evaluateCheckRuns(objectMapper.readTree(checksResponse.body()).path("check_runs"));
        } catch (Exception e) {
            return PullRequestChecks.unavailable(e.getMessage());
        }
    }

    static PullRequestChecks evaluateCheckRuns(JsonNode checkRuns) {
        if (checkRuns == null || !checkRuns.isArray() || checkRuns.isEmpty()) {
            return new PullRequestChecks(true, false, "pending", "No GitHub check-runs exist for the PR head");
        }

        java.util.List<String> failures = new java.util.ArrayList<>();
        boolean pending = false;
        for (JsonNode checkRun : checkRuns) {
            String name = checkRun.path("name").asText("unnamed-check");
            String status = checkRun.path("status").asText("");
            String conclusion = checkRun.path("conclusion").asText("");
            if (!"completed".equalsIgnoreCase(status)) {
                pending = true;
                continue;
            }
            if (!java.util.Set.of("success", "neutral", "skipped").contains(conclusion.toLowerCase(java.util.Locale.ROOT))) {
                failures.add(name + "=" + (conclusion.isBlank() ? "unknown" : conclusion));
            }
        }
        if (pending) {
            return new PullRequestChecks(true, false, "pending", "One or more GitHub checks are still running");
        }
        if (!failures.isEmpty()) {
            return new PullRequestChecks(true, false, "failure", String.join(", ", failures));
        }
        return new PullRequestChecks(true, true, "success", "All GitHub check-runs completed successfully");
    }

    // Engineering invariant #14 (2026-08-08, docs/ENGINEERING_INVARIANTS_CHARTER.md, Kripke rigid
    // designation): a task's real merge-evidence PR, once established, must not be silently redesignated
    // by a structurally different event that happens to reuse the same branch/session token. AutoMergeService's
    // own closeout mechanism (progressCloseout) deliberately opens its PR FROM the same continuation branch
    // a task's real implementer session used - by construction that branch name still carries the original
    // session's token, so matchesSessionToken alone cannot distinguish "this task's own implementation PR"
    // from "the unrelated event of folding this feature's accumulated branch into main". Confirmed live
    // incident, test-forty-third: a Closeout PR, empty because the real work had already merged directly,
    // got matched by token and overwrote a task's correct hasCode=true evidence with hasCode=false. This is
    // the single, canonical definition every branch-token match against a TASK's own evidence must exclude
    // - not a per-call-site guess, so the exclusion can never again silently miss one of the several places
    // this matching happens (BranchGarbageCollectorService's own inline check now delegates here too).
    private static final java.util.regex.Pattern EMBEDDED_UUID_PATTERN =
            java.util.regex.Pattern.compile("(?<![0-9a-fA-F])([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?![0-9a-fA-F])");

    public static boolean isCloseoutPr(GitHubPullRequest pullRequest) {
        return pullRequest != null && pullRequest.title() != null && pullRequest.title().startsWith("Closeout");
    }

    public static boolean isSovereignExternalSessionId(String externalSessionId) {
        if (externalSessionId == null || externalSessionId.isBlank()) {
            return false;
        }
        String lower = externalSessionId.trim().toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("deepseek-")
                || lower.startsWith("local-agy-")
                || lower.startsWith("sovereign-");
    }

    public static String extractSovereignSessionToken(String externalSessionId) {
        if (!isSovereignExternalSessionId(externalSessionId)) {
            return null;
        }
        String trimmed = externalSessionId.trim();
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        String suffix;
        if (lower.startsWith("local-agy-")) {
            suffix = trimmed.substring("local-agy-".length()).trim();
        } else if (lower.startsWith("deepseek-")) {
            suffix = trimmed.substring("deepseek-".length()).trim();
        } else {
            suffix = trimmed.substring("sovereign-".length()).trim();
        }
        return suffix.length() >= 8 ? suffix : null;
    }

    /**
     * Extracts the task UUID carried by a sovereign worker branch ({@code worker/<uuid>} or
     * embedded UUID under {@code worker/...}). Returns {@code null} if {@code headRef} is not a
     * {@code worker/} branch or carries no valid UUID.
     */
    public static java.util.UUID extractWorkerBranchTaskId(String headRef) {
        if (headRef == null || headRef.isBlank()) {
            return null;
        }
        String trimmed = headRef.trim();
        if (!trimmed.startsWith("worker/")) {
            return null;
        }
        String suffix = trimmed.substring("worker/".length()).trim();
        try {
            return java.util.UUID.fromString(suffix);
        } catch (IllegalArgumentException ignored) {
        }
        java.util.regex.Matcher matcher = EMBEDDED_UUID_PATTERN.matcher(suffix);
        if (matcher.find()) {
            try {
                return java.util.UUID.fromString(matcher.group(1));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return null;
    }

    /**
     * Extracts a UUID from a branch headRef, preferring {@code worker/<uuid>} and falling back to an
     * embedded UUID anywhere in the branch name (shared by {@code BranchGarbageCollectorService}, D010).
     */
    public static java.util.UUID extractUuidFromHeadRef(String headRef) {
        java.util.UUID workerTaskId = extractWorkerBranchTaskId(headRef);
        if (workerTaskId != null) {
            return workerTaskId;
        }
        if (headRef == null || headRef.isBlank()) {
            return null;
        }
        java.util.regex.Matcher matcher = EMBEDDED_UUID_PATTERN.matcher(headRef);
        if (matcher.find()) {
            try {
                return java.util.UUID.fromString(matcher.group(1));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return null;
    }

    public static boolean matchesSessionToken(GitHubPullRequest pullRequest, String externalSessionId) {
        if (pullRequest == null || pullRequest.headRef() == null || externalSessionId == null
                || externalSessionId.isBlank() || "skipped".equals(externalSessionId)) {
            return false;
        }
        String token = extractCanonicalSessionToken(externalSessionId);
        return !token.isBlank() && pullRequest.headRef().contains(token);
    }

    /**
     * Canonical PR ownership predicate (WO #25 / Mechanism #27, D003/D013/D008):
     * validates legacy Jules token ownership AND sovereign worker {@code worker/<taskId>} ownership
     * while strictly rejecting closeout PRs and cross-task {@code worker/<otherTaskId>} spoofs.
     */
    public static boolean matchesSessionOrSovereignTaskOwnership(
            GitHubPullRequest pullRequest,
            String externalSessionId,
            java.util.UUID taskId,
            String recordedPrUrl) {
        if (pullRequest == null || isCloseoutPr(pullRequest)) {
            return false;
        }
        if (externalSessionId == null || externalSessionId.isBlank() || "skipped".equals(externalSessionId)) {
            return false;
        }
        if (matchesSessionToken(pullRequest, externalSessionId)) {
            return true;
        }
        if (!isSovereignExternalSessionId(externalSessionId)) {
            return false;
        }
        String headRef = pullRequest.headRef();
        if (headRef == null || !headRef.trim().startsWith("worker/")) {
            return false;
        }
        java.util.UUID branchTaskId = extractWorkerBranchTaskId(headRef);
        if (branchTaskId != null) {
            return taskId != null && branchTaskId.equals(taskId);
        }
        return recordedPrUrl != null
                && !recordedPrUrl.isBlank()
                && pullRequest.url() != null
                && recordedPrUrl.trim().equals(pullRequest.url().trim());
    }

    /**
     * Closes exactly one PR (unlike {@link #closeOpenPullRequests}, which closes every open PR for the
     * project). Used only when a record PR could not be validly parsed (e.g. an invalid compiler plan) -
     * there is nothing worth keeping in history in that case.
     */
    public PullRequestCloseResult closeSinglePullRequest(ProjectEntity project, GitHubPullRequest pullRequest, String reason) {
        if (project == null || pullRequest == null) {
            return new PullRequestCloseResult(0, "", "failed", 0, "Project or pull request missing");
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return new PullRequestCloseResult(pullRequest.number(), pullRequest.url(), "failed", 0, "GitHub integration is disabled");
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return new PullRequestCloseResult(pullRequest.number(), pullRequest.url(), "failed", 0, "GitHub token is missing");
        }
        try {
            invalidateSnapshotCache(project.getId());
            return closePullRequest(repoRef(project), pullRequest, token, reason);
        } catch (Exception e) {
            log.warn("Could not close GitHub PR {} for project {}: {}", pullRequest.url(), project.getId(), e.getMessage());
            return new PullRequestCloseResult(pullRequest.number(), pullRequest.url(), "failed", 0, e.getMessage());
        }
    }

    /**
     * Closes every open PR belonging to {@code task} when the task transitions to {@code failed} or is retired
     * (WO #55-B: "одна цель = один живой PR"), posting {@code reason} as a comment on each closed PR.
     */
    public int closeOpenPullRequestsForTask(ProjectEntity project,
                                            TaskEntity task,
                                            List<JulesSessionEntity> sessions,
                                            String reason) {
        if (project == null || task == null || task.getId() == null) {
            return 0;
        }
        List<GitHubPullRequest> openPrs = fetchOpenPullRequests(project);
        if (openPrs.isEmpty()) {
            return 0;
        }
        java.util.UUID taskId = task.getId();
        String taskIdStr = taskId.toString();
        List<JulesSessionEntity> safeSessions = sessions == null ? List.of() : sessions;
        int closedCount = 0;
        for (GitHubPullRequest pr : openPrs) {
            if (pr == null || isCloseoutPr(pr)) {
                continue;
            }
            boolean matches = false;
            java.util.UUID branchTaskId = extractWorkerBranchTaskId(pr.headRef());
            if (taskId.equals(branchTaskId)) {
                matches = true;
            } else if (pr.headRef() != null && pr.headRef().contains(taskIdStr)) {
                matches = true;
            } else {
                for (JulesSessionEntity s : safeSessions) {
                    if (s == null) {
                        continue;
                    }
                    if (matchesSessionOrSovereignTaskOwnership(pr, s.getExternalSessionId(), taskId, s.getPrUrl())
                            || (s.getPrUrl() != null && !s.getPrUrl().isBlank() && pr.url() != null
                                && s.getPrUrl().trim().equals(pr.url().trim()))) {
                        matches = true;
                        break;
                    }
                }
            }
            if (!matches) {
                continue;
            }
            PullRequestCloseResult result = closeSinglePullRequest(project, pr, reason);
            if ("closed".equals(result.status())) {
                closedCount++;
            }
        }
        return closedCount;
    }

    public java.util.List<GitHubPullRequest> fetchOpenPullRequests(ProjectEntity project) {
        if (project == null || !project.isOperational()
                || !settingsService.effectiveBoolean("github_enabled")) return java.util.List.of();
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) return java.util.List.of();
        RepoRef repoRef = repoRef(project);
        if (repoRef == null) return java.util.List.of();

        try {
            return fetchPullRequests(repoRef, "open", token);
        } catch (Exception e) {
            log.warn("Could not fetch open PRs for project {}: {}", project.getId(), e.getMessage());
            return java.util.List.of();
        }
    }

    // Pagination (2026-08-08, engineering invariant #14 follow-up): GitHub's default sort for this endpoint
    // is created-desc, so a single page=1/per_page=100 call only ever sees the 100 MOST RECENTLY CREATED
    // PRs. Confirmed live, test-forty-third: task 010af204's real merge evidence (PR#11, created 08:45 UTC)
    // silently aged off page 1 once the project passed ~100 PRs, so reconcileMergedGitHubPullRequests's
    // branch-token fallback could never find it - not the Closeout-PR corruption bug fixed alongside this,
    // a separate, structural blind spot in "closed" state affecting every long-running project. Walks pages
    // until GitHub returns a short page (< 100 = last page). If the budget guard denies a later page mid-walk,
    // returns what was already fetched instead of discarding it - losing page 1's data over a budget cap on
    // page 3 would be a worse regression than the flat truncation this replaces.
    /**
     * One listing per repository and state at a time (Charter invariant 10, and rule 8.17 on shared
     * capacity).
     *
     * <p>The pull request list is one fact about one repository, and the schedulers that need it run
     * concurrently - measured on the live circuit, AUTOMERGE cycles on three different scheduling threads
     * at once, and `GET /repos/.../pulls` as the largest attributable spend of the window at 52 calls while
     * the token's hourly limit sat exhausted and every merge cycle was skipped. The limit is GitHub's and
     * not ours to raise; what is ours is not spending it several times over on the same answer.
     *
     * <p>Nothing is retained once the fetch ends, so this cannot serve a membership that has already
     * changed - the reason the `open` state is deliberately excluded from the incremental watermark below.
     * A caller arriving while a listing is in flight receives that listing's answer, which is newer than
     * the one it would have started for itself.
     */
    private java.util.List<GitHubPullRequest> fetchPullRequests(RepoRef repoRef, String state, String token) throws Exception {
        return sharingOneInFlight(cacheKey(repoRef, state),
                () -> fetchPullRequestsUncoordinated(repoRef, state, token));
    }

    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<?>>
            listingsInFlight = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Runs {@code work} once for a key while callers arriving during it share its answer.
     *
     * <p>Nothing is retained once the work ends, so a caller can never be handed a listing from a state the
     * repository has already left - which is what makes this safe for the `open` state, deliberately
     * excluded from the incremental watermark because its membership shrinks.
     */
    @SuppressWarnings("unchecked")
    <T> T sharingOneInFlight(String key, java.util.concurrent.Callable<T> work) throws Exception {
        java.util.concurrent.CompletableFuture<T> mine = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<?> running = listingsInFlight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return (T) running.join();
            } catch (java.util.concurrent.CompletionException theirFailure) {
                // Their failure is not this caller's answer - ask for ourselves instead of inheriting it.
                return work.call();
            }
        }
        try {
            T answer = work.call();
            mine.complete(answer);
            return answer;
        } catch (Exception e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            listingsInFlight.remove(key, mine);
        }
    }

    private java.util.List<GitHubPullRequest> fetchPullRequestsUncoordinated(RepoRef repoRef, String state, String token) throws Exception {
        java.util.List<GitHubPullRequest> result = new java.util.ArrayList<>();
        boolean incremental = membershipOnlyGrows(state);
        Instant watermark = incremental ? prListWatermark.get(cacheKey(repoRef, state)) : null;
        Instant highestSeen = null;
        boolean reachedWatermark = false;
        boolean truncatedByBudget = false;
        int page = 1;
        int maxPages = 10;
        while (page <= maxPages) {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/pulls?state="
                    + encode(state) + "&sort=updated&direction=desc&per_page=100&page=" + page;
            HttpRequest request = baseRequest(path, token).GET().build();
            HttpResponse<String> response;
            try {
                response = sendGitHub(request);
            } catch (IllegalStateException budgetDenied) {
                if (page == 1) {
                    throw budgetDenied;
                }
                log.warn("GitHub PR pagination stopped early for {}/{} state={} page={}: {}",
                        repoRef.owner(), repoRef.repo(), state, page, budgetDenied.getMessage());
                truncatedByBudget = true;
                break;
            }
            if (response.statusCode() != 200) {
                log.warn("GitHub PR lookup failed for {}/{} state={} page={}: status={} body={}",
                        repoRef.owner(), repoRef.repo(), state, page, response.statusCode(), preview(response.body()));
                if (page == 1) {
                    throw new IllegalStateException("GitHub returned HTTP " + response.statusCode() + " for pull request list");
                }
                break;
            }

            JsonNode prs = objectMapper.readTree(response.body());
            if (!prs.isArray() || prs.isEmpty()) {
                break;
            }

            for (JsonNode pr : prs) {
                Instant updatedAt = parsePrTimestamp(pr, "updated_at");
                if (alreadySeen(updatedAt, watermark)) {
                    // Everything from here on was already seen: the walk is newest-updated-first.
                    reachedWatermark = true;
                    break;
                }
                if (updatedAt != null && (highestSeen == null || updatedAt.isAfter(highestSeen))) {
                    highestSeen = updatedAt;
                }
                result.add(new GitHubPullRequest(
                        pr.path("html_url").asText(""),
                        pr.path("number").asInt(),
                        pr.path("title").asText(""),
                        pr.path("head").path("ref").asText(""),
                        pr.path("user").path("login").asText(""),
                        pr.hasNonNull("merged_at"),
                        pr.path("base").path("ref").asText(""),
                        "closed".equals(pr.path("state").asText("")),
                        parsePrCreatedAt(pr)
                ));
            }
            if (reachedWatermark || prs.size() < 100) {
                break;
            }
            page++;
        }

        // The mark advances only from GitHub's own updated_at values - never from the act of walking (model
        // rule 8.5). It is written only when the walk was not cut short by the budget guard: a partial walk
        // has not seen everything above the old mark, and moving it then would hide those pull requests for
        // good.
        if (!incremental) {
            // Membership shrinks here, so nothing may be carried over: a pull request that left this state
            // must leave the answer with it.
            return List.copyOf(result);
        }
        String key = cacheKey(repoRef, state);
        List<GitHubPullRequest> merged = mergeWithCached(prListCache.get(key), result);
        if (!truncatedByBudget && highestSeen != null) {
            prListWatermark.put(key, highestSeen);
        }
        prListCache.put(key, merged);
        return merged;
    }

    /**
     * Whether this state's membership only ever grows, which is the precondition for walking it against a
     * mark at all (model rule 8.5, and rule 8.6: what left the set must leave the answer).
     *
     * <p>`closed` only grows - a closed pull request does not reopen itself, and its history is what made
     * the walk expensive. `open` SHRINKS: every merge and every close removes an element. Caching it kept
     * dead entries alive, and that is not hypothetical - measured on the live circuit 2026-08-30 18:50,
     * within an hour of the mark being deployed: PR #496 was closed without merge at 18:50:15 and the sweep
     * went on reporting it as "clean open" at 18:50:22 and every minute after. An open list is also cheap by
     * construction - it is the work in flight, one page.
     */
    static boolean membershipOnlyGrows(String state) {
        return "closed".equalsIgnoreCase(state);
    }

    /**
     * The pull-request list of one repository and state, kept across calls so a walk only pays for what
     * changed (model rule 8.5, monotone mark).
     *
     * <p>Measured on the live circuit 2026-08-30: this listing was 849 of 1173 accounted GitHub calls -
     * 72% of the hourly window - and exhausted the whole 5000-request budget twice in one hour, each time
     * freezing the project in GITHUB_RATE_LIMITED, which denies every operational action there is. The walk
     * re-read the repository's entire closed history on every invocation, and four call sites invoke it.
     *
     * <p>Keyed by repository and state because those are different lists; entries are replaced by pull
     * request number, so a pull request that changed is updated rather than duplicated.
     */
    private final java.util.Map<String, List<GitHubPullRequest>> prListCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Instant> prListWatermark = new java.util.concurrent.ConcurrentHashMap<>();

    private static String cacheKey(RepoRef repoRef, String state) {
        return repoRef.owner() + "/" + repoRef.repo() + "#" + state;
    }

    /**
     * Whether the walk has reached work it has already accounted for (model rule 8.5).
     *
     * <p>A pull request with no {@code updated_at} is NEVER treated as seen: nothing is established about
     * it, and dropping what is merely unknown is what rule 8.6's second line forbids. The comparison is
     * non-strict on purpose - a pull request updated exactly at the mark was in the previous walk.
     */
    static boolean alreadySeen(Instant updatedAt, Instant watermark) {
        return watermark != null && updatedAt != null && !updatedAt.isAfter(watermark);
    }

    static List<GitHubPullRequest> mergeWithCached(List<GitHubPullRequest> cached, List<GitHubPullRequest> fresh) {
        if (cached == null || cached.isEmpty()) {
            return List.copyOf(fresh);
        }
        java.util.Map<Integer, GitHubPullRequest> byNumber = new java.util.LinkedHashMap<>();
        for (GitHubPullRequest pr : fresh) {
            byNumber.put(pr.number(), pr);
        }
        for (GitHubPullRequest pr : cached) {
            byNumber.putIfAbsent(pr.number(), pr);
        }
        return List.copyOf(byNumber.values());
    }

    /** GitHub ISO-8601 timestamp, tolerant of a missing or malformed value. */
    static Instant parsePrTimestamp(JsonNode pr, String field) {
        String raw = pr.path(field).asText("");
        if (raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private PullRequestCloseResult closePullRequest(RepoRef repoRef,
                                                   GitHubPullRequest pullRequest,
                                                   String token,
                                                   String reason) throws Exception {
        String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/pulls/" + pullRequest.number();
        String body = "{\"state\":\"closed\"}";
        HttpRequest request = baseRequest(path, token)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = sendGitHub(request);
        if (response.statusCode() >= 200 && response.statusCode() < 300) {
            if (reason != null && !reason.isBlank()) {
                postPullRequestCommentBestEffort(repoRef, pullRequest.number(), token, reason);
            }
            log.info("Closed GitHub PR {} for {}/{} as WIP cleanup. reason={}",
                    pullRequest.url(), repoRef.owner(), repoRef.repo(), reason);
            return new PullRequestCloseResult(
                    pullRequest.number(),
                    pullRequest.url(),
                    "closed",
                    response.statusCode(),
                    "Closed as explicit operator WIP cleanup."
            );
        }
        log.warn("GitHub PR close failed for {}: status={} body={}",
                pullRequest.url(), response.statusCode(), preview(response.body()));
        return new PullRequestCloseResult(
                pullRequest.number(),
                pullRequest.url(),
                "failed",
                response.statusCode(),
                preview(response.body())
        );
    }

    private void postPullRequestCommentBestEffort(RepoRef repoRef,
                                                  int pullNumber,
                                                  String token,
                                                  String reason) {
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/issues/" + pullNumber + "/comments";
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("body", reason);
            HttpRequest commentReq = baseRequest(path, token)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> commentResp = sendGitHub(commentReq);
            if (commentResp.statusCode() < 200 || commentResp.statusCode() >= 300) {
                log.debug("Could not post close comment on PR #{}: status={}", pullNumber, commentResp.statusCode());
            }
        } catch (Exception e) {
            log.debug("Could not post close comment on PR #{}: {}", pullNumber, e.getMessage());
        }
    }

    /**
     * Automatically syncs .github/workflows/ci.yml to JDK 17 Temurin matching pom.xml and Docker.
     */
    public boolean syncCiWorkflow(ProjectEntity project) {
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) return false;
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) return false;
        RepoRef repoRef = repoRef(project);
        if (repoRef == null) return false;

        java.util.Optional<String> detectedJavaVersion = detectJavaVersionFromPom(repoRef, token);
        if (detectedJavaVersion.isEmpty()) {
            log.info("[CI-SYNC] Skipping Java CI sync for {}/{}: pom.xml not present (preserving multi-stack workflow)",
                    repoRef.owner(), repoRef.repo());
            return false;
        }
        String javaVersion = detectedJavaVersion.get();
        String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/contents/.github/workflows/ci.yml";
        String ciYaml = """
                name: CI

                on:
                  pull_request:
                    types: [opened, synchronize, reopened]
                  push:
                    branches:
                      - main

                jobs:
                  backend-verification:
                    name: Backend Verification
                    runs-on: ubuntu-latest
                    steps:
                      - name: Checkout code
                        uses: actions/checkout@v4

                      - name: Set up JDK %s
                        uses: actions/setup-java@v4
                        with:
                          distribution: 'temurin'
                          java-version: '%s'

                      - name: Run Maven tests
                        run: mvn clean test
                """.formatted(javaVersion, javaVersion);

        try {
            HttpRequest getReq = baseRequest(path, token).GET().build();
            HttpResponse<String> getRes = sendGitHub(getReq);
            String sha = null;
            if (getRes.statusCode() == 200) {
                JsonNode json = objectMapper.readTree(getRes.body());
                sha = json.path("sha").asText(null);
                String existingContent = new String(
                        java.util.Base64.getMimeDecoder().decode(json.path("content").asText("")),
                        StandardCharsets.UTF_8);
                if (ciYaml.equals(existingContent)) {
                    log.debug("[CI-SYNC] .github/workflows/ci.yml already aligned to Java {} Temurin for {}/{}",
                            javaVersion, repoRef.owner(), repoRef.repo());
                    return true;
                }
            }
            ObjectNode body = objectMapper.createObjectNode();
            body.put("message", "fix(ci): align GitHub Actions Java version to " + javaVersion + " Temurin matching pom.xml");
            body.put("content", java.util.Base64.getEncoder().encodeToString(ciYaml.getBytes(StandardCharsets.UTF_8)));
            if (sha != null) {
                body.put("sha", sha);
            }

            HttpRequest putReq = baseRequest(path, token)
                    .method("PUT", HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> putRes = sendGitHub(putReq);
            if (putRes.statusCode() >= 200 && putRes.statusCode() < 300) {
                log.info("[CI-SYNC] Successfully synced .github/workflows/ci.yml to Java {} Temurin for {}/{}", javaVersion, repoRef.owner(), repoRef.repo());
                return true;
            }
        } catch (Exception e) {
            log.warn("[CI-SYNC] Could not sync ci.yml for project {}: {}", project.getId(), e.getMessage());
        }
        return false;
    }

    /**
     * Deletes a single file at `path` from the repo's default branch (main), if it exists. Reads the
     * current blob sha first (GitHub's contents-delete API requires it), then deletes. A 404 on the
     * initial read (file already gone) is treated as success. Used to clean up rejected design draft
     * commits - a plain forward commit, never a history rewrite.
     */
    public boolean deleteFile(ProjectEntity project, String path, String commitMessage) {
        if (project == null || path == null || path.isBlank()) {
            return false;
        }
        if (!settingsService.effectiveBoolean("github_enabled")) {
            return false;
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return false;
        }
        RepoRef repoRef = repoRef(project);
        try {
            String urlPath = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/contents/" + encodePath(path);
            HttpRequest getRequest = baseRequest(urlPath, token).GET().build();
            HttpResponse<String> getResponse = sendGitHub(getRequest);
            if (getResponse.statusCode() == 404) {
                return true;
            }
            if (getResponse.statusCode() != 200) {
                log.warn("GitHub delete-file: could not read sha for {}/{} path={}: status={} body={}",
                        repoRef.owner(), repoRef.repo(), path, getResponse.statusCode(), preview(getResponse.body()));
                return false;
            }
            String sha = objectMapper.readTree(getResponse.body()).path("sha").asText("");
            if (sha.isBlank()) {
                return false;
            }
            var body = objectMapper.createObjectNode();
            body.put("message", commitMessage);
            body.put("sha", sha);
            HttpRequest deleteRequest = baseRequest(urlPath, token)
                    .method("DELETE", HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> deleteResponse = sendGitHub(deleteRequest);
            if (deleteResponse.statusCode() == 200 || deleteResponse.statusCode() == 201) {
                return true;
            }
            log.warn("GitHub delete-file failed for {}/{} path={}: status={} body={}",
                    repoRef.owner(), repoRef.repo(), path, deleteResponse.statusCode(), preview(deleteResponse.body()));
        } catch (Exception e) {
            log.warn("Could not delete file {} for project {}: {}", path, project.getId(), e.getMessage());
        }
        return false;
    }

    private HttpRequest.Builder baseRequest(String path, String token) {
        return HttpRequest.newBuilder(URI.create(githubConfig.getApiBaseUrl().replaceAll("/+$", "") + path))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json")
                .header("Content-Type", "application/json")
                .header("X-GitHub-Api-Version", "2022-11-28");
    }

    private HttpResponse<String> sendGitHub(HttpRequest request) throws java.io.IOException, InterruptedException {
        String operation = request.method() + " " + request.uri().getRawPath();
        if (request.uri().getRawQuery() != null) {
            operation += "?" + request.uri().getRawQuery();
        }
        String token = request.headers().firstValue("Authorization").orElse(null);
        GitHubApiBudgetService.GuardDecision guard = githubApiBudgetService.guard(token, operation);
        if (!guard.allowed()) {
            throw new IllegalStateException(guard.reason());
        }
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        githubApiBudgetService.recordResponse(token, operation, response);
        return response;
    }

    private RepoRef repoRef(ProjectEntity project) {
        String repositoryUrl = project.getRepositoryUrl();
        if (repositoryUrl != null && repositoryUrl.startsWith("https://github.com/")) {
            String clean = repositoryUrl.replace("https://github.com/", "").replaceAll("/+$", "");
            String[] parts = clean.split("/");
            if (parts.length >= 2) {
                return new RepoRef(parts[0], parts[1]);
            }
        }
        return new RepoRef(githubConfig.getOrganization(), project.getRepositoryName());
    }

    private java.util.Optional<String> detectJavaVersionFromPom(RepoRef repoRef, String token) {
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/contents/pom.xml";
            HttpRequest getReq = baseRequest(path, token).GET().build();
            HttpResponse<String> getRes = sendGitHub(getReq);
            if (getRes.statusCode() != 200) {
                return java.util.Optional.empty();
            }
            JsonNode json = objectMapper.readTree(getRes.body());
            String base64Content = json.path("content").asText("");
            String pomXml = new String(java.util.Base64.getMimeDecoder().decode(base64Content), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("<(?:java\\.version|maven\\.compiler\\.release|maven\\.compiler\\.target)>\\s*(\\d+)\\s*</").matcher(pomXml);
            if (m.find()) {
                String ver = m.group(1);
                log.info("[CI-SYNC] Detected Java version {} from pom.xml for {}/{}", ver, repoRef.owner(), repoRef.repo());
                return java.util.Optional.of(ver);
            }
            return java.util.Optional.of("17");
        } catch (Exception e) {
            log.warn("[CI-SYNC] Failed to inspect pom.xml for {}/{}: {}", repoRef.owner(), repoRef.repo(), e.getMessage());
            return java.util.Optional.empty();
        }
    }

    private String sessionToken(String externalSessionId) {
        return extractCanonicalSessionToken(externalSessionId);
    }

    public static String extractCanonicalSessionToken(String externalSessionId) {
        if (externalSessionId == null || externalSessionId.isBlank()) {
            return "";
        }
        String trimmed = externalSessionId.trim();
        if (trimmed.startsWith("sessions/")) {
            return trimmed.substring("sessions/".length());
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("local-agy-")) {
            return trimmed.substring("local-agy-".length());
        }
        if (lower.startsWith("deepseek-")) {
            return trimmed.substring("deepseek-".length());
        }
        if (lower.startsWith("sovereign-")) {
            return trimmed.substring("sovereign-".length());
        }
        return trimmed;
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String encodePath(String path) {
        return java.util.Arrays.stream(path.split("/"))
                .map(this::encode)
                .reduce((a, b) -> a + "/" + b)
                .orElse("");
    }

    private String preview(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= 300 ? body : body.substring(0, 300);
    }

    private record RepoRef(String owner, String repo) {}

    // closed (2026-07-24): distinguishes "closed without merging" (state=closed, merged=false) from "still
    // open, being worked on" - previously indistinguishable, causing AutoMergeService to retry merging a
    // manually-closed PR forever (confirmed live: PR#57, closed by the operator, kept getting a 405 "not
    // mergeable" retry every ~60s since nothing ever told the review polling loop the PR was dead).
    public record GitHubPullRequest(String url, int number, String title, String headRef, String author, boolean merged, String baseRef, boolean closed, Instant createdAt) {}

    /**
     * Parses GitHub's ISO-8601 created_at timestamp, tolerant of a missing/malformed value - real evidence
     * of a PR's age when present, never a reason to fail the whole PR fetch when absent (2026-07-31).
     */
    private static Instant parsePrCreatedAt(JsonNode pr) {
        String raw = pr.path("created_at").asText("");
        if (raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * `mergeable`: null while GitHub is still computing it asynchronously (this is the normal state for a
     * few seconds right after any push to the branch), true/false once computed. `mergeStateStatus`: GitHub's
     * own richer status ("clean", "dirty", "unknown", "blocked", ...).
     */
    public record MergeableState(Boolean mergeable, String mergeStateStatus) {}

    /**
     * Operator directive 2026-07-24 (live incident): right after this service's own trivial-conflict fast
     * path pushes a commit resolving a `.gitignore`/`.eneik/*` conflict, GitHub has not yet finished
     * recomputing `mergeable` for that PR - it stays null/"unknown" for some seconds. The next scheduled
     * tick's merge attempt used to fire blind into this window, get a stale 405, and count it as a real
     * failed resolution attempt - three of those in the ~2 minutes it took GitHub to catch up burned the
     * whole 3-attempt budget and re-escalated a PR that had ZERO real conflicts left (confirmed via local
     * `git merge-tree` against the same commit). This lets a caller check the real, current state first and
     * skip an attempt entirely while GitHub is still computing, instead of spending one of the 3 tries on
     * a race it can never win.
     */
    public Optional<MergeableState> mergeableState(ProjectEntity project, int pullNumber) {
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/pulls/" + pullNumber;
            HttpRequest request = baseRequest(path, token).GET().build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            JsonNode pr = objectMapper.readTree(response.body());
            Boolean mergeable = pr.hasNonNull("mergeable") ? pr.path("mergeable").asBoolean() : null;
            String mergeStateStatus = pr.path("mergeable_state").asText(null);
            return Optional.of(new MergeableState(mergeable, mergeStateStatus));
        } catch (Exception e) {
            log.warn("Could not fetch mergeable state for PR #{} for project {}: {}", pullNumber, project.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    public record PullRequestCreationFailure(int statusCode, String body, boolean noHistoryInCommon) {
        public String summary() {
            return "HTTP " + statusCode
                    + (noHistoryInCommon ? " (no history in common with base)" : "")
                    + (body != null && !body.isBlank() ? ": " + body : "");
        }
    }

    private final ThreadLocal<PullRequestCreationFailure> lastCreatePrFailure = new ThreadLocal<>();

    public Optional<PullRequestCreationFailure> lastCreatePullRequestFailure() {
        return Optional.ofNullable(lastCreatePrFailure.get());
    }

    /**
     * Opens a real PR head-&gt;base with no Jules session involved - used for feature-thread closeout
     * (AutoMergeService.closeOutReadyFeatureThreads), where the "task" is folding an already-reviewed
     * accumulation branch back into main, not a fresh piece of work.
     */
    public Optional<GitHubPullRequest> createPullRequest(ProjectEntity project, String head, String base,
            String title, String body) {
        lastCreatePrFailure.remove();
        if (project == null || head == null || head.isBlank() || base == null || base.isBlank()
                || !settingsService.effectiveBoolean("github_enabled")) {
            return Optional.empty();
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RepoRef repoRef = repoRef(project);
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/pulls";
            String safeTitle = title == null ? "feat: update" : (title.length() > 240 ? title.substring(0, 237) + "..." : title);
            String safeBody = body == null ? "" : (body.length() > 60000 ? body.substring(0, 60000) + "\n\n...[truncated for GitHub 65536 char limit]" : body);
            var bodyNode = objectMapper.createObjectNode();
            bodyNode.put("title", safeTitle);
            bodyNode.put("head", head);
            bodyNode.put("base", base);
            bodyNode.put("body", safeBody);
            HttpRequest request = baseRequest(path, token)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(bodyNode)))
                    .build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() == 201) {
                if (project.getId() != null) {
                    projectSnapshotCache.remove(project.getId());
                }
                JsonNode pr = objectMapper.readTree(response.body());
                return Optional.of(new GitHubPullRequest(
                        pr.path("html_url").asText(""), pr.path("number").asInt(), pr.path("title").asText(""),
                        pr.path("head").path("ref").asText(""), pr.path("user").path("login").asText(""),
                        pr.hasNonNull("merged_at"), pr.path("base").path("ref").asText(""),
                        "closed".equals(pr.path("state").asText("")), parsePrCreatedAt(pr)));
            }
            String bodyPreview = preview(response.body());
            boolean noCommonHistory = response.statusCode() == 422
                    && response.body() != null
                    && response.body().toLowerCase(java.util.Locale.ROOT).contains("no history in common");
            lastCreatePrFailure.set(new PullRequestCreationFailure(response.statusCode(), bodyPreview, noCommonHistory));
            // 422 "No commits between base and head" is a real, expected outcome when the thread branch has
            // already fully landed elsewhere or has nothing new relative to base - not an error to retry loudly.
            log.warn("GitHub create-PR failed for {}/{} head={} base={}: status={} body={}",
                    repoRef.owner(), repoRef.repo(), head, base, response.statusCode(), bodyPreview);
        } catch (Exception e) {
            lastCreatePrFailure.set(new PullRequestCreationFailure(0, e.getMessage(), false));
            log.warn("Could not create PR {}->{} for project {}: {}", head, base, project.getId(), e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * Raw "click the merge button" call, extracted so both AutoMergeService.executeMerge's own inline PUT
     * and the feature-thread closeout job (which has no PrReviewEntity/session to hang side effects off)
     * can share it. Deliberately has no side effects of its own (no branch cleanup, no conflict handling,
     * no status writes) - callers own all of that, matching how executeMerge's inline version already works.
     */
    /**
     * Titles an agent uses when it is reporting that it will NOT do the work rather than describing a
     * change. Same expression as AutoMergeService.BLOCKER_PR_TITLE, deliberately duplicated here rather
     * than shared: this class must not depend on AutoMergeService (that would be a cycle), and a merge
     * guard that can be disabled by a refactor somewhere else is not a guard.
     */
    private static final java.util.regex.Pattern BLOCKER_PR_TITLE = java.util.regex.Pattern.compile(
            "(?i)(^|\\W)(blocker|halt|contradiction|blocked by|cannot proceed)(\\W|$)");

    // Prescription 18 (TRUTH_STATUS_TABLE / D012): Injected via primary constructor.
    // In production, CodeChangeClassifier is mandatory for file-writing sites.
    private com.eneik.production.services.CodeChangeClassifier codeChangeClassifier;

    public void setCodeChangeClassifier(com.eneik.production.services.CodeChangeClassifier codeChangeClassifier) {
        if (codeChangeClassifier == null) {
            throw new IllegalArgumentException("CodeChangeClassifier cannot be null (Prescription 18: TRUTH_STATUS_TABLE / D012)");
        }
        this.codeChangeClassifier = codeChangeClassifier;
    }

    public com.eneik.production.services.CodeChangeClassifier getCodeChangeClassifier() {
        return this.codeChangeClassifier;
    }

    /**
     * The merge-time poka-yoke, applied where a merge actually happens rather than at one of its callers.
     *
     * <p>Live incident, 2026-08-28. The same check already existed in AutoMergeService.executeMerge and
     * still failed to stop PR #319/#320 ("Blocker: Architectural contradiction in Brief 2", one changed
     * file: {@code _temp_submit.sh}) from reaching eneikdru/test-fiftieth's main branch - because those
     * merged through mergeRecordPullRequest, one of nine merge paths, none of which passed through
     * executeMerge. Guarding one caller closes one path; guarding the two methods that issue the actual
     * PUT .../merge closes all of them, and stays closed when a tenth caller appears.
     *
     * <p>It also verifies an assumption this class previously only asserted in a comment - "record PRs
     * carry exactly one .eneik/*.json file by construction, never product code". PR #320 is the
     * counterexample: nothing enforced it.
     *
     * <p>Fail-open by design: no token, no readable diff, or no classifier means this declines to judge
     * and the merge proceeds. A guard that refuses when it cannot see would strand legitimate work, which
     * is the more expensive error - see CodeChangeClassifier's own doc on that trade-off.
     */
    private boolean refusedByFactoryPokaYoke(ProjectEntity project, int pullNumber, String prTitle) {
        if (project == null) {
            return false;
        }
        if (codeChangeClassifier == null) {
            log.warn("Merge-time poka-yoke: CodeChangeClassifier is missing (status: UNVERIFIED) - fail-open by design, merge proceeds (Prescription 18: TRUTH_STATUS_TABLE / D012)");
            return false;
        }
        String title = prTitle == null ? "" : prTitle;
        boolean blockerTitle = BLOCKER_PR_TITLE.matcher(title).find();

        java.util.List<String> contamination = new java.util.ArrayList<>();
        try {
            String diff = fetchDiffText(project, pullNumber).orElse(null);
            if (diff != null) {
                for (String path : changedFilePathsFromDiff(diff)) {
                    if (codeChangeClassifier.isFactoryArtifact(path)) {
                        contamination.add(path);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Poka-yoke could not read the diff of PR #{} for project {}: {}; allowing the merge "
                    + "rather than blocking on ignorance", pullNumber, project.getId(), e.getMessage());
        }

        if (contamination.isEmpty() && !blockerTitle) {
            return false;
        }
        String reason = contamination.isEmpty()
                ? "Blocker PR refused at the merge point: the title announces a refusal, not a change: " + title
                : "REJECTED_METADATA_CONTAMINATION: PR carries factory metalanguage (L_factory) files: " + contamination;
        log.warn("POKA-YOKE REFUSE: PR #{} in project {} will NOT be merged - {}",
                pullNumber, project.getId(), reason);
        try {
            fetchPullRequestByNumber(project, pullNumber)
                    .ifPresent(pr -> closeSinglePullRequest(project, pr, reason));
        } catch (Exception e) {
            log.warn("Poka-yoke refused PR #{} but could not close it: {}", pullNumber, e.getMessage());
        }
        return true;
    }

    public boolean mergePullRequest(ProjectEntity project, int pullNumber) {
        if (project == null || !settingsService.effectiveBoolean("github_enabled")) {
            return false;
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return false;
        }
        if (refusedByFactoryPokaYoke(project, pullNumber,
                fetchPullRequestByNumber(project, pullNumber).map(GitHubPullRequest::title).orElse(""))) {
            return false;
        }
        RepoRef repoRef = repoRef(project);
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/pulls/" + pullNumber + "/merge";
            HttpRequest request = baseRequest(path, token).PUT(HttpRequest.BodyPublishers.ofString("{}")).build();
            HttpResponse<String> response = sendGitHub(request);
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return true;
            }
            log.warn("GitHub merge failed for PR #{} in {}/{}: status={} body={}",
                    pullNumber, repoRef.owner(), repoRef.repo(), response.statusCode(), preview(response.body()));
        } catch (Exception e) {
            log.warn("Could not merge PR #{} for project {}: {}", pullNumber, project.getId(), e.getMessage());
        }
        return false;
    }

    public enum MergeBranchResult { MERGED, UP_TO_DATE, CONFLICT, ERROR, SKIPPED }

    /**
     * `POST /repos/{owner}/{repo}/merges` - GitHub's plain "merge a branch" endpoint (distinct from the
     * Pulls "merge a pull request" one above): creates a real merge commit combining `head` into `base` and
     * moves `base`'s ref forward, with no PR involved at all. Used to keep an still-open feature-thread
     * branch from drifting far from main while work on it is ongoing (AutoMergeService.
     * closeOutReadyFeatureThreads calls this every tick with base=thread branch, head="main") - continuous
     * drift-prevention, not the eventual thread-&gt;main closeout itself (that goes through a real
     * reviewable PR via createPullRequest/mergePullRequest above).
     */
    public MergeBranchResult mergeBranch(ProjectEntity project, String base, String head, String commitMessage) {
        if (project == null || base == null || base.isBlank() || head == null || head.isBlank()
                || !settingsService.effectiveBoolean("github_enabled")) {
            return MergeBranchResult.SKIPPED;
        }
        String token = settingsService.effectiveValue("github_token");
        if (token == null || token.isBlank()) {
            return MergeBranchResult.SKIPPED;
        }
        RepoRef repoRef = repoRef(project);
        try {
            String path = "/repos/" + encode(repoRef.owner()) + "/" + encode(repoRef.repo()) + "/merges";
            var body = objectMapper.createObjectNode();
            body.put("base", base);
            body.put("head", head);
            body.put("commit_message", commitMessage == null ? "" : commitMessage);
            HttpRequest request = baseRequest(path, token)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = sendGitHub(request);
            return switch (response.statusCode()) {
                case 201 -> MergeBranchResult.MERGED;
                case 204 -> MergeBranchResult.UP_TO_DATE;
                case 409 -> MergeBranchResult.CONFLICT;
                default -> {
                    log.warn("GitHub branch-merge failed base={} head={} for {}/{}: status={} body={}",
                            base, head, repoRef.owner(), repoRef.repo(), response.statusCode(), preview(response.body()));
                    yield MergeBranchResult.ERROR;
                }
            };
        } catch (Exception e) {
            log.warn("Could not merge branch {} into {} for project {}: {}", head, base, project.getId(), e.getMessage());
            return MergeBranchResult.ERROR;
        }
    }

    public record PullRequestChecks(boolean available, boolean successful, String status, String detail) {
        static PullRequestChecks unavailable(String detail) {
            return new PullRequestChecks(false, false, "unavailable", detail == null ? "Unknown GitHub error" : detail);
        }
    }

    public record PullRequestCloseResult(
            int number,
            String url,
            String status,
            int statusCode,
            String message
    ) {}

    public record PullRequestCloseReport(
            boolean available,
            String owner,
            String repo,
            int requested,
            long closed,
            List<PullRequestCloseResult> results,
            String error
    ) {
        static PullRequestCloseReport unavailable(String owner, String repo, String error) {
            return new PullRequestCloseReport(false, owner, repo, 0, 0, List.of(), error);
        }
    }

    public record PullRequestSnapshot(
            boolean available,
            String owner,
            String repo,
            java.util.List<GitHubPullRequest> open,
            java.util.List<GitHubPullRequest> closed,
            String error
    ) {
        public long closedUnmergedCount() {
            return closed == null ? 0 : closed.stream().filter(pr -> !pr.merged()).count();
        }

        static PullRequestSnapshot unavailable(String owner, String repo, String error) {
            return new PullRequestSnapshot(false, owner, repo, java.util.List.of(), java.util.List.of(), error);
        }
    }
}
