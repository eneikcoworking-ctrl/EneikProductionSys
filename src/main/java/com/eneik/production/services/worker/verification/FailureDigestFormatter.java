package com.eneik.production.services.worker.verification;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic Observation Masking & Failure Digest Formatter (Pass 6.1).
 *
 * <p>Grounded in JetBrains Research ("The Complexity Trap: Simple Observation Masking", NeurIPS 2025/2026):
 * raw build/test logs consume up to 84% of coding-agent tokens and trigger Context Rot on retries.
 * This zero-token formatter compresses verbose Maven / JUnit / pytest / unittest / Vitest / Judge logs
 * into a crisp, structured Failure Digest ({@code <= 35 lines}, {@code <= 1800 chars}) containing:
 * <ol>
 *   <li>Failure class & signature</li>
 *   <li>Failing assertion / compiler error lines (boilerplate stripped)</li>
 *   <li>Product-internal stack frames only (framework/JDK/pytest/node_modules frames masked)</li>
 *   <li>Matched acceptance criteria / brief points violated by the failure</li>
 * </ol>
 */
public final class FailureDigestFormatter {

    public static final int MAX_DIGEST_LINES = 35;
    public static final int DEFAULT_MAX_CHARS = 1800;
    private static final int MAX_SIGNAL_LINES = 16;
    private static final int MAX_PRODUCT_STACK_FRAMES = 6;
    private static final int MAX_CRITERIA_LINES = 3;

    private static final Pattern JAVA_STACK_FRAME = Pattern.compile("^\\s*at\\s+([A-Za-z0-9_.$@/]+)\\(([^)]+)\\)");
    private static final Pattern PYTHON_STACK_FRAME = Pattern.compile("^\\s*File\\s+\"([^\"]+)\",\\s*line\\s+(\\d+),\\s*in\\s+(.+)");
    private static final Pattern JS_STACK_FRAME = Pattern.compile("^\\s*at\\s+.*\\(([^)]+:\\d+:\\d+)\\)");

    private static final List<String> FRAMEWORK_STACK_PREFIXES = List.of(
            "org.junit.", "org.opentest4j.", "java.base/", "java.lang.", "java.util.",
            "jdk.internal.", "sun.reflect.", "com.sun.", "org.springframework.",
            "org.apache.maven.", "org.mockito.", "net.bytebuddy.", "org.assertj.",
            "org.hamcrest.", "org.hibernate.", "jakarta.", "javax."
    );

    private static final List<String> FRAMEWORK_FILE_MARKERS = List.of(
            "site-packages/_pytest", "site-packages/pluggy", "/usr/lib/python",
            "/usr/local/lib/python", "node_modules/", "internal/modules/",
            "vitest/dist/", "jest-circus/"
    );

    private FailureDigestFormatter() {}

    public static String format(String rawOutput, String errorSignature, String taskCriteriaText) {
        return format(rawOutput, errorSignature, taskCriteriaText, DEFAULT_MAX_CHARS);
    }

    /**
     * Compresses verbose verification output into a deterministic <=35-line Failure Digest (0 tokens).
     */
    public static String format(String rawOutput, String errorSignature, String taskCriteriaText, int maxChars) {
        if ((rawOutput == null || rawOutput.isBlank()) && (errorSignature == null || errorSignature.isBlank())) {
            return "";
        }
        int charCap = maxChars > 0 ? maxChars : DEFAULT_MAX_CHARS;
        String safeRaw = rawOutput != null ? rawOutput : "";
        String[] rawLines = safeRaw.split("\\r?\\n");
        String failureClass = classifyFailure(safeRaw, errorSignature);

        List<String> signalLines = new ArrayList<>();
        Set<String> seenSignals = new LinkedHashSet<>();
        List<String> productFrames = new ArrayList<>();
        Set<String> seenFrames = new LinkedHashSet<>();

        for (int i = 0; i < rawLines.length; i++) {
            String line = rawLines[i];
            if (line == null || line.isBlank() || isBoilerplateNoise(line)) {
                continue;
            }
            if (isStackFrame(line)) {
                if (isProductStackFrame(line)) {
                    String trimmed = line.trim();
                    if (seenFrames.add(trimmed) && productFrames.size() < MAX_PRODUCT_STACK_FRAMES) {
                        productFrames.add(trimmed);
                    }
                }
                continue;
            }
            if (isFailureSignalLine(line)) {
                addSignal(signalLines, seenSignals, line.trim());
                // Capture up to 2 immediate detail lines (e.g., expected/actual or Python E-assert lines)
                for (int j = i + 1; j <= Math.min(rawLines.length - 1, i + 2); j++) {
                    String next = rawLines[j];
                    if (next == null || next.isBlank() || isBoilerplateNoise(next) || isStackFrame(next)) {
                        continue;
                    }
                    String nt = next.trim();
                    if (isImmediateDetailLine(nt)) {
                        addSignal(signalLines, seenSignals, nt);
                    }
                }
            }
        }

        // Fallback when output has no standard markers (keep tail lines, stripping noise)
        if (signalLines.isEmpty()) {
            for (int i = Math.max(0, rawLines.length - 12); i < rawLines.length; i++) {
                String trimmed = rawLines[i] != null ? rawLines[i].trim() : "";
                if (!trimmed.isEmpty() && !isBoilerplateNoise(trimmed)) {
                    addSignal(signalLines, seenSignals, trimmed);
                }
            }
        }

        List<String> matchedCriteria = matchViolatedCriteria(taskCriteriaText, signalLines, productFrames, errorSignature);

        List<String> outLines = new ArrayList<>();
        outLines.add("[FAILURE_DIGEST class=" + failureClass + "]");
        if (errorSignature != null && !errorSignature.isBlank()) {
            outLines.add("Signature: " + truncate(errorSignature.trim(), 220));
        }

        if (!signalLines.isEmpty()) {
            outLines.add("Failing assertions / errors:");
            for (String s : signalLines) {
                if (outLines.size() >= MAX_DIGEST_LINES - 10) {
                    break;
                }
                outLines.add("  " + truncate(s, 240));
            }
        }

        if (!productFrames.isEmpty() && outLines.size() < MAX_DIGEST_LINES - 3) {
            outLines.add("Product stack frames:");
            for (String f : productFrames) {
                if (outLines.size() >= MAX_DIGEST_LINES - 2) {
                    break;
                }
                outLines.add("  " + truncate(f, 220));
            }
        }

        if (!matchedCriteria.isEmpty() && outLines.size() < MAX_DIGEST_LINES - 2) {
            outLines.add("Relevant brief/criteria:");
            for (String c : matchedCriteria) {
                if (outLines.size() >= MAX_DIGEST_LINES - 1) {
                    break;
                }
                outLines.add("  - " + truncate(c, 200));
            }
        }

        int omitted = Math.max(0, rawLines.length - outLines.size());
        if (omitted > 0 && outLines.size() < MAX_DIGEST_LINES) {
            outLines.add("[observation masked: " + omitted + " verbose log lines omitted]");
        }

        // Enforce strict line & char caps
        StringBuilder sb = new StringBuilder();
        int lineCount = 0;
        for (String line : outLines) {
            if (lineCount >= MAX_DIGEST_LINES) {
                break;
            }
            if (sb.length() + line.length() + (sb.isEmpty() ? 0 : 1) > charCap) {
                if (sb.isEmpty()) {
                    sb.append(line, 0, Math.min(line.length(), charCap));
                }
                break;
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(line);
            lineCount++;
        }
        return sb.toString();
    }

    /**
     * Compresses a Blind Adversarial Judge refutation message into a clean, bounded retry digest (<= 35 lines).
     */
    public static String formatJudgeRefutation(String rawReason, String taskCriteriaText) {
        if (rawReason == null || rawReason.isBlank()) {
            return "Blind Adversarial Judge refuted PR";
        }
        String[] lines = rawReason.split("\\r?\\n");
        if (lines.length <= 12 && rawReason.length() <= 1000) {
            return rawReason.trim();
        }
        return format(rawReason, "BLIND_JUDGE_REFUTED", taskCriteriaText, 1400);
    }

    static String classifyFailure(String rawOutput, String errorSignature) {
        String combined = ((errorSignature != null ? errorSignature : "") + "\n" + (rawOutput != null ? rawOutput : ""))
                .toLowerCase(Locale.ROOT);
        if (combined.contains("blind_judge_refuted")) return "JUDGE_REFUTATION";
        if (combined.contains("d010_simulacra") || combined.contains("simulacra/stub")) return "SIMULACRA_VIOLATION";
        if (combined.contains("zero_tests_executed")) return "ZERO_TESTS_EXECUTED";
        if (combined.contains("command_timeout") || combined.contains("timed out")) return "TIMEOUT";
        if (combined.contains("compilation error") || combined.contains("cannot find symbol")
                || combined.contains("syntaxerror") || combined.contains("indentationerror")
                || combined.contains("ts23") || combined.contains("ts25")) {
            return "COMPILATION_ERROR";
        }
        if (combined.contains("assertionfailederror") || combined.contains("assertionerror")
                || combined.contains("<<< failure!") || combined.contains("e   assert")
                || combined.contains("expected:") || combined.contains("failed ")) {
            return "TEST_ASSERTION_FAILURE";
        }
        return "RUNTIME_OR_BUILD_ERROR";
    }

    static boolean isStackFrame(String line) {
        if (line == null) return false;
        return JAVA_STACK_FRAME.matcher(line).find()
                || PYTHON_STACK_FRAME.matcher(line).find()
                || JS_STACK_FRAME.matcher(line).find();
    }

    static boolean isProductStackFrame(String line) {
        if (line == null || line.isBlank()) return false;
        String trimmed = line.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        for (String marker : FRAMEWORK_FILE_MARKERS) {
            if (lower.contains(marker)) {
                return false;
            }
        }
        Matcher jm = JAVA_STACK_FRAME.matcher(trimmed);
        if (jm.find()) {
            String cls = jm.group(1);
            for (String prefix : FRAMEWORK_STACK_PREFIXES) {
                if (cls.startsWith(prefix)) {
                    return false;
                }
            }
            return true;
        }
        if (PYTHON_STACK_FRAME.matcher(trimmed).find()) {
            return true;
        }
        return JS_STACK_FRAME.matcher(trimmed).find();
    }

    private static boolean isFailureSignalLine(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || isBoilerplateNoise(trimmed)) {
            return false;
        }
        return trimmed.contains("<<< FAILURE!")
                || trimmed.contains("<<< ERROR!")
                || trimmed.contains("AssertionFailedError")
                || trimmed.contains("AssertionError")
                || trimmed.contains("COMPILATION ERROR")
                || trimmed.contains("cannot find symbol")
                || trimmed.contains("Failures:")
                || trimmed.contains("Errors:")
                || trimmed.startsWith("[ERROR]")
                || trimmed.startsWith("FAILED ")
                || trimmed.startsWith("FAIL ")
                || trimmed.startsWith("E   ")
                || trimmed.startsWith("ERROR:")
                || trimmed.contains("SyntaxError:")
                || trimmed.contains("ImportError:")
                || trimmed.contains("ModuleNotFoundError:")
                || trimmed.contains("TypeError:")
                || trimmed.contains("ValueError:")
                || trimmed.contains("KeyError:")
                || trimmed.contains("AttributeError:")
                || trimmed.contains("NullPointerException")
                || trimmed.contains("IllegalArgumentException")
                || trimmed.contains("IllegalStateException")
                || trimmed.contains("expected:")
                || trimmed.contains("but was:")
                || trimmed.contains("error TS");
    }

    private static boolean isImmediateDetailLine(String trimmed) {
        return trimmed.startsWith("expected:")
                || trimmed.startsWith("actual:")
                || trimmed.startsWith("E   ")
                || trimmed.startsWith("symbol:")
                || trimmed.startsWith("location:")
                || trimmed.startsWith("Caused by:")
                || trimmed.contains("AssertionFailedError")
                || trimmed.contains("AssertionError")
                || trimmed.contains("expected: <")
                || trimmed.contains("but was: <");
    }

    static boolean isBoilerplateNoise(String line) {
        if (line == null) return true;
        String trimmed = line.trim();
        if (trimmed.isEmpty()) return true;
        if (trimmed.startsWith("[INFO]")) return true;
        if (trimmed.startsWith("Downloading from ") || trimmed.startsWith("Downloaded from ")) return true;
        if (trimmed.startsWith("Progress (")) return true;
        if (trimmed.startsWith("====") || trimmed.startsWith("----")) return true;
        if (trimmed.startsWith("platform ") || trimmed.startsWith("cachedir:") || trimmed.startsWith("rootdir:")
                || trimmed.startsWith("collected ")) return true;
        if (trimmed.startsWith("[ERROR]")) {
            return trimmed.contains("Failed to execute goal")
                    || trimmed.contains("Re-run Maven using the -X")
                    || trimmed.contains("To see the full stack trace")
                    || trimmed.contains("For more information about the errors")
                    || trimmed.contains("-> [Help 1]")
                    || trimmed.equals("[ERROR]");
        }
        return false;
    }

    private static List<String> matchViolatedCriteria(
            String taskCriteriaText,
            List<String> signalLines,
            List<String> productFrames,
            String errorSignature) {
        if (taskCriteriaText == null || taskCriteriaText.isBlank()) {
            return List.of();
        }
        StringBuilder errCorpus = new StringBuilder();
        if (errorSignature != null) errCorpus.append(errorSignature).append(' ');
        for (String s : signalLines) errCorpus.append(s).append(' ');
        for (String f : productFrames) errCorpus.append(f).append(' ');
        Set<String> errTokens = extractTokens(errCorpus.toString());
        if (errTokens.isEmpty()) {
            return List.of();
        }

        record ScoredCriterion(String line, int score) {}
        List<ScoredCriterion> scored = new ArrayList<>();
        for (String raw : taskCriteriaText.split("\\r?\\n")) {
            String trimmed = raw.trim();
            if (trimmed.length() < 12 || trimmed.startsWith("###") || trimmed.startsWith("```")) {
                continue;
            }
            String clean = trimmed.replaceFirst("^[-*•\\d.)\\s]+", "").trim();
            if (clean.length() < 10) {
                continue;
            }
            int hits = 0;
            for (String tok : extractTokens(clean)) {
                if (errTokens.contains(tok)) {
                    hits++;
                }
            }
            if (hits > 0) {
                scored.add(new ScoredCriterion(clean, hits));
            }
        }
        scored.sort(Comparator.comparingInt(ScoredCriterion::score).reversed());
        List<String> result = new ArrayList<>();
        for (ScoredCriterion sc : scored) {
            if (!result.contains(sc.line())) {
                result.add(sc.line());
            }
            if (result.size() >= MAX_CRITERIA_LINES) {
                break;
            }
        }
        return result;
    }

    private static Set<String> extractTokens(String text) {
        Set<String> tokens = new LinkedHashSet<>();
        if (text == null || text.isBlank()) return tokens;
        for (String w : text.toLowerCase(Locale.ROOT).split("[^a-zA-Z0-9а-яА-ЯёЁ_]+")) {
            if (w.length() >= 4 && !w.equals("error") && !w.equals("failed") && !w.equals("test")
                    && !w.equals("assert") && !w.equals("expected") && !w.equals("line")) {
                tokens.add(w);
            }
        }
        return tokens;
    }

    private static void addSignal(List<String> target, Set<String> seen, String line) {
        if (line == null || line.isBlank() || target.size() >= MAX_SIGNAL_LINES) {
            return;
        }
        if (seen.add(line)) {
            target.add(line);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
