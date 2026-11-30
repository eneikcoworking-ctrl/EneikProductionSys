package com.eneik.production.services.worker.agy;

import com.eneik.production.services.worker.deepseek.DeepSeekPatchParser;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Parses raw stdout output from the local agy CLI process.
 * Extracts the payload and delegates to DeepSeekPatchParser to enforce the Popperian Anti-Truncation Gate (D008).
 */
@Component
public class LocalAgyOutputParser {

    private static final Logger log = LoggerFactory.getLogger(LocalAgyOutputParser.class);

    private final DeepSeekPatchParser patchParser;

    public LocalAgyOutputParser(DeepSeekPatchParser patchParser) {
        this.patchParser = patchParser != null ? patchParser : new DeepSeekPatchParser();
    }

    public LocalAgyOutputParser() {
        this(new DeepSeekPatchParser());
    }

    /**
     * Parses raw output from agy CLI and constructs a sovereign DeepSeekResponse.
     * Enforces Anti-Truncation Gate and validates file operations.
     */
    public DeepSeekResponse parse(String rawOutput, String model) {
        if (rawOutput == null || rawOutput.isBlank()) {
            throw new IllegalArgumentException("agy CLI output is empty or null");
        }

        String jsonCandidate = sanitizeOutput(rawOutput);
        // Estimate token counts from character lengths for accounting
        int approxPromptTokens = 0;
        int approxCompletionTokens = jsonCandidate.length() / 4;

        return patchParser.parse(jsonCandidate, 0, approxPromptTokens, approxCompletionTokens, model);
    }

    /**
     * Cleans up CLI headers, spinners, ANSI CSI escape codes, or wrapper noise before JSON parsing
     * using the shared string-aware JSON extractor in DeepSeekPatchParser (D003/D008).
     */
    public String sanitizeOutput(String output) {
        if (output == null) {
            return "";
        }
        return patchParser.extractJson(output);
    }
}
