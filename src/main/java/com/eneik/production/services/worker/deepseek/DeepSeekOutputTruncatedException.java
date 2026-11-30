package com.eneik.production.services.worker.deepseek;

/**
 * Thrown when DeepSeek API output is truncated at the token budget
 * (finish_reason="length" or JsonEOFException during response parsing).
 */
public class DeepSeekOutputTruncatedException extends RuntimeException {
    private final String model;
    private final String finishReason;
    private final int completionTokens;

    public DeepSeekOutputTruncatedException(String message, String model, String finishReason, int completionTokens) {
        super(message);
        this.model = model;
        this.finishReason = finishReason;
        this.completionTokens = completionTokens;
    }

    public DeepSeekOutputTruncatedException(String message, String model, String finishReason, int completionTokens, Throwable cause) {
        super(message, cause);
        this.model = model;
        this.finishReason = finishReason;
        this.completionTokens = completionTokens;
    }

    public String getModel() {
        return model;
    }

    public String getFinishReason() {
        return finishReason;
    }

    public int getCompletionTokens() {
        return completionTokens;
    }
}
