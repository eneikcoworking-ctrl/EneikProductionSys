package com.eneik.production.services.worker.deepseek;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Surgical patch parser with Anti-Truncation Gate (GEMINI.md §0, D008 Popper Severe Test).
 * Deterministically rejects lazy stop-markers and supports both FULL_CONTENT and SEARCH_REPLACE patch blocks.
 */
@Component
public class DeepSeekPatchParser {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekPatchParser.class);

    private static final Pattern ANSI_CSI_PATTERN = Pattern.compile("\u001B\\[[0-?]*[ -/]*[@-~]");
    private static final Pattern FENCE_OPEN_PATTERN = Pattern.compile("^\\s*(`{3,})([a-zA-Z0-9_-]*)\\s*$");
    private static final Pattern FENCE_CLOSE_PATTERN = Pattern.compile("^\\s*(`{3,})\\s*$");

    private static final List<String> STOP_MARKERS = List.of(
            "// ... rest of",
            "// ... existing code",
            "/* ... existing code ... */",
            "// TODO: rest of implementation",
            "/* ... */",
            "// ... remainder",
            "// ... rest of implementation",
            "// ... остальной код",
            "// ... existing implementation"
    );

    private final ObjectMapper objectMapper;

    public DeepSeekPatchParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public DeepSeekPatchParser() {
        this(new ObjectMapper());
    }

    /**
     * Parses the LLM JSON response and enforces Anti-Truncation invariants.
     */
    public DeepSeekResponse parse(String jsonContent, int cachedTokens, int promptTokens, int completionTokens, String modelName) {
        if (jsonContent == null || jsonContent.isBlank()) {
            throw new IllegalArgumentException("DeepSeek JSON response is null or empty");
        }

        try {
            // Single-pass extraction + sanitization + Jackson tree parse (D003/D008)
            ParsedCandidate candidate = extractCandidate(jsonContent);
            String cleanJson;
            JsonNode root;
            if (candidate.node() != null) {
                cleanJson = candidate.cleanJson();
                root = candidate.node();
            } else {
                cleanJson = sanitizeJsonControlChars(candidate.rawJson());
                root = objectMapper.readTree(cleanJson);
            }
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("DeepSeek JSON response root must be a JSON object");
            }

            String summary = root.path("summary").asText("");
            String rationale = root.path("rationale").asText("");

            String scopeStatusRaw = root.path("scope_status").asText("SUFFICIENT");
            ScopeStatus scopeStatus = "SCOPE_INSUFFICIENT".equalsIgnoreCase(scopeStatusRaw)
                    ? ScopeStatus.SCOPE_INSUFFICIENT
                    : ScopeStatus.SUFFICIENT;

            List<String> missingFiles = new ArrayList<>();
            JsonNode missingNode = root.path("missing_files");
            if (missingNode.isArray()) {
                for (JsonNode m : missingNode) {
                    missingFiles.add(m.asText());
                }
            }

            List<PatchOperation> files = new ArrayList<>();
            JsonNode filesNode = root.path("files");
            if (filesNode.isArray()) {
                for (JsonNode f : filesNode) {
                    String path = f.path("path").asText("");
                    String operation = f.path("operation").asText("MODIFY");
                    String mode = f.path("mode").asText("FULL_CONTENT");
                    String content = f.has("content") && !f.path("content").isNull() ? f.path("content").asText() : null;

                    List<PatchBlock> patchBlocks = new ArrayList<>();
                    JsonNode blocksNode = f.has("patch_blocks") ? f.path("patch_blocks") : f.path("search_replace");
                    if (blocksNode != null && blocksNode.isArray()) {
                        for (JsonNode b : blocksNode) {
                            String search = b.path("search").asText("");
                            String replace = b.path("replace").asText("");
                            checkAntiTruncation(replace, path);
                            patchBlocks.add(new PatchBlock(search, replace));
                        }
                    }

                    if (content != null) {
                        checkAntiTruncation(content, path);
                    }

                    files.add(new PatchOperation(path, operation, mode, content, patchBlocks));
                }
            }

            int resolvedCompletionTokens = completionTokens >= 0 ? completionTokens : cleanJson.length() / 4;
            return new DeepSeekResponse(
                    summary,
                    rationale,
                    scopeStatus,
                    missingFiles,
                    files,
                    cachedTokens,
                    promptTokens,
                    resolvedCompletionTokens,
                    modelName,
                    cleanJson
            );
        } catch (LazyTruncationDetectedException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to parse DeepSeek response JSON: {}", e.getMessage());
            throw new IllegalArgumentException("Failed to parse DeepSeek JSON response: " + e.getMessage(), e);
        }
    }

    /**
     * Anti-Truncation Gate: scans text for lazy abbreviation stop-markers.
     */
    void checkAntiTruncation(String text, String path) {
        if (text == null || text.isBlank()) {
            return;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (String marker : STOP_MARKERS) {
            if (lower.contains(marker.toLowerCase(Locale.ROOT))) {
                log.warn("Anti-Truncation Gate triggered! Found marker '{}' in {}", marker, path);
                throw new LazyTruncationDetectedException(marker, path);
            }
        }
    }

    /**
     * Deterministic state-machine sanitizer (D003 Contract Drift):
     * Escapes raw control characters (< 0x20: LF, CR, TAB, BS, FF, etc.) and invalid RFC 8259
     * backslash escape sequences (e.g. \d, \s, \w, \., \', invalid unicode escapes) strictly inside JSON
     * string literals while leaving structural whitespace outside strings and already valid
     * escape sequences untouched (strictly byte-idempotent on valid JSON).
     */
    public static String sanitizeJsonControlChars(String rawJson) {
        if (rawJson == null || rawJson.isEmpty()) {
            return rawJson;
        }
        int len = rawJson.length();
        StringBuilder sb = new StringBuilder(len + 32);
        boolean inString = false;

        for (int i = 0; i < len; i++) {
            char c = rawJson.charAt(i);
            if (!inString) {
                sb.append(c);
                if (c == '"') {
                    inString = true;
                }
            } else if (c == '\\') {
                if (i + 1 >= len) {
                    // Dangling backslash at EOF (truncated JSON) — preserve so Jackson rejects it
                    sb.append(c);
                } else {
                    char next = rawJson.charAt(i + 1);
                    if (isValidSimpleJsonEscape(next)) {
                        sb.append('\\').append(next);
                        i++;
                    } else if (next == 'u') {
                        if (hasFourHexDigits(rawJson, i + 2)) {
                            sb.append(rawJson, i, i + 6);
                            i += 5;
                        } else {
                            sb.append("\\\\u");
                            i++;
                        }
                    } else if (next < 0x20) {
                        // Escape the preceding backslash so it does not dangle before a control char
                        sb.append("\\\\");
                        appendEscapedControlChar(sb, next);
                        i++;
                    } else {
                        // Invalid RFC 8259 escape (e.g. \d, \s, \w, \., \') -> escape backslash
                        sb.append("\\\\").append(next);
                        i++;
                    }
                }
            } else if (c == '"') {
                sb.append(c);
                inString = false;
            } else if (c < 0x20) {
                appendEscapedControlChar(sb, c);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isValidSimpleJsonEscape(char c) {
        return c == '"' || c == '\\' || c == '/'
                || c == 'b' || c == 'f' || c == 'n' || c == 'r' || c == 't';
    }

    private static boolean hasFourHexDigits(String s, int offset) {
        if (offset + 4 > s.length()) {
            return false;
        }
        for (int k = 0; k < 4; k++) {
            if (!isHexDigit(s.charAt(offset + k))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F');
    }

    private static void appendEscapedControlChar(StringBuilder sb, char c) {
        switch (c) {
            case '\n' -> sb.append("\\n");
            case '\r' -> sb.append("\\r");
            case '\t' -> sb.append("\\t");
            case '\b' -> sb.append("\\b");
            case '\f' -> sb.append("\\f");
            default -> sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
        }
    }

    /**
     * Strips ANSI CSI escape sequences (ESC '[' followed by parameter/intermediate/final bytes) from CLI output.
     */
    public static String stripAnsiCsi(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return ANSI_CSI_PATTERN.matcher(text).replaceAll("");
    }

    /**
     * String-aware JSON object extractor shared with LocalAgyOutputParser (D003/D008).
     * Strips ANSI CSI codes, evaluates line-anchored json/unlabeled markdown fences first,
     * then scans balanced {...} objects respecting JSON string literals/escapes, selecting
     * a valid parsed patch-schema object (scope_status / files / summary).
     * Never fabricates closing braces for genuinely truncated JSON (Anti-Simulacrum D008/D010).
     */
    public String extractJson(String text) {
        return extractCandidate(text).rawJson();
    }

    private ParsedCandidate extractCandidate(String text) {
        if (text == null) {
            return new ParsedCandidate("", "", null, 0);
        }
        String cleaned = stripAnsiCsi(text).trim();
        if (cleaned.isEmpty()) {
            return new ParsedCandidate("", "", null, 0);
        }

        // Fast path: already a single balanced patch-schema JSON object
        if (cleaned.charAt(0) == '{' && cleaned.charAt(cleaned.length() - 1) == '}') {
            if (findBalancedObjectEnd(cleaned, 0) == cleaned.length() - 1) {
                ParsedCandidate parsed = tryParseJsonObject(cleaned);
                if (parsed != null && parsed.score() > 0) {
                    return parsed;
                }
            }
        }

        // Pass 1: line-anchored markdown fenced blocks (```json or unlabeled ```), ignoring ```java etc.
        List<String> fencedBlocks = extractLineAnchoredJsonFences(cleaned);
        ParsedCandidate bestFromFences = null;
        for (String block : fencedBlocks) {
            ParsedCandidate candidate = findBestPatchCandidate(block);
            if (candidate != null && (bestFromFences == null || candidate.score() >= bestFromFences.score())) {
                bestFromFences = candidate;
            }
        }
        if (bestFromFences != null) {
            return bestFromFences;
        }

        // Pass 2: full-text string-aware balanced {...} scan (handles unfenced JSON,
        // embedded ```json/``` fences inside multiline "content" strings, or missing outer fence)
        ParsedCandidate bestFromText = findBestPatchCandidate(cleaned);
        if (bestFromText != null) {
            return bestFromText;
        }

        // No valid balanced patch JSON found (e.g., genuinely truncated JSON): return cleaned as-is
        // so Jackson deterministically rejects it with IllegalArgumentException.
        return new ParsedCandidate(cleaned, null, null, 0);
    }

    private record ParsedCandidate(String rawJson, String cleanJson, JsonNode node, int score) {}

    private ParsedCandidate findBestPatchCandidate(String text) {
        ParsedCandidate best = null;
        int len = text.length();
        int i = 0;
        while (i < len) {
            int braceIdx = text.indexOf('{', i);
            if (braceIdx == -1) {
                break;
            }
            if (!looksLikeJsonObjectStart(text, braceIdx)) {
                i = braceIdx + 1;
                continue;
            }
            int endIdx = findBalancedObjectEnd(text, braceIdx);
            if (endIdx == -1) {
                i = braceIdx + 1;
                continue;
            }

            String candidate = text.substring(braceIdx, endIdx + 1);
            ParsedCandidate parsed = tryParseJsonObject(candidate);
            if (parsed != null) {
                if (parsed.score() > 0 && (best == null || parsed.score() >= best.score())) {
                    best = parsed;
                }
                // Valid JSON object: skip past it so nested objects inside it are not re-scanned
                i = endIdx + 1;
            } else {
                // Not valid JSON (e.g. malformed prose starting with '{"'): advance by 1
                i = braceIdx + 1;
            }
        }
        return best;
    }

    private ParsedCandidate tryParseJsonObject(String candidate) {
        try {
            String sanitized = sanitizeJsonControlChars(candidate);
            JsonNode node = objectMapper.readTree(sanitized);
            if (node == null || !node.isObject()) {
                return null;
            }
            return new ParsedCandidate(candidate, sanitized, node, scorePatchSchema(node));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static int scorePatchSchema(JsonNode node) {
        if (node == null || !node.isObject()) {
            return 0;
        }
        boolean hasScopeStatus = node.has("scope_status") && node.get("scope_status").isTextual();
        boolean hasFiles = node.has("files") && node.get("files").isArray();
        boolean hasSummary = node.has("summary") && node.get("summary").isTextual();
        if (!hasScopeStatus && !hasFiles && !hasSummary) {
            return 0;
        }
        int score = 0;
        if (hasScopeStatus) {
            score += 3;
        }
        if (hasFiles) {
            score += 3;
        }
        if (hasSummary) {
            score += 2;
        }
        if (node.has("rationale") && node.get("rationale").isTextual()) {
            score += 1;
        }
        if (node.has("missing_files") && node.get("missing_files").isArray()) {
            score += 1;
        }
        return score;
    }

    private static boolean looksLikeJsonObjectStart(String text, int braceIdx) {
        int len = text.length();
        for (int i = braceIdx + 1; i < len; i++) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                continue;
            }
            return c == '"' || c == '}';
        }
        return false;
    }

    /**
     * Scans from an opening '{' at startIdx to its matching '}' while tracking JSON string
     * literals and backslash escapes. Returns -1 if braces are unbalanced (truncated JSON).
     */
    private static int findBalancedObjectEnd(String text, int startIdx) {
        int len = text.length();
        int depth = 0;
        boolean inString = false;

        for (int i = startIdx; i < len; i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\') {
                    // Skip escaped character so \" does not terminate string and \\" terminates properly
                    if (i + 1 < len) {
                        i++;
                    }
                } else if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    /**
     * Extracts bodies of line-anchored markdown fenced blocks (```json or unlabeled ```),
     * skipping blocks tagged with other languages (e.g. ```java) and preserving exact line endings.
     */
    private static List<String> extractLineAnchoredJsonFences(String text) {
        List<String> blocks = new ArrayList<>();
        int len = text.length();
        int pos = 0;
        boolean inFence = false;
        boolean targetFence = false;
        int openBackticks = 0;
        int bodyStart = -1;

        while (pos < len) {
            int lineStart = pos;
            int lineEnd = pos;
            while (lineEnd < len && text.charAt(lineEnd) != '\n' && text.charAt(lineEnd) != '\r') {
                lineEnd++;
            }
            int nextPos = lineEnd;
            if (nextPos < len && text.charAt(nextPos) == '\r') {
                nextPos++;
            }
            if (nextPos < len && text.charAt(nextPos) == '\n') {
                nextPos++;
            }

            String line = text.substring(lineStart, lineEnd);
            if (!inFence) {
                Matcher openMatcher = FENCE_OPEN_PATTERN.matcher(line);
                if (openMatcher.matches()) {
                    openBackticks = openMatcher.group(1).length();
                    String lang = openMatcher.group(2).toLowerCase(Locale.ROOT);
                    inFence = true;
                    targetFence = lang.isEmpty() || "json".equals(lang);
                    bodyStart = nextPos;
                }
            } else {
                Matcher closeMatcher = FENCE_CLOSE_PATTERN.matcher(line);
                if (closeMatcher.matches() && closeMatcher.group(1).length() >= openBackticks) {
                    if (targetFence && bodyStart >= 0 && lineStart >= bodyStart) {
                        blocks.add(text.substring(bodyStart, lineStart).trim());
                    }
                    inFence = false;
                    targetFence = false;
                    openBackticks = 0;
                    bodyStart = -1;
                }
            }

            pos = nextPos;
        }
        return blocks;
    }
}
