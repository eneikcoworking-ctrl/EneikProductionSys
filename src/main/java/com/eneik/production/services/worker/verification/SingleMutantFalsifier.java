package com.eneik.production.services.worker.verification;

import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.services.worker.worktree.FileScopeEnforcer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pass 6.2 (Meta ACH / Popperian Anti-Tautology Gate, D008):
 * After a worktree passes its test suite, applies ONE deterministic, reversible, syntax-preserving
 * micro-mutation to a modified product source file and re-runs the same test suite under the
 * caller's HOST_VERIFICATION_SEMAPHORE = Semaphore(1).
 *
 * - If tests FAIL on the mutant -> MUTANT KILLED (tests have genuine falsifying power).
 * - If tests PASS on the mutant -> FAIL: TAUTOLOGICAL_TEST_SURVIVED_MUTANT (blocked before PR/Judge).
 * - Original bytes are ALWAYS restored in a finally block regardless of outcome.
 */
public class SingleMutantFalsifier {

    private static final Logger log = LoggerFactory.getLogger(SingleMutantFalsifier.class);

    private static final Pattern HUNK_HEADER = Pattern.compile("^@@\\s+-\\d+(?:,\\d+)?\\s+\\+(\\d+)(?:,(\\d+))?\\s+@@");
    private static final Pattern JAVA_RETURN_BOOL = Pattern.compile("^(\\s*return\\s+)(true|false)(\\s*;.*)$");
    private static final Pattern PY_RETURN_BOOL = Pattern.compile("^(\\s*return\\s+)(True|False)(\\s*(?:#.*)?)$");
    private static final Pattern JAVA_RETURN_INT_01 = Pattern.compile("^(\\s*return\\s+)(0|1)(\\s*;.*)$");
    private static final Pattern PY_RETURN_INT_01 = Pattern.compile("^(\\s*return\\s+)(0|1)(\\s*(?:#.*)?)$");
    private static final Pattern JAVA_IF_LINE = Pattern.compile("^(\\s*if\\s*)\\((.+)\\)(\\s*\\{\\s*(?://.*)?)$");
    private static final Pattern PY_IF_LINE = Pattern.compile("^(\\s*if\\s+)(.+)(:\\s*(?:#.*)?)$");
    private static final Pattern JAVA_RETURN_STRING = Pattern.compile("^(\\s*return\\s+)\"([^\"\\\\]{1,80})\"(\\s*;.*)$");
    private static final Pattern PY_RETURN_DOUBLE_STRING = Pattern.compile("^(\\s*return\\s+)\"([^\"\\\\]{1,80})\"(\\s*(?:#.*)?)$");
    private static final Pattern PY_RETURN_SINGLE_STRING = Pattern.compile("^(\\s*return\\s+)'([^'\\\\]{1,80})'(\\s*(?:#.*)?)$");

    public record MutationPlan(
            String relativePath,
            Path filePath,
            int lineNumber,
            String operator,
            String originalLine,
            String mutatedLine,
            String mutatedFullContent) {
        public String summary() {
            return relativePath + ":" + lineNumber + " [" + operator + "] `"
                    + originalLine.trim() + "` -> `" + mutatedLine.trim() + "`";
        }
    }

    public enum MutantStatus {
        KILLED,
        SURVIVED,
        SKIPPED_NO_TARGET
    }

    public record MutantCheckOutcome(
            MutantStatus status,
            MutationPlan plan,
            VerificationResult mutantRunResult) {}

    /**
     * Finds the first deterministic reversible micro-mutation across modified product source files.
     */
    public Optional<MutationPlan> selectMutation(Path worktreePath, TaskEntity task) {
        if (worktreePath == null || !Files.isDirectory(worktreePath)) {
            return Optional.empty();
        }
        List<String> candidateFiles = collectModifiedProductFiles(worktreePath, task);
        for (String relPath : candidateFiles) {
            Path filePath = worktreePath.resolve(relPath).normalize();
            if (!Files.isRegularFile(filePath)) {
                continue;
            }
            try {
                String content = Files.readString(filePath, StandardCharsets.UTF_8);
                boolean isPython = relPath.toLowerCase(Locale.ROOT).endsWith(".py");
                Set<Integer> preferredLines = extractChangedLineNumbers(worktreePath, relPath);
                Optional<MutationPlan> plan = findMutationInFile(relPath, filePath, content, isPython, preferredLines);
                if (plan.isPresent()) {
                    return plan;
                }
            } catch (Exception e) {
                log.debug("SingleMutantFalsifier could not inspect {}: {}", relPath, e.getMessage());
            }
        }
        return Optional.empty();
    }

    /**
     * Executes the 1-mutant falsification check with guaranteed byte-for-byte restoration.
     * Caller MUST hold HOST_VERIFICATION_SEMAPHORE.
     */
    public MutantCheckOutcome verifyWithSingleMutant(Path worktreePath,
                                                     TaskEntity task,
                                                     Supplier<VerificationResult> testExecutor) {
        Optional<MutationPlan> planOpt = selectMutation(worktreePath, task);
        if (planOpt.isEmpty()) {
            log.info("Popper 1-mutant check skipped: no mutable product logic target found in worktree {}", worktreePath);
            return new MutantCheckOutcome(MutantStatus.SKIPPED_NO_TARGET, null, null);
        }

        MutationPlan plan = planOpt.get();
        byte[] originalBytes;
        try {
            originalBytes = Files.readAllBytes(plan.filePath());
        } catch (Exception e) {
            log.warn("Popper 1-mutant check skipped: failed to snapshot {}: {}", plan.relativePath(), e.getMessage());
            return new MutantCheckOutcome(MutantStatus.SKIPPED_NO_TARGET, null, null);
        }

        try {
            log.info("Popper 1-mutant (Meta ACH): applying reversible mutation {}", plan.summary());
            Files.writeString(plan.filePath(), plan.mutatedFullContent(), StandardCharsets.UTF_8);

            VerificationResult mutantResult = testExecutor.get();
            if (mutantResult != null && mutantResult.passed()) {
                log.warn("Popper 1-mutant SURVIVED (TAUTOLOGICAL TEST): {}", plan.summary());
                return new MutantCheckOutcome(MutantStatus.SURVIVED, plan, mutantResult);
            }
            log.info("Popper 1-mutant KILLED cleanly: {}", plan.summary());
            return new MutantCheckOutcome(MutantStatus.KILLED, plan, mutantResult);
        } catch (Exception e) {
            log.warn("Popper 1-mutant execution error (treating as non-blocking skip after restore): {}", e.getMessage());
            return new MutantCheckOutcome(MutantStatus.SKIPPED_NO_TARGET, plan, null);
        } finally {
            try {
                Files.write(plan.filePath(), originalBytes);
            } catch (Exception restoreEx) {
                log.error("CRITICAL: Failed to restore original file {} after mutant run: {}",
                        plan.relativePath(), restoreEx.getMessage());
            }
        }
    }

    List<String> collectModifiedProductFiles(Path worktreePath, TaskEntity task) {
        LinkedHashSet<String> candidates = new LinkedHashSet<>();

        // 1. Prefer live git worktree modifications (modified + untracked files)
        if (Files.exists(worktreePath.resolve(".git"))) {
            try {
                Process p = new ProcessBuilder("git", "status", "--porcelain", "-uall")
                        .directory(worktreePath.toFile())
                        .redirectErrorStream(true)
                        .start();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.length() >= 4) {
                            String rawPath = line.substring(3).trim();
                            if (rawPath.contains(" -> ")) {
                                rawPath = rawPath.substring(rawPath.indexOf(" -> ") + 4).trim();
                            }
                            if (rawPath.startsWith("\"") && rawPath.endsWith("\"")) {
                                rawPath = rawPath.substring(1, rawPath.length() - 1);
                            }
                            addIfMutableProductFile(candidates, rawPath);
                        }
                    }
                }
                p.waitFor(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }

        // 2. Fallback to task.fileScope (e.g. non-git temp worktrees in unit tests or committed worktree)
        if (candidates.isEmpty() && task != null && task.getFileScope() != null && !task.getFileScope().isBlank()) {
            String clean = task.getFileScope()
                    .replace('[', ' ')
                    .replace(']', ' ')
                    .replace('"', ' ')
                    .replace('\'', ' ')
                    .trim();
            for (String part : clean.split("[,\\r\\n]+")) {
                addIfMutableProductFile(candidates, part);
            }
        }

        return new ArrayList<>(candidates);
    }

    private static void addIfMutableProductFile(Set<String> target, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return;
        }
        String norm = rawPath.trim().replace('\\', '/');
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        if (norm.startsWith("/")) {
            norm = norm.substring(1);
        }
        if (isMutableProductSourcePath(norm)) {
            target.add(norm);
        }
    }

    public static boolean isMutableProductSourcePath(String normalizedPath) {
        if (normalizedPath == null || normalizedPath.isBlank()) {
            return false;
        }
        String lower = normalizedPath.toLowerCase(Locale.ROOT);
        if (lower.startsWith(".eneik/") || lower.contains("/.eneik/")
                || lower.startsWith("target/") || lower.contains("/target/")
                || lower.startsWith("build/") || lower.contains("/build/")
                || lower.startsWith("node_modules/") || lower.contains("/node_modules/")
                || lower.startsWith("__pycache__/") || lower.contains("/__pycache__/")
                || lower.startsWith("dist/") || lower.contains("/dist/")) {
            return false;
        }
        if (FileScopeEnforcer.isTestFile(normalizedPath)) {
            return false;
        }
        return lower.endsWith(".java")
                || lower.endsWith(".py")
                || lower.endsWith(".ts")
                || lower.endsWith(".tsx")
                || lower.endsWith(".js")
                || lower.endsWith(".jsx");
    }

    Set<Integer> extractChangedLineNumbers(Path worktreePath, String relativePath) {
        Set<Integer> lines = new LinkedHashSet<>();
        if (!Files.exists(worktreePath.resolve(".git"))) {
            return lines;
        }
        try {
            Process p = new ProcessBuilder("git", "diff", "-U0", "HEAD", "--", relativePath)
                    .directory(worktreePath.toFile())
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    Matcher m = HUNK_HEADER.matcher(line);
                    if (m.find()) {
                        int start = Integer.parseInt(m.group(1));
                        int count = m.group(2) != null ? Integer.parseInt(m.group(2)) : 1;
                        for (int i = 0; i < count; i++) {
                            lines.add(start + i);
                        }
                    }
                }
            }
            p.waitFor(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        return lines;
    }

    Optional<MutationPlan> findMutationInFile(String relPath,
                                              Path filePath,
                                              String content,
                                              boolean isPython,
                                              Set<Integer> preferredLines) {
        if (content == null || content.isBlank()) {
            return Optional.empty();
        }
        String lineSeparator = content.contains("\r\n") ? "\r\n" : "\n";
        boolean trailingNewline = content.endsWith("\n");
        String[] rawLines = content.split("\\r?\\n", -1);
        int lineCount = trailingNewline && rawLines.length > 0 && rawLines[rawLines.length - 1].isEmpty()
                ? rawLines.length - 1
                : rawLines.length;

        // Pass 1: try lines directly modified in git diff; Pass 2: fallback to remaining lines in the modified file
        List<Integer> orderedIndices = new ArrayList<>(lineCount);
        if (preferredLines != null && !preferredLines.isEmpty()) {
            for (int i = 0; i < lineCount; i++) {
                if (preferredLines.contains(i + 1)) {
                    orderedIndices.add(i);
                }
            }
        }
        for (int i = 0; i < lineCount; i++) {
            if (preferredLines == null || !preferredLines.contains(i + 1)) {
                orderedIndices.add(i);
            }
        }

        // Strict operator priority: boolean return -> comparison -> int return -> if-negation -> string return
        for (int tier = 1; tier <= 5; tier++) {
            for (int idx : orderedIndices) {
                String line = rawLines[idx];
                if (shouldSkipLine(line, isPython)) {
                    continue;
                }
                Optional<MutatedLine> mutated = tryMutateLine(line, isPython, tier);
                if (mutated.isPresent()) {
                    String[] copy = Arrays.copyOf(rawLines, lineCount);
                    copy[idx] = mutated.get().line();
                    StringBuilder rebuilt = new StringBuilder();
                    for (int k = 0; k < copy.length; k++) {
                        if (k > 0) {
                            rebuilt.append(lineSeparator);
                        }
                        rebuilt.append(copy[k]);
                    }
                    if (trailingNewline) {
                        rebuilt.append(lineSeparator);
                    }
                    return Optional.of(new MutationPlan(
                            relPath,
                            filePath,
                            idx + 1,
                            mutated.get().operator(),
                            line,
                            mutated.get().line(),
                            rebuilt.toString()));
                }
            }
        }

        return Optional.empty();
    }

    private record MutatedLine(String operator, String line) {}

    private static boolean shouldSkipLine(String line, boolean isPython) {
        if (line == null) return true;
        String trimmed = line.trim();
        if (trimmed.isEmpty()) return true;
        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
                || trimmed.startsWith("#") || trimmed.startsWith("@")
                || trimmed.startsWith("package ") || trimmed.startsWith("import ")
                || trimmed.startsWith("from ") || trimmed.startsWith("export type ")
                || trimmed.startsWith("\"\"\"") || trimmed.startsWith("'''")) {
            return true;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("log.") || lower.startsWith("logger.") || lower.startsWith("logging.")
                || lower.startsWith("console.") || lower.startsWith("system.out.")
                || lower.startsWith("system.err.") || lower.startsWith("print(")) {
            return true;
        }
        // Avoid mutating Python module guard `if __name__ == "__main__":`
        if (isPython && trimmed.contains("__name__") && trimmed.contains("__main__")) {
            return true;
        }
        return false;
    }

    private static Optional<MutatedLine> tryMutateLine(String line, boolean isPython, int tier) {
        return switch (tier) {
            case 1 -> mutateBooleanReturn(line, isPython);
            case 2 -> mutateComparison(line);
            case 3 -> mutateIntReturn(line, isPython);
            case 4 -> mutateIfCondition(line, isPython);
            case 5 -> mutateStringReturn(line, isPython);
            default -> Optional.empty();
        };
    }

    private static Optional<MutatedLine> mutateBooleanReturn(String line, boolean isPython) {
        Matcher m = (isPython ? PY_RETURN_BOOL : JAVA_RETURN_BOOL).matcher(line);
        if (!m.matches()) {
            return Optional.empty();
        }
        String val = m.group(2);
        String inverted = switch (val) {
            case "true" -> "false";
            case "false" -> "true";
            case "True" -> "False";
            case "False" -> "True";
            default -> val;
        };
        return Optional.of(new MutatedLine("INVERT_BOOLEAN_RETURN", m.group(1) + inverted + m.group(3)));
    }

    private static Optional<MutatedLine> mutateComparison(String line) {
        String trimmed = line.trim();
        if (!(trimmed.startsWith("if ") || trimmed.startsWith("if(")
                || trimmed.startsWith("elif ") || trimmed.startsWith("while ")
                || trimmed.startsWith("while(") || trimmed.startsWith("return "))) {
            return Optional.empty();
        }
        String[][] pairs = {
                {" === ", " !== "},
                {" !== ", " === "},
                {" == ", " != "},
                {" != ", " == "},
                {" >= ", " < "},
                {" <= ", " > "}
        };
        for (String[] pair : pairs) {
            int idx = indexOfOutsideQuotes(line, pair[0]);
            if (idx >= 0) {
                String mutated = line.substring(0, idx) + pair[1] + line.substring(idx + pair[0].length());
                return Optional.of(new MutatedLine("INVERT_COMPARISON", mutated));
            }
        }
        return Optional.empty();
    }

    private static Optional<MutatedLine> mutateIntReturn(String line, boolean isPython) {
        Matcher m = (isPython ? PY_RETURN_INT_01 : JAVA_RETURN_INT_01).matcher(line);
        if (!m.matches()) {
            return Optional.empty();
        }
        String inverted = "0".equals(m.group(2)) ? "1" : "0";
        return Optional.of(new MutatedLine("FLIP_NUMERIC_RETURN", m.group(1) + inverted + m.group(3)));
    }

    private static Optional<MutatedLine> mutateIfCondition(String line, boolean isPython) {
        if (isPython) {
            Matcher m = PY_IF_LINE.matcher(line);
            if (!m.matches()) return Optional.empty();
            String cond = m.group(2).trim();
            if (cond.isEmpty() || cond.contains(":") || cond.contains(";")) return Optional.empty();
            return Optional.of(new MutatedLine("NEGATE_IF_CONDITION", m.group(1) + "not (" + cond + ")" + m.group(3)));
        } else {
            Matcher m = JAVA_IF_LINE.matcher(line);
            if (!m.matches()) return Optional.empty();
            String cond = m.group(2).trim();
            if (cond.isEmpty() || cond.contains(";") || !hasBalancedParens(cond)) return Optional.empty();
            // Avoid Java pattern-matching instanceof bindings which cannot be simply negated
            if (cond.contains(" instanceof ")) return Optional.empty();
            return Optional.of(new MutatedLine("NEGATE_IF_CONDITION", m.group(1) + "(!(" + cond + "))" + m.group(3)));
        }
    }

    private static Optional<MutatedLine> mutateStringReturn(String line, boolean isPython) {
        if (isPython) {
            Matcher dm = PY_RETURN_DOUBLE_STRING.matcher(line);
            if (dm.matches() && !"__ENEIK_MUTANT__".equals(dm.group(2))) {
                return Optional.of(new MutatedLine("MUTATE_STRING_RETURN", dm.group(1) + "\"__ENEIK_MUTANT__\"" + dm.group(3)));
            }
            Matcher sm = PY_RETURN_SINGLE_STRING.matcher(line);
            if (sm.matches() && !"__ENEIK_MUTANT__".equals(sm.group(2))) {
                return Optional.of(new MutatedLine("MUTATE_STRING_RETURN", sm.group(1) + "'__ENEIK_MUTANT__'" + sm.group(3)));
            }
            return Optional.empty();
        } else {
            Matcher m = JAVA_RETURN_STRING.matcher(line);
            if (m.matches() && !"__ENEIK_MUTANT__".equals(m.group(2))) {
                return Optional.of(new MutatedLine("MUTATE_STRING_RETURN", m.group(1) + "\"__ENEIK_MUTANT__\"" + m.group(3)));
            }
            return Optional.empty();
        }
    }

    private static int indexOfOutsideQuotes(String line, String token) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i <= line.length() - token.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && (inSingle || inDouble)) {
                i++;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                continue;
            }
            if (!inSingle && !inDouble && line.startsWith(token, i)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean hasBalancedParens(String s) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth < 0) return false;
            }
        }
        return depth == 0;
    }
}
