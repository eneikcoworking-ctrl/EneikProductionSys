package com.eneik.production.services.worker.agy;

import com.eneik.production.services.worker.deepseek.DeepSeekPatchParser;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import org.springframework.stereotype.Component;

/**
 * Parses raw stdout output from the local agy CLI process.
 * Delegates single-pass JSON extraction and Anti-Truncation Gate (D008) to DeepSeekPatchParser.
 */
@Component
public class LocalAgyOutputParser {

    private final DeepSeekPatchParser patchParser;

    public LocalAgyOutputParser(DeepSeekPatchParser patchParser) {
        this.patchParser = patchParser != null ? patchParser : new DeepSeekPatchParser();
    }

    public LocalAgyOutputParser() {
        this(new DeepSeekPatchParser());
    }

    /**
     * Parses raw output from agy CLI and constructs a sovereign DeepSeekResponse in a single pass.
     * Enforces Anti-Truncation Gate and validates file operations.
     */
    public DeepSeekResponse parse(String rawOutput, String model) {
        return parse(rawOutput, model, 0, 0, -1);
    }

    /**
     * Parses raw output from agy CLI while preserving real bridge-measured token accounting.
     */
    public DeepSeekResponse parse(String rawOutput, String model, int cachedTokens, int promptTokens, int completionTokens) {
        if (rawOutput == null || rawOutput.isBlank()) {
            throw new IllegalArgumentException("agy CLI output is empty or null");
        }
        return patchParser.parse(rawOutput, cachedTokens, promptTokens, completionTokens, model);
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
