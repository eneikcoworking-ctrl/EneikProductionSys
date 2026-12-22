package com.eneik.production.services.worker.agy;

import com.eneik.production.services.worker.security.AgyWorkerSecurityGuard;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Command builder for invoking the local agy CLI within sovereign execution pools.
 * Enforces Raz Deontic Gate (D006) on the execution user and routes model by Cynefin domain.
 */
@Component
public class LocalAgyCommandBuilder {

    // Pass 1 Operator directive (2026-12-22): Hydrogen Low/Medium banned for Factory code & architecture.
    public static final String DEFAULT_FLASH_MODEL = "Gemini 4 Neon (Medium)";
    public static final String DEFAULT_PRO_MODEL = "Gemini 4 Neon (High)";
    public static final String DEFAULT_COMPLEX_MODEL = "Gemini 4 Carbon (Medium)";
    public static final String DEFAULT_ESCALATED_COMPLEX_MODEL = "Gemini 4 Carbon (High)";
    public static final String DEFAULT_REMOTECLI3_BIN = "/home/remotecli3/.local/bin/agy";
    public static final String DEFAULT_ROOT_BIN = "/usr/local/bin/agy";
    public static final int DEFAULT_TIMEOUT_SECONDS = 180;

    /**
     * Resolves the appropriate model name according to Dave Snowden's Cynefin framework (attempt #1):
     * - 'complex' / 'chaotic' -> Gemini 4 Carbon (Medium)
     * - 'complicated' -> Gemini 4 Neon (High)
     * - 'clear', 'simple', or default -> Gemini 4 Neon (Medium)
     * Hydrogen Low/Medium are strictly banned for code/architecture.
     */
    public String resolveModel(String cynefinDomain) {
        return resolveModel(cynefinDomain, 1);
    }

    /**
     * Resolves the model with automatic one-rung escalation on attempt >= 2:
     * - 'complex' / 'chaotic': Carbon (Medium) -> Carbon (High)
     * - 'complicated': Neon (High) -> Carbon (Medium)
     * - 'clear' / 'simple' / default: Neon (Medium) -> Neon (High)
     */
    public String resolveModel(String cynefinDomain, int attempt) {
        boolean escalate = attempt >= 2;
        if ("complex".equalsIgnoreCase(cynefinDomain) || "chaotic".equalsIgnoreCase(cynefinDomain)) {
            return escalate ? DEFAULT_ESCALATED_COMPLEX_MODEL : DEFAULT_COMPLEX_MODEL;
        }
        if ("complicated".equalsIgnoreCase(cynefinDomain)) {
            return escalate ? DEFAULT_COMPLEX_MODEL : DEFAULT_PRO_MODEL;
        }
        return escalate ? DEFAULT_PRO_MODEL : DEFAULT_FLASH_MODEL;
    }

    /**
     * Resolves the default binary path for a given user profile.
     */
    public String resolveBinaryPath(String executionUser) {
        if ("root".equalsIgnoreCase(executionUser)) {
            return DEFAULT_ROOT_BIN;
        }
        return DEFAULT_REMOTECLI3_BIN;
    }

    /**
     * Builds the process argument list for executing agy CLI.
     * Enforces Raz Deontic Gate: throws ExclusionaryReasonViolationException if executionUser is forbidden.
     */
    public List<String> buildCommand(String executionUser, String binaryPath, String model, String prompt) {
        AgyWorkerSecurityGuard.validateWorkerExecutionUser(executionUser);

        List<String> command = new ArrayList<>();
        String bin = (binaryPath != null && !binaryPath.isBlank()) ? binaryPath : resolveBinaryPath(executionUser);
        String targetModel = (model != null && !model.isBlank()) ? model : DEFAULT_FLASH_MODEL;

        if ("root".equalsIgnoreCase(executionUser)) {
            command.add(bin);
        } else {
            // For remotecli3 or other unprivileged users, run via sudo -n -u <user>
            command.add("sudo");
            command.add("-n");
            command.add("-u");
            command.add(executionUser);
            command.add(bin);
        }

        command.add("--model");
        command.add(targetModel);
        command.add("--dangerously-skip-permissions");
        command.add("-p");
        command.add(prompt != null ? prompt : "");

        return command;
    }

    /**
     * Overload taking only executionUser, cynefinDomain, and prompt.
     */
    public List<String> buildCommand(String executionUser, String cynefinDomain, String prompt) {
        String model = resolveModel(cynefinDomain);
        String bin = resolveBinaryPath(executionUser);
        return buildCommand(executionUser, bin, model, prompt);
    }
}
