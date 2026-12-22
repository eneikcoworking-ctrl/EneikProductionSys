package com.eneik.production.services.worker.agy;

import com.eneik.production.services.worker.worktree.ExclusionaryReasonViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LocalAgyCommandBuilderTest {

    private final LocalAgyCommandBuilder builder = new LocalAgyCommandBuilder();

    @Test
    @DisplayName("Cynefin Model Routing (Pass 1): Hydrogen banned; clear->Neon(M), complicated->Neon(H), complex/chaotic->Carbon(M) with attempt escalation")
    void testCynefinRouting() {
        assertEquals("Gemini 4 Carbon (Medium)", builder.resolveModel("complex"));
        assertEquals("Gemini 4 Carbon (Medium)", builder.resolveModel("COMPLEX"));
        assertEquals("Gemini 4 Carbon (Medium)", builder.resolveModel("chaotic"));
        assertEquals("Gemini 4 Neon (High)", builder.resolveModel("complicated"));
        assertEquals("Gemini 4 Neon (Medium)", builder.resolveModel("clear"));
        assertEquals("Gemini 4 Neon (Medium)", builder.resolveModel("simple"));
        assertEquals("Gemini 4 Neon (Medium)", builder.resolveModel(null));

        // Attempt 2 auto-escalation
        assertEquals("Gemini 4 Neon (High)", builder.resolveModel("clear", 2));
        assertEquals("Gemini 4 Carbon (Medium)", builder.resolveModel("complicated", 2));
        assertEquals("Gemini 4 Carbon (High)", builder.resolveModel("complex", 2));
    }

    @Test
    @DisplayName("Command generation for remotecli3 includes sudo -n -u remotecli3 and Neon/Carbon model")
    void testRemotecli3CommandGeneration() {
        List<String> cmd = builder.buildCommand("remotecli3", "complicated", "Refactor backend service");

        assertEquals("sudo", cmd.get(0));
        assertEquals("-n", cmd.get(1));
        assertEquals("-u", cmd.get(2));
        assertEquals("remotecli3", cmd.get(3));
        assertEquals("/home/remotecli3/.local/bin/agy", cmd.get(4));
        assertTrue(cmd.contains("--model"));
        assertTrue(cmd.contains("Gemini 4 Neon (High)"));
        assertTrue(cmd.contains("--dangerously-skip-permissions"));
        assertTrue(cmd.contains("-p"));
        assertTrue(cmd.contains("Refactor backend service"));
    }

    @Test
    @DisplayName("Command generation for root runs directly without sudo")
    void testRootCommandGeneration() {
        List<String> cmd = builder.buildCommand("root", "complex", "Architectural redesign");

        assertEquals("/usr/local/bin/agy", cmd.get(0));
        assertTrue(cmd.contains("--model"));
        assertTrue(cmd.contains("Gemini 4 Carbon (Medium)"));
        assertTrue(cmd.contains("--dangerously-skip-permissions"));
        assertTrue(cmd.contains("-p"));
        assertTrue(cmd.contains("Architectural redesign"));
    }

    @Test
    @DisplayName("Raz Deontic Gate: building command for remotecli or remotecli2 throws ExclusionaryReasonViolationException")
    void testForbiddenUsersThrow() {
        assertThrows(ExclusionaryReasonViolationException.class, () ->
                builder.buildCommand("remotecli", "clear", "test prompt")
        );
        assertThrows(ExclusionaryReasonViolationException.class, () ->
                builder.buildCommand("remotecli2", "complex", "test prompt")
        );
    }
}
