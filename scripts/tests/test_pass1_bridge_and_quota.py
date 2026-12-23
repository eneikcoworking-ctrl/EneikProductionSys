import io
import json
import sys
from pathlib import Path
from unittest import mock

import pytest

SCRIPTS_DIR = Path("/opt/EneikProductionSys/scripts")
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import autonomous_factory_relay as relay
import sovereign_host_bridge as bridge


def test_hydrogen_banned_and_claude_forbidden():
    assert bridge.normalize_model_name("Gemini 4 Hydrogen (Medium)") == "Gemini Neon (Medium)"
    assert bridge.normalize_model_name("Gemini 4 Hydrogen (Low)") == "Gemini Neon (Medium)"
    assert bridge.normalize_model_name("deepseek-flash") == "Gemini Neon (Medium)"
    assert bridge.normalize_model_name("Gemini 4 Neon (High)") == "Gemini Neon (High)"
    assert bridge.normalize_model_name("Gemini Neon (High)") == "Gemini Neon (High)"
    assert bridge.normalize_model_name("Gemini 4 Carbon (Medium)") == "Gemini Carbon (Medium)"
    assert bridge.normalize_model_name("Gemini 4 Carbon (High)") == "Gemini Carbon (High)"

    with pytest.raises(ValueError):
        bridge.normalize_model_name("claude-sonnet-4")
    with pytest.raises(ValueError):
        bridge.normalize_model_name("anthropic/claude-opus")


def test_select_agy_models_respects_requested_model_and_attempt_escalation():
    assert bridge.select_agy_models("Gemini 4 Neon (Medium)", {"attempt": 1}) == [
        "Gemini Neon (Medium)",
        "Gemini Neon (High)",
    ]
    assert bridge.select_agy_models("Gemini 4 Neon (Medium)", {"attempt": 2}) == [
        "Gemini Neon (High)",
        "Gemini Carbon (Medium)",
    ]
    assert bridge.select_agy_models("Gemini 4 Neon (High)", {"attempt": 1}) == [
        "Gemini Neon (High)",
        "Gemini Carbon (Medium)",
    ]
    assert bridge.select_agy_models("Gemini 4 Neon (High)", {"attempt": 2}) == [
        "Gemini Carbon (Medium)",
        "Gemini Carbon (High)",
    ]
    assert bridge.select_agy_models("Gemini 4 Carbon (Medium)", {"escalate": True}) == [
        "Gemini Carbon (High)",
    ]
    # Legacy Hydrogen request must never leak Hydrogen into the cascade
    cascade = bridge.select_agy_models("Gemini 4 Hydrogen (Medium)", {"attempt": 1})
    assert all("hydrogen" not in m.lower() for m in cascade)


def test_quota_governor_pauses_below_30_pct(tmp_path):
    cache_file = tmp_path / "agy_usage_cache.json"
    cache_file.write_text(
        json.dumps(
            {
                "account_primary": {
                    "parsed": True,
                    "alive": True,
                    "five_hour_pct": 29,
                    "weekly_pct": 80,
                }
            }
        ),
        encoding="utf-8",
    )
    ok, reason, _ = bridge.check_quota_governor(
        account_key="account_primary", min_5h_pct=30, cache_path=cache_file
    )
    assert ok is False
    assert "quota_governor_5h_reserve" in reason

    cache_file.write_text(
        json.dumps(
            {
                "account_primary": {
                    "parsed": True,
                    "alive": True,
                    "five_hour_pct": 30,
                    "weekly_pct": 80,
                }
            }
        ),
        encoding="utf-8",
    )
    ok2, reason2, _ = bridge.check_quota_governor(
        account_key="account_primary", min_5h_pct=30, cache_path=cache_file
    )
    assert ok2 is True
    assert reason2 == "ok"


def test_task_token_budget_hard_cap(tmp_path):
    tokens_file = tmp_path / "task_tokens.json"
    lock_file = tmp_path / "task_tokens.lock"
    tid = "task-abc-123"

    ok, spent, cap = bridge.check_task_token_budget(
        tid, max_tokens=100_000, tokens_file=tokens_file, lock_file=lock_file
    )
    assert ok is True and spent == 0 and cap == 100_000

    total = bridge.record_task_tokens(
        tid, 60_000, model="Gemini 4 Neon (Medium)", tokens_file=tokens_file, lock_file=lock_file
    )
    assert total == 60_000
    ok, spent, _ = bridge.check_task_token_budget(
        tid, max_tokens=100_000, tokens_file=tokens_file, lock_file=lock_file
    )
    assert ok is True and spent == 60_000

    total = bridge.record_task_tokens(
        tid, 50_000, model="Gemini 4 Neon (High)", tokens_file=tokens_file, lock_file=lock_file
    )
    assert total == 110_000
    ok, spent, _ = bridge.check_task_token_budget(
        tid, max_tokens=100_000, tokens_file=tokens_file, lock_file=lock_file
    )
    assert ok is False and spent == 110_000


def test_run_agy_stream_json_sends_full_prompt_over_stdin_without_truncation_and_extracts_usage(tmp_path):
    large_prompt = "A" * 70_000 + "__MIDDLE_SENTINEL_MUST_NOT_BE_TRUNCATED__" + "B" * 70_000
    assert len(large_prompt.encode("utf-8")) > 140_000

    captured_stdin_chunks = []

    class CaptureStdin:
        def write(self, data):
            captured_stdin_chunks.append(data)
            return len(data)

        def flush(self):
            pass

        def close(self):
            pass

    written_stdin = CaptureStdin()
    ndjson_stdout = "\n".join(
        [
            json.dumps({"event": "init", "conversation_id": "conv-pid-isolated-42"}),
            json.dumps(
                {
                    "event": "step_update",
                    "step_update": {
                        "step_type": "agent_response",
                        "text_delta": '{"summary":"ok","files":[]}',
                    },
                }
            ),
            json.dumps(
                {
                    "event": "result",
                    "result": {
                        "status": "OK",
                        "response": '{"summary":"ok","files":[]}',
                        "usage": {
                            "input_tokens": 12000,
                            "output_tokens": 450,
                            "cache_read_tokens": 8000,
                            "total_tokens": 12450,
                        },
                    },
                }
            ),
        ]
    ) + "\n"

    class FakePopen:
        def __init__(self, cmd, **kwargs):
            self.cmd = cmd
            self.pid = 999999
            self.returncode = 0
            self.stdin = written_stdin
            self.stdout = io.StringIO(ndjson_stdout)
            self.stderr = io.StringIO("")

        def poll(self):
            return 0

        def wait(self, timeout=None):
            return 0

        def kill(self):
            pass

    captured_cmds = []

    def fake_popen(cmd, **kwargs):
        captured_cmds.append(cmd)
        return FakePopen(cmd, **kwargs)

    with mock.patch.object(bridge.subprocess, "Popen", side_effect=fake_popen):
        res = bridge.run_agy_stream_json(
            "root",
            "Gemini 4 Neon (High)",
            large_prompt,
            timeout_sec=30,
            sandbox_dir=str(tmp_path),
        )

    assert res["ok"] is True
    assert res["conversation_id"] == "conv-pid-isolated-42"
    assert res["usage"]["total_tokens"] == 12450
    assert "--input-format" in captured_cmds[0]
    assert "--output-format" in captured_cmds[0]
    assert "-p" not in captured_cmds[0]

    sent_payload = json.loads("".join(captured_stdin_chunks).strip())
    sent_content = sent_payload["message"]["content"]
    assert "__MIDDLE_SENTINEL_MUST_NOT_BE_TRUNCATED__" in sent_content
    assert len(sent_content) == len(large_prompt)


def test_relay_is_decommissioned_zero_llm_calls():
    assert relay.RELAY_DECOMMISSIONED is True
    with mock.patch.object(relay, "execute_relay_round") as mock_round, mock.patch.object(relay, "log"):
        relay.main()
        mock_round.assert_not_called()


def test_pass51_judge_agy_endpoint_uses_gemini_subscription_and_blocks_claude():
    import threading
    import urllib.error
    import urllib.request

    server = bridge.ThreadingHTTPServer(("127.0.0.1", 0), bridge.SovereignBridgeHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()

    try:
        fake_res = {
            "ok": True,
            "timed_out": False,
            "exit_code": 0,
            "stdout": "VERDICT: CORROBORATED\nREASON: Exact match",
            "stderr": "",
            "usage": {"input_tokens": 9000, "output_tokens": 250, "cache_read_tokens": 4000},
            "conversation_id": "conv-judge-1",
        }
        with mock.patch.object(bridge.budget_guard, "is_factory_paused", return_value=(False, "")), \
             mock.patch.object(bridge, "check_quota_governor", return_value=(True, "ok", {})), \
             mock.patch.object(bridge.budget_guard, "can_use_agy", return_value=(True, "ok")), \
             mock.patch.object(bridge.budget_guard, "record_agy_usage", return_value=9250) as m_rec, \
             mock.patch.object(bridge, "run_agy_stream_json", return_value=fake_res) as m_run:

            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/judge-agy",
                data=json.dumps({"prompt": "Judge diff", "mode": "text", "model": "Gemini Neon (High)"}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req) as resp:
                data = json.loads(resp.read().decode("utf-8"))
            assert data["ok"] is True
            assert "CORROBORATED" in data["text"]
            assert data["provider"] == "agy:Gemini Neon (High)"
            assert data["tokensUsed"] == 9250
            m_run.assert_called_once()
            m_rec.assert_called_once()

            # Claude model must be strictly forbidden (HTTP 403)
            bad_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/judge-agy",
                data=json.dumps({"prompt": "Judge diff", "model": "claude-sonnet-4"}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            try:
                urllib.request.urlopen(bad_req)
                assert False, "Expected HTTP 403 for Claude model"
            except urllib.error.HTTPError as e:
                assert e.code == 403
    finally:
        server.shutdown()
        server.server_close()


def test_pass66_mask_retry_observations_never_amputates_original_task_brief():
    verbose_refutation = "\n".join([f"Refutation detail line {i}: verbose trace" for i in range(45)])
    brief_body = (
        "Сервис замеров на Python 3.12 stdlib.\n"
        "Endpoints:\n"
        "- GET /health -> 200 OK\n"
        "- POST /measurements -> 201 Created, validates numeric value\n"
        "- GET /measurements -> 200 OK\n"
    )
    # Case 1: New Pass 6.6 explicit ### ORIGINAL TASK BRIEF heading
    prompt_v2 = (
        "### TASK DEFINITION\n"
        "### BLIND ADVERSARIAL JUDGE REFUTATION FEEDBACK (Attempt #2/2, escalated to Carbon):\n"
        f"{verbose_refutation}\n\n"
        "### ORIGINAL TASK BRIEF\n"
        f"{brief_body}\n"
        "### EXISTING FILES IN SCOPE:\napp/server.py\n"
    )
    masked_v2, stats_v2 = bridge.mask_retry_observations(prompt_v2, attempt=2)
    assert stats_v2["masked"] is True
    assert "### ORIGINAL TASK BRIEF" in masked_v2
    assert "POST /measurements" in masked_v2
    assert "GET /health" in masked_v2

    # Case 2: Legacy format without ### before Original task brief: (defense in depth)
    prompt_legacy = (
        "### TASK DEFINITION\n"
        "### BLIND ADVERSARIAL JUDGE REFUTATION FEEDBACK (Attempt #2/2):\n"
        f"{verbose_refutation}\n\n"
        "Original task brief:\n"
        f"{brief_body}\n"
        "### EXISTING FILES IN SCOPE:\napp/server.py\n"
    )
    masked_legacy, stats_legacy = bridge.mask_retry_observations(prompt_legacy, attempt=2)
    assert stats_legacy["masked"] is True
    assert "Original task brief:" in masked_legacy
    assert "POST /measurements" in masked_legacy
    assert "GET /health" in masked_legacy


def test_pass66_select_agy_models_no_double_shift_when_pre_escalated():
    # When Java LocalAgyCommandBuilder already shifted Neon Medium -> Neon High on attempt=2,
    # the bridge must NOT shift a second time to Carbon Medium.
    cascade = bridge.select_agy_models(
        "Gemini 4 Neon (High)",
        {"attempt": 2, "escalate": False, "modelPreEscalated": True},
    )
    assert cascade == ["Gemini Neon (High)", "Gemini Carbon (Medium)"]


def test_pass66_verify_worktree_disables_pyc_and_cleans_container_on_timeout():
    import subprocess
    import threading
    import urllib.error
    import urllib.request

    server = bridge.ThreadingHTTPServer(("127.0.0.1", 0), bridge.SovereignBridgeHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()

    captured_cmds = []

    def fake_run(cmd, **kwargs):
        captured_cmds.append(cmd)
        if cmd[:2] == ["docker", "run"]:
            raise subprocess.TimeoutExpired(cmd=cmd, timeout=280)
        return subprocess.CompletedProcess(cmd, 0, stdout="removed", stderr="")

    try:
        with mock.patch.object(bridge.subprocess, "run", side_effect=fake_run):
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/verify-worktree",
                data=json.dumps({
                    "worktreePath": "/tmp/fake-wt",
                    "command": ["python3", "-m", "unittest", "discover", "-s", "tests"],
                }).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            try:
                urllib.request.urlopen(req)
                assert False, "Expected HTTP 500 on timeout"
            except urllib.error.HTTPError as e:
                assert e.code == 500
                body = json.loads(e.read().decode("utf-8"))
                assert body["exitCode"] == 124

        assert len(captured_cmds) == 2
        run_cmd, rm_cmd = captured_cmds[0], captured_cmds[1]
        assert "-e" in run_cmd and "PYTHONDONTWRITEBYTECODE=1" in run_cmd
        assert "--name" in run_cmd
        cname = run_cmd[run_cmd.index("--name") + 1]
        assert cname.startswith("eneik-verify-")
        assert rm_cmd == ["docker", "rm", "-f", cname]
        # Ensure python bootstrap strips stale .pyc and runs with -B
        sh_script = run_cmd[-1]
        assert "*.pyc" in sh_script
        assert "python -B" in sh_script
    finally:
        server.shutdown()
        server.server_close()
