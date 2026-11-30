package com.eneik.production.services.worker.agy;

import com.eneik.production.services.worker.deepseek.DeepSeekPatchParser;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.eneik.production.services.worker.deepseek.LazyTruncationDetectedException;
import com.eneik.production.services.worker.deepseek.ScopeStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class LocalAgyOutputParserTest {

    private final LocalAgyOutputParser parser = new LocalAgyOutputParser();

    @Test
    @DisplayName("Parses valid markdown-wrapped JSON response from agy CLI")
    void testParseValidMarkdownWrappedJson() {
        String rawOutput = """
                Loaded cached credentials for profile remotecli3
                Thinking...
                ```json
                {
                  "summary": "Added UserValidator",
                  "rationale": "Enforces domain validation",
                  "scope_status": "SUFFICIENT",
                  "missing_files": [],
                  "files": [
                    {
                      "path": "src/main/UserValidator.java",
                      "operation": "CREATE",
                      "mode": "FULL_CONTENT",
                      "content": "public class UserValidator { public boolean isValid() { return true; } }",
                      "patch_blocks": []
                    }
                  ]
                }
                ```
                Finished task in 2.4s
                """;

        DeepSeekResponse response = parser.parse(rawOutput, "gemini-3.8-flash-medium");

        assertNotNull(response);
        assertEquals("Added UserValidator", response.summary());
        assertEquals("Enforces domain validation", response.rationale());
        assertEquals(ScopeStatus.SUFFICIENT, response.scopeStatus());
        assertEquals(1, response.files().size());
        assertEquals("src/main/UserValidator.java", response.files().get(0).path());
        assertEquals("CREATE", response.files().get(0).operation());
        assertTrue(response.files().get(0).content().contains("class UserValidator"));
    }

    @Test
    @DisplayName("Anti-Truncation Gate (D008): rejects lazy truncation stop-marker in content")
    void testAntiTruncationGateRejection() {
        String rawOutput = """
                {
                  "summary": "Truncated update",
                  "rationale": "Lazy update",
                  "scope_status": "SUFFICIENT",
                  "missing_files": [],
                  "files": [
                    {
                      "path": "src/main/Service.java",
                      "operation": "MODIFY",
                      "mode": "FULL_CONTENT",
                      "content": "public class Service {\\n// ... rest of implementation\\n}",
                      "patch_blocks": []
                    }
                  ]
                }
                """;

        assertThrows(LazyTruncationDetectedException.class, () ->
                parser.parse(rawOutput, "gemini-3.8-flash-medium")
        );
    }

    @Test
    @DisplayName("Parses SCOPE_INSUFFICIENT signal from agy CLI for Duhem-Quine escalation")
    void testParseScopeInsufficient() {
        String rawOutput = """
                {
                  "summary": "Need additional interface file",
                  "rationale": "Missing repository contract",
                  "scope_status": "SCOPE_INSUFFICIENT",
                  "missing_files": ["src/main/IRepository.java"],
                  "files": []
                }
                """;

        DeepSeekResponse response = parser.parse(rawOutput, "gemini-3.8-pro");

        assertNotNull(response);
        assertEquals(ScopeStatus.SCOPE_INSUFFICIENT, response.scopeStatus());
        assertEquals(1, response.missingFiles().size());
        assertEquals("src/main/IRepository.java", response.missingFiles().get(0));
    }

    @Test
    @DisplayName("D003 Gate: LocalAgyOutputParser uses shared CTRL-CHAR sanitizer for raw multiline JSON strings")
    void testParseUnescapedControlCharsInMarkdownJson() {
        String rawOutput = "Thinking...\n```json\n"
                + "{\n"
                + "  \"summary\": \"Multiline CLI patch\",\n"
                + "  \"rationale\": \"Line 1\nLine 2\",\n"
                + "  \"scope_status\": \"SUFFICIENT\",\n"
                + "  \"missing_files\": [],\n"
                + "  \"files\": [\n"
                + "    {\n"
                + "      \"path\": \"src/main/Multiline.java\",\n"
                + "      \"operation\": \"CREATE\",\n"
                + "      \"mode\": \"FULL_CONTENT\",\n"
                + "      \"content\": \"public class Multiline {\n\tpublic int x() {\r\n\t\treturn 42;\n\t}\n}\",\n"
                + "      \"patch_blocks\": []\n"
                + "    }\n"
                + "  ]\n"
                + "}\n"
                + "```\n";

        DeepSeekResponse response = parser.parse(rawOutput, "deepseek-chat");

        assertNotNull(response);
        assertEquals("Multiline CLI patch", response.summary());
        assertEquals("Line 1\nLine 2", response.rationale());
        assertEquals("public class Multiline {\n\tpublic int x() {\r\n\t\treturn 42;\n\t}\n}", response.files().get(0).content());
    }

    @Test
    @DisplayName("Gate 23-1 (D003/D008): embedded ```json/``` fences inside content parse cleanly with and without outer fence")
    void gate23_1_embeddedCodeFencesInsideContentDoNotBreakExtraction() {
        String coreJson = "{\n"
                + "  \"summary\": \"Add README with JSON example\",\n"
                + "  \"rationale\": \"Documents API payload\",\n"
                + "  \"scope_status\": \"SUFFICIENT\",\n"
                + "  \"missing_files\": [],\n"
                + "  \"files\": [\n"
                + "    {\n"
                + "      \"path\": \"README.md\",\n"
                + "      \"operation\": \"CREATE\",\n"
                + "      \"mode\": \"FULL_CONTENT\",\n"
                + "      \"content\": \"# API Guide\\n```json\\n{\\\"k\\\":\\\"v\\\"}\\n```\\nEnd\",\n"
                + "      \"patch_blocks\": []\n"
                + "    }\n"
                + "  ]\n"
                + "}";

        // Variant A: wrapped in outer ```json fence with ANSI CSI + CLI noise
        String wrappedOutput = "\u001B[?25l\u001B[32mLoaded cached credentials\u001B[0m\n"
                + "Thinking...\n"
                + "```json\n"
                + coreJson + "\n"
                + "```\n"
                + "\u001B[2KFinished task in 1.8s\n";

        DeepSeekResponse wrappedResponse = parser.parse(wrappedOutput, "gemini-3.8-flash-medium");
        assertEquals("Add README with JSON example", wrappedResponse.summary());
        assertEquals(ScopeStatus.SUFFICIENT, wrappedResponse.scopeStatus());
        assertEquals(1, wrappedResponse.files().size());
        assertEquals("# API Guide\n```json\n{\"k\":\"v\"}\n```\nEnd", wrappedResponse.files().get(0).content());

        // Variant B: NO outer fence, CLI noise before/after (old contains("```json") sliced inside "content" -> Unexpected character '\')
        String unfencedOutput = "\u001B[36mStarting worker remotecli3\u001B[0m\n"
                + coreJson + "\n"
                + "Done.\n";

        DeepSeekResponse unfencedResponse = parser.parse(unfencedOutput, "gemini-3.8-flash-medium");
        assertEquals("Add README with JSON example", unfencedResponse.summary());
        assertEquals("# API Guide\n```json\n{\"k\":\"v\"}\n```\nEnd", unfencedResponse.files().get(0).content());

        // Variant C: outer ```json fence + raw unescaped newlines putting embedded ``` at line start inside "content"
        String rawMultilineWithEmbeddedFence = "Thinking...\n```json\n"
                + "{\n"
                + "  \"summary\": \"Raw multiline docs\",\n"
                + "  \"rationale\": \"Multiline embedded fence\",\n"
                + "  \"scope_status\": \"SUFFICIENT\",\n"
                + "  \"files\": [\n"
                + "    {\n"
                + "      \"path\": \"docs/GUIDE.md\",\n"
                + "      \"operation\": \"CREATE\",\n"
                + "      \"mode\": \"FULL_CONTENT\",\n"
                + "      \"content\": \"# Guide\n```json\n{\\\"k\\\":\\\"v\\\"}\n```\nTail\"\n"
                + "    }\n"
                + "  ]\n"
                + "}\n"
                + "```\nDone.\n";

        DeepSeekResponse rawMultilineResponse = parser.parse(rawMultilineWithEmbeddedFence, "gemini-3.8-flash-medium");
        assertEquals("Raw multiline docs", rawMultilineResponse.summary());
        assertEquals("# Guide\n```json\n{\"k\":\"v\"}\n```\nTail", rawMultilineResponse.files().get(0).content());
    }

    @Test
    @DisplayName("Gate 23-2 (D003/D008): CLI prose with {noise}, unrelated JSON, and ```java blocks before/after target patch")
    void gate23_2_proseNoiseAndExtraneousJavaFencesDoNotCorruptTargetPatch() {
        String noisyCliOutput = "\u001B[1;33m[info] Booting {worker-4} with {\"debug\": true} and stray { brace\u001B[0m\n"
                + "Here is a snippet I analyzed:\n"
                + "```java\n"
                + "public class Reference {\n"
                + "    String note = \"{\\\"summary\\\": \\\"not-a-patch\\\"}\";\n"
                + "    char q = '\"';\n"
                + "}\n"
                + "```\n"
                + "Applying patch now:\n"
                + "```json\n"
                + "{\n"
                + "  \"summary\": \"Implement target parser fix\",\n"
                + "  \"rationale\": \"Isolated from prose noise\",\n"
                + "  \"scope_status\": \"SUFFICIENT\",\n"
                + "  \"missing_files\": [],\n"
                + "  \"files\": [\n"
                + "    {\n"
                + "      \"path\": \"src/main/Target.java\",\n"
                + "      \"operation\": \"MODIFY\",\n"
                + "      \"mode\": \"FULL_CONTENT\",\n"
                + "      \"content\": \"public class Target { int ok() { return 1; } }\"\n"
                + "    }\n"
                + "  ]\n"
                + "}\n"
                + "```\n"
                + "Example usage:\n"
                + "```java\n"
                + "new Target().ok();\n"
                + "```\n"
                + "Metrics: {elapsed=2.1s, status=ok}\n";

        DeepSeekResponse response = parser.parse(noisyCliOutput, "gemini-3.8-flash-medium");
        assertNotNull(response);
        assertEquals("Implement target parser fix", response.summary());
        assertEquals(ScopeStatus.SUFFICIENT, response.scopeStatus());
        assertEquals(1, response.files().size());
        assertEquals("src/main/Target.java", response.files().get(0).path());
        assertEquals("public class Target { int ok() { return 1; } }", response.files().get(0).content());

        // Also verify unfenced target JSON surrounded by {noise} and ```java blocks
        String unfencedNoisyOutput = "[cli] context {noise} and {\"meta\": 1}\n"
                + "```java\nclass Before { void f() {} }\n```\n"
                + "{\"summary\": \"Unfenced target\", \"scope_status\": \"SUFFICIENT\", \"files\": ["
                + "{\"path\": \"src/main/U.java\", \"operation\": \"CREATE\", \"mode\": \"FULL_CONTENT\", \"content\": \"class U {}\"}]}\n"
                + "```java\nclass After { void g() {} }\n```\n"
                + "Done {footer}\n";

        DeepSeekResponse unfencedResponse = parser.parse(unfencedNoisyOutput, "gemini-3.8-flash-medium");
        assertEquals("Unfenced target", unfencedResponse.summary());
        assertEquals("src/main/U.java", unfencedResponse.files().get(0).path());
    }

    @Test
    @DisplayName("Gate 23-3 (D008/D010): genuinely truncated CLI JSON is deterministically rejected without fabrication")
    void gate23_3_genuinelyTruncatedCliOutputIsRejected() {
        String truncatedWithNoise = "[info] {\"debug\": true}\n"
                + "```json\n"
                + "{\n"
                + "  \"summary\": \"Halfway cut off\",\n"
                + "  \"scope_status\": \"SUFFICIENT\",\n"
                + "  \"files\": [\n"
                + "    {\n"
                + "      \"path\": \"src/main/First.java\",\n"
                + "      \"operation\": \"CREATE\",\n"
                + "      \"mode\": \"FULL_CONTENT\",\n"
                + "      \"content\": \"public class First {}\"\n"
                + "    },\n"
                + "    {\n"
                + "      \"path\": \"src/main/Second.java\",\n"
                + "      \"operation\": \"CREATE\",\n"
                + "      \"mode\": \"FULL_CONTENT\",\n"
                + "      \"content\": \"public class Second { // cut off mid-stream";

        assertThrows(IllegalArgumentException.class, () ->
                parser.parse(truncatedWithNoise, "gemini-3.8-flash-medium")
        );
    }

    @Test
    @DisplayName("Gate 24-3 (D003/D010): LocalAgyOutputParser.parse performs single-pass extraction+parse without redundant extractJson or double readTree")
    void gate24_3_singlePassExtractionAndParseWithoutDoublePass() throws Exception {
        ObjectMapper spyMapper = spy(new ObjectMapper());
        DeepSeekPatchParser spyPatchParser = spy(new DeepSeekPatchParser(spyMapper));
        LocalAgyOutputParser singlePassParser = new LocalAgyOutputParser(spyPatchParser);

        String wrappedOutput = "\u001B[32mLoaded profile remotecli4\u001B[0m\n"
                + "Thinking...\n"
                + "```json\n"
                + "{\n"
                + "  \"summary\": \"Single pass fix\",\n"
                + "  \"rationale\": \"Matches \\d+ without double parse\",\n"
                + "  \"scope_status\": \"SUFFICIENT\",\n"
                + "  \"files\": [\n"
                + "    {\n"
                + "      \"path\": \"src/main/OnePass.java\",\n"
                + "      \"operation\": \"CREATE\",\n"
                + "      \"mode\": \"FULL_CONTENT\",\n"
                + "      \"content\": \"public class OnePass {}\"\n"
                + "    }\n"
                + "  ]\n"
                + "}\n"
                + "```\n"
                + "Done.\n";

        DeepSeekResponse response = singlePassParser.parse(wrappedOutput, "gemini-3.8-flash-medium");

        assertEquals("Single pass fix", response.summary());
        assertEquals("Matches \\d+ without double parse", response.rationale());
        assertEquals(ScopeStatus.SUFFICIENT, response.scopeStatus());
        assertTrue(response.completionTokens() > 0, "Estimated completion tokens must remain populated");
        verify(spyPatchParser, never()).extractJson(anyString());
        verify(spyMapper, times(1)).readTree(anyString());

        // Public sanitizeOutput(String) contract remains intact
        String sanitized = singlePassParser.sanitizeOutput(wrappedOutput);
        assertTrue(sanitized.startsWith("{") && sanitized.endsWith("}"));
        assertTrue(sanitized.contains("\"Single pass fix\""));
    }
}
