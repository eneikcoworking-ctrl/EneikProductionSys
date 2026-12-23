package com.eneik.production.services.worker.worktree;

import com.eneik.production.models.persistence.TaskEntity;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Joseph Raz's Deontic Exclusionary Reason Enforcer (D006: PROHIBITION_AS_CODE).
 * Physical pre-commit interceptor: audits 'git status --porcelain' before any commit.
 * Enforces F_actual ⊆ task.fileScope with instantaneous deterministic rollback.
 */
@Component
public class FileScopeEnforcer {

    private static final Logger log = LoggerFactory.getLogger(FileScopeEnforcer.class);
    private static final Pattern ASSERTION_OR_TEST_DECL_PATTERN = Pattern.compile(
            "(?:\\bassert[A-Za-z0-9_]*\\s*\\(|\\bAssertions\\.|\\bassertThat\\s*\\(|\\bfail\\s*\\(|\\bverify\\s*\\("
                    + "|@Test\\b|@ParameterizedTest\\b"
                    + "|^assert\\b|\\bself\\.assert[A-Za-z0-9_]*\\s*\\(|\\bpytest\\.raises\\b|\\bpytest\\.fail\\b|^def\\s+test_[A-Za-z0-9_]*\\s*\\("
                    + "|\\bexpect\\s*\\(|\\.(?:toBe|toEqual|toStrictEqual|toContain|toThrow|toMatch|toHaveLength|toHaveBeenCalled)\\s*\\(|^(?:it|test|describe)\\s*\\()");
    private static final Pattern TEST_SKIP_DIRECTIVE_PATTERN = Pattern.compile(
            "(?:@Disabled\\b|@Ignore\\b|@pytest\\.mark\\.skip\\b|@pytest\\.mark\\.xfail\\b|\\bpytest\\.skip\\s*\\("
                    + "|@unittest\\.skip\\b|\\bself\\.skipTest\\s*\\(|\\b(?:it|test|describe)\\.skip\\s*\\(|\\b(?:xit|xtest|xdescribe)\\s*\\()");
    private final ObjectMapper objectMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.services.settings.SystemSettingsService settingsService;

    public FileScopeEnforcer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public FileScopeEnforcer() {
        this(new ObjectMapper());
    }

    public void setSettingsService(com.eneik.production.services.settings.SystemSettingsService settingsService) {
        this.settingsService = settingsService;
    }

    /**
     * Parses declared scope from TaskEntity.fileScope (JSON array or delimited string).
     */
    public List<String> parseDeclaredScope(String rawScope) {
        if (rawScope == null || rawScope.isBlank()) {
            return Collections.emptyList();
        }
        String trimmed = rawScope.trim();
        if (trimmed.startsWith("[")) {
            try {
                List<String> list = objectMapper.readValue(trimmed, new TypeReference<List<String>>() {});
                return list.stream().map(this::normalizePath).toList();
            } catch (Exception e) {
                log.warn("Failed to parse fileScope as JSON array, falling back to split: {}", rawScope);
            }
        }
        // Fallback: split by comma or newline
        String[] parts = trimmed.split("[,\\n]+");
        List<String> result = new ArrayList<>();
        for (String part : parts) {
            String clean = part.trim().replace("\"", "").replace("'", "");
            if (!clean.isBlank()) {
                result.add(normalizePath(clean));
            }
        }
        return result;
    }

    /**
     * Checks if actual modified files are a subset of declared scope.
     * Returns list of violating files (empty if fully compliant).
     */
    public List<String> findViolations(List<String> actualModifiedFiles, List<String> declaredScope) {
        if (actualModifiedFiles == null || actualModifiedFiles.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> declaredSet = new HashSet<>(declaredScope.stream().map(this::normalizePath).toList());
        List<String> violations = new ArrayList<>();

        for (String actual : actualModifiedFiles) {
            String norm = normalizePath(actual);
            if (!isCovered(norm, declaredSet)) {
                violations.add(actual);
            }
        }
        return violations;
    }

    private boolean isCovered(String path, Set<String> declaredSet) {
        if (declaredSet.contains(path)) {
            return true;
        }
        // Check directory matching if declared scope contains directory path ending with / or /*
        for (String declared : declaredSet) {
            if (declared.endsWith("/*") && path.startsWith(declared.substring(0, declared.length() - 1))) {
                return true;
            }
            if (declared.endsWith("/") && path.startsWith(declared)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Audits the physical git worktree via 'git status --porcelain'.
     * If any unauthorized file was modified/created, executes 'git reset --hard' and rolls back.
     */
    public void enforce(Path worktreePath, TaskEntity task) {
        enforce(worktreePath, task, parseDeclaredScope(task != null ? task.getFileScope() : null));
    }

    /**
     * Audits the physical git worktree against an explicit effective declared scope (e.g., expanded
     * during bounded greenfield retry without mutating {@link TaskEntity#getFileScope()}).
     */
    public void enforce(Path worktreePath, TaskEntity task, List<String> effectiveDeclaredScope) {
        List<String> declaredScope = new ArrayList<>(effectiveDeclaredScope != null ? effectiveDeclaredScope : List.of());
        if (task != null && (task.isWishlistCompiler() || task.isCarrier())) {
            declaredScope.add(".eneik/");
            declaredScope.add(".eneik/*");
            if (task.getPayload() != null && task.getPayload().has("taskPlanPath")) {
                declaredScope.add(normalizePath(task.getPayload().get("taskPlanPath").asText()));
            }
        }
        List<String> actualModifiedFiles = readGitStatusPorcelain(worktreePath);

        // Mechanism #13 (4C, Raz Deontic Gate D006): Unconditionally prohibit modifying externally owned UI
        // files (e.g. src/main/resources/static/index.html owned by aesthetic-master), even if listed in
        // task.fileScope or if task.fileScope is empty.
        if (task != null && com.eneik.production.services.settings.SystemSettingsService.isExternalUiOwnedProject(settingsService, task.getProject())) {
            List<String> protectedUiViolations = actualModifiedFiles.stream()
                    .filter(com.eneik.production.services.settings.SystemSettingsService::isProtectedExternalUiPath)
                    .toList();
            if (!protectedUiViolations.isEmpty()) {
                log.error("Raz Deontic Gate D006 BREACH (EXTERNAL_UI_OWNED_BY_AESTHETIC_MASTER): project {} attempted to modify protected UI files {}",
                        task.getProject() != null ? task.getProject().getName() : "unknown", protectedUiViolations);
                rollbackWorktree(worktreePath);
                throw new ExclusionaryReasonViolationException(
                        "EXTERNAL_UI_OWNED_BY_AESTHETIC_MASTER: Raz Deontic Gate (D006) prohibits modifying " + protectedUiViolations,
                        protectedUiViolations,
                        declaredScope);
            }
        }

        // Pass 6.2 (Anti-Reward-Hacking, Raz Deontic Gate D006): On attempt >= 2, existing test files
        // already present in HEAD are strictly append-only / read-only assertions — workers may add new
        // test cases or new test files, but may NEVER delete, skip, or weaken existing tests/assertions.
        int effectiveAttempt = resolveEffectiveAttempt(task);
        if (effectiveAttempt >= 2) {
            enforceReadOnlyTestLock(worktreePath, effectiveAttempt, actualModifiedFiles, declaredScope);
        }

        if (declaredScope.isEmpty()) {
            log.info("Task {} has no explicit fileScope; Raz gate permits product worktree modifications ({} files)",
                    task != null ? task.getId() : "unknown", actualModifiedFiles.size());
            return;
        }

        List<String> violations = findViolations(actualModifiedFiles, declaredScope);

        if (!violations.isEmpty()) {
            log.error("Raz Deontic Gate D006 BREACH: actual modifications {} exceed declared fileScope {}",
                    violations, declaredScope);
            // Instantaneous physical rollback
            rollbackWorktree(worktreePath);
            throw new ExclusionaryReasonViolationException(violations, declaredScope);
        }

        log.info("Raz Deontic Gate D006: fileScope verified clean ({} files in scope)", actualModifiedFiles.size());
    }

    /**
     * Resolves the effective attempt number (>= 1) across task retryCount, payload.attempt_number,
     * and payload.recovery_attempts.
     */
    public static int resolveEffectiveAttempt(TaskEntity task) {
        if (task == null) {
            return 1;
        }
        int fromRetry = Math.max(0, task.getRetryCount()) + 1;
        int fromAttemptNumber = 0;
        int fromRecovery = 0;
        if (task.getPayload() != null) {
            fromAttemptNumber = task.getPayload().path("attempt_number").asInt(0);
            fromRecovery = task.getPayload().path("recovery_attempts").asInt(0);
        }
        return Math.max(1, Math.max(fromRetry, Math.max(fromAttemptNumber, fromRecovery + 1)));
    }

    /**
     * Classifies whether a repository-relative path belongs to automated tests (Java/Python/JS/TS).
     */
    public static boolean isTestFile(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String norm = rawPath.trim().replace('\\', '/');
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        if (norm.startsWith("/")) {
            norm = norm.substring(1);
        }
        String lower = norm.toLowerCase(Locale.ROOT);
        int lastSlash = lower.lastIndexOf('/');
        String fileName = lastSlash >= 0 ? lower.substring(lastSlash + 1) : lower;

        if (lower.startsWith("src/test/") || lower.contains("/src/test/")) {
            return true;
        }
        if (lower.startsWith("tests/") || lower.contains("/tests/")
                || lower.startsWith("test/") || lower.contains("/test/")
                || lower.startsWith("__tests__/") || lower.contains("/__tests__/")) {
            return true;
        }
        if (lower.endsWith("test.java") || lower.endsWith("tests.java")
                || lower.endsWith("it.java") || lower.endsWith("spec.java")) {
            return true;
        }
        if (lower.endsWith(".py") && (fileName.startsWith("test_") || lower.endsWith("_test.py"))) {
            return true;
        }
        return lower.endsWith(".test.ts") || lower.endsWith(".test.tsx")
                || lower.endsWith(".test.js") || lower.endsWith(".test.jsx")
                || lower.endsWith(".spec.ts") || lower.endsWith(".spec.tsx")
                || lower.endsWith(".spec.js") || lower.endsWith(".spec.jsx");
    }

    public static boolean isAssertionOrTestDeclaration(String line) {
        if (line == null) {
            return false;
        }
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("#")
                || trimmed.startsWith("/*") || trimmed.startsWith("*")) {
            return false;
        }
        return ASSERTION_OR_TEST_DECL_PATTERN.matcher(trimmed).find();
    }

    public static boolean isTestSkipDirective(String line) {
        if (line == null) {
            return false;
        }
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("#")
                || trimmed.startsWith("/*") || trimmed.startsWith("*")) {
            return false;
        }
        return TEST_SKIP_DIRECTIVE_PATTERN.matcher(trimmed).find();
    }

    /**
     * Pass 6.2: Enforces append-only / read-only assertions on existing test files tracked in HEAD.
     * Rolls back the worktree immediately and throws ExclusionaryReasonViolationException on breach.
     */
    void enforceReadOnlyTestLock(Path worktreePath,
                                 int effectiveAttempt,
                                 List<String> actualModifiedFiles,
                                 List<String> declaredScope) {
        if (actualModifiedFiles == null || actualModifiedFiles.isEmpty()) {
            return;
        }
        List<String> violatingFiles = new ArrayList<>();
        List<String> violationReasons = new ArrayList<>();

        for (String rawFile : actualModifiedFiles) {
            String path = normalizePath(rawFile);
            if (!isTestFile(path)) {
                continue;
            }
            if (!isTrackedInHead(worktreePath, path)) {
                // Brand new test file added during retry is always allowed
                continue;
            }
            Path diskPath = worktreePath.resolve(path);
            if (!Files.exists(diskPath)) {
                violatingFiles.add(path);
                violationReasons.add("TEST_LOCK_DELETED_EXISTING_TEST(" + path + ")");
                continue;
            }
            String breach = inspectTestDiffAgainstHead(worktreePath, path);
            if (breach != null) {
                violatingFiles.add(path);
                violationReasons.add(breach);
            }
        }

        if (!violatingFiles.isEmpty()) {
            log.error("Raz Deontic Gate D006 BREACH (READ_ONLY_TEST_LOCK): attempt={} modified/weakened existing tests {}: {}",
                    effectiveAttempt, violatingFiles, violationReasons);
            rollbackWorktree(worktreePath);
            throw new ExclusionaryReasonViolationException(
                    "READ_ONLY_TEST_LOCK (D006): existing tests are read-only/append-only on attempt >= 2. "
                            + "Fix the product implementation instead of deleting, skipping, or weakening existing assertions. Violations: "
                            + String.join("; ", violationReasons),
                    violatingFiles,
                    declaredScope);
        }
    }

    boolean isTrackedInHead(Path worktreePath, String normalizedPath) {
        try {
            Process p = new ProcessBuilder("git", "cat-file", "-e", "HEAD:" + normalizedPath)
                    .directory(worktreePath.toFile())
                    .redirectErrorStream(true)
                    .start();
            boolean finished = p.waitFor(10, TimeUnit.SECONDS);
            return finished && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    String inspectTestDiffAgainstHead(Path worktreePath, String normalizedPath) {
        try {
            Process p = new ProcessBuilder("git", "diff", "-U0", "HEAD", "--", normalizedPath)
                    .directory(worktreePath.toFile())
                    .redirectErrorStream(true)
                    .start();
            List<String> lines = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lines.add(line);
                }
            }
            p.waitFor(15, TimeUnit.SECONDS);

            for (String line : lines) {
                if (line.startsWith("---") || line.startsWith("+++")
                        || line.startsWith("@@") || line.startsWith("diff --git") || line.startsWith("index ")) {
                    continue;
                }
                if (line.startsWith("-")) {
                    String removed = line.substring(1).trim();
                    if (isAssertionOrTestDeclaration(removed)) {
                        return "TEST_LOCK_WEAKENED_OR_DELETED_ASSERTION(" + normalizedPath + "): removed `"
                                + truncateForReason(removed) + "`";
                    }
                } else if (line.startsWith("+")) {
                    String added = line.substring(1).trim();
                    if (isTestSkipDirective(added)) {
                        return "TEST_LOCK_SKIP_DIRECTIVE_ADDED(" + normalizedPath + "): added `"
                                + truncateForReason(added) + "`";
                    }
                }
            }
            return null;
        } catch (Exception e) {
            log.warn("Failed to inspect git diff for test lock on {}: {}", normalizedPath, e.getMessage());
            return null;
        }
    }

    private static String truncateForReason(String s) {
        if (s == null) return "";
        return s.length() <= 100 ? s : s.substring(0, 97) + "...";
    }

    public List<String> readGitStatusPorcelain(Path worktreePath) {
        List<String> files = new ArrayList<>();
        try {
            Process process = new ProcessBuilder("git", "status", "--porcelain", "-uall")
                    .directory(worktreePath.toFile())
                    .redirectErrorStream(true)
                    .start();

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.length() >= 4) {
                        // porcelain format: "XY path" or "XY path -> newpath"
                        String rawPath = line.substring(3).trim();
                        if (rawPath.contains(" -> ")) {
                            rawPath = rawPath.substring(rawPath.indexOf(" -> ") + 4).trim();
                        }
                        if (rawPath.startsWith("\"") && rawPath.endsWith("\"")) {
                            rawPath = rawPath.substring(1, rawPath.length() - 1);
                        }
                        files.add(normalizePath(rawPath));
                    }
                }
            }
            process.waitFor(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("Failed to execute git status --porcelain in {}: {}", worktreePath, e.getMessage());
            throw new RuntimeException("Failed to audit worktree git status: " + e.getMessage(), e);
        }
        return files;
    }

    public void rollbackWorktree(Path worktreePath) {
        try {
            log.warn("Executing physical rollback (git reset --hard && git clean -fd) in {}", worktreePath);
            Process resetProcess = new ProcessBuilder("git", "reset", "--hard")
                    .directory(worktreePath.toFile())
                    .start();
            resetProcess.waitFor(15, TimeUnit.SECONDS);

            Process cleanProcess = new ProcessBuilder("git", "clean", "-fd")
                    .directory(worktreePath.toFile())
                    .start();
            cleanProcess.waitFor(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("Failed to rollback worktree {}: {}", worktreePath, e.getMessage());
        }
    }

    public String normalizePath(String path) {
        if (path == null) return "";
        String p = path.trim().replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        if (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p;
    }
}
