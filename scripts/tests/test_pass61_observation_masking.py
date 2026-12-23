#!/usr/bin/env python3
"""Pass 6.1 tests: JetBrains-style Simple Observation Masking in sovereign_host_bridge.py."""
from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, "/opt/EneikProductionSys/scripts")
import sovereign_host_bridge as bridge


def test_mask_retry_observations_compresses_verbose_maven_log_and_preserves_brief_and_skeleton():
    noisy_maven = "\n".join(
        [f"[INFO] Downloading artifact {i}" for i in range(90)]
        + [
            "[ERROR] Tests run: 5, Failures: 1, Errors: 0 <<< FAILURE! - in com.acme.NoteTest",
            "org.opentest4j.AssertionFailedError: expected: <400> but was: <201>",
            "    at org.junit.jupiter.api.AssertionFailureBuilder.build(AssertionFailureBuilder.java:151)",
            "    at java.base/jdk.internal.reflect.NativeMethodAccessorImpl.invoke(NativeMethodAccessorImpl.java:77)",
            "    at com.acme.NoteService.create(NoteService.java:42)",
            "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test",
            "[ERROR] -> [Help 1]",
        ]
    )
    task_section = (
        "### TASK DEFINITION\n"
        "LINEAGE ENVELOPE: Реализовать REST API заметок на Python 3.12\n"
        "### 1-HOP CONTRACT SKELETON (LARGER/CodeNib, 0-tok, HEAD=abc123)\n"
        "- `app/storage.py` [python]\n"
        "  def save_note(self, title: str) -> int\n\n"
    )
    prompt = (
        task_section
        + "### PREVIOUS ATTEMPT FEEDBACK (POPPER D008):\n"
        + noisy_maven
        + "\n\n### REQUIRED JSON OUTPUT FORMAT\n{\"files\": []}"
    )

    masked, stats = bridge.mask_retry_observations(prompt, attempt=2)
    assert stats["masked"] is True
    assert stats["omitted_lines"] >= 60
    assert stats["chars_saved"] > 1000

    # Brief, LineageEnvelope, and 1-hop skeleton MUST remain byte-for-byte intact
    assert task_section in masked
    assert "### REQUIRED JSON OUTPUT FORMAT" in masked

    # Verbose Maven noise & framework frames stripped; real assertion & product frame preserved
    assert "[INFO] Downloading artifact" not in masked
    assert "AssertionFailureBuilder.java" not in masked
    assert "Failed to execute goal" not in masked
    assert "AssertionFailedError: expected: <400> but was: <201>" in masked
    assert "com.acme.NoteService.create(NoteService.java:42)" in masked
    assert "[observation masked:" in masked

    feedback_part = masked.split("### PREVIOUS ATTEMPT FEEDBACK (POPPER D008):\n", 1)[1].split("\n### REQUIRED", 1)[0]
    assert len(feedback_part.splitlines()) <= bridge.OBSERVATION_MASK_MAX_LINES


def test_mask_retry_observations_noop_on_short_prompt():
    short_prompt = (
        "### TASK DEFINITION\nCreate health endpoint.\n"
        "### PREVIOUS ATTEMPT FEEDBACK (POPPER D008):\n"
        "AssertionError: expected 200 got 500\n"
    )
    masked, stats = bridge.mask_retry_observations(short_prompt, attempt=1)
    assert masked == short_prompt
    assert stats["masked"] is False
    assert stats["omitted_lines"] == 0
