package com.eneik.production.services.worker.verification;

public record VerificationResult(
        boolean passed,
        int exitCode,
        String output,
        String errorSignature,
        int testsRun,
        int testsPassed,
        int testsFailed,
        boolean redToGreenVerified
) {
    /** Backwards-compatible 4-arg constructor preserving existing callers and tests. */
    public VerificationResult(boolean passed, int exitCode, String output, String errorSignature) {
        this(passed, exitCode, output, errorSignature, 0, 0, 0, false);
    }

    public static VerificationResult success(String output) {
        return new VerificationResult(true, 0, output, null, 0, 0, 0, false);
    }

    public static VerificationResult success(int exitCode, String output) {
        return new VerificationResult(true, exitCode, output, null, 0, 0, 0, false);
    }

    public static VerificationResult successWithCounts(int exitCode, String output,
                                                       int testsRun, int testsPassed, int testsFailed,
                                                       boolean redToGreenVerified) {
        return new VerificationResult(true, exitCode, output, null, testsRun, testsPassed, testsFailed, redToGreenVerified);
    }

    public static VerificationResult failure(int exitCode, String output, String errorSignature) {
        return new VerificationResult(false, exitCode, output, errorSignature, 0, 0, 0, false);
    }

    public static VerificationResult failureWithCounts(int exitCode, String output, String errorSignature,
                                                       int testsRun, int testsPassed, int testsFailed) {
        return new VerificationResult(false, exitCode, output, errorSignature, testsRun, testsPassed, testsFailed, false);
    }
}
