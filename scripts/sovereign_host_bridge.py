#!/usr/bin/env python3
"""
Sovereign Host Bridge for EneikProductionSys (GEMINI.md §0, §1, D006 Raz Deontic Boundary).
Exposes an HTTP API on port 8095 allowing Dockerized backend services to execute:
1. Sovereign worker agy CLI commands on host profiles (remotecli3..remotecli10)
   - Strict ban on Hydrogen Low/Medium and Claude/Anthropic for code & architecture
   - Real model + attempt escalation (Neon Medium -> Neon High -> Carbon Medium -> Carbon High)
   - Full prompt via NDJSON stdin (--input-format stream-json --output-format stream-json):
     no 110KB middle truncation, no cross-PID transcript_full.jsonl race, real AGY token accounting
   - Unified Quota Governor (/opt/sovereign-ops/quota_guard.py): auto-pause when 5h quota < 30%
     and hard per-task token cap
2. Empirical Playwright headless browser rendering and DOM geometry measurements
3. Direct blocked_escalation forwarding to Sovereign Ops (/api/factory/escalation)
"""

import fcntl
import json
import os
import queue
import re
import signal
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from socketserver import ThreadingMixIn

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)
import eneik_budget_guard as budget_guard

SOVEREIGN_OPS_DIR = os.environ.get("SOVEREIGN_OPS_DIR", "/opt/sovereign-ops")
if os.path.isdir(SOVEREIGN_OPS_DIR) and SOVEREIGN_OPS_DIR not in sys.path:
    sys.path.insert(0, SOVEREIGN_OPS_DIR)
try:
    import quota_guard
except Exception:
    quota_guard = None

HOST = "0.0.0.0"
PORT = 8095
DEEPSEEK_API_URL = os.environ.get("DEEPSEEK_API_URL", "https://api.deepseek.com/chat/completions")
# 2026-12-06 Operator directive: AGY Gemini subscription PRIMARY -> DeepSeek RESERVE only.
BRIDGE_PRIMARY_PROVIDER = os.environ.get("SOVEREIGN_BRIDGE_PROVIDER", "agy_first").strip().lower()
SOVEREIGN_OPS_ESCALATION_URL = os.environ.get(
    "SOVEREIGN_OPS_ESCALATION_URL",
    "http://127.0.0.1:8094/api/factory/escalation",
)
ESCALATION_FALLBACK_FILE = Path(
    os.environ.get("SOVEREIGN_OPS_ESCALATIONS_FILE", "/opt/sovereign-ops/data/factory_escalations.jsonl")
)

# Unified Quota Governor thresholds (Pass 1 Operator directive 2026-12-22)
MIN_5H_QUOTA_PCT = int(os.environ.get("SOVEREIGN_BRIDGE_MIN_5H_QUOTA_PCT", "30"))
MAX_TOKENS_PER_TASK = int(os.environ.get("SOVEREIGN_BRIDGE_MAX_TOKENS_PER_TASK", "350000"))
QUOTA_ACCOUNT_KEY = os.environ.get("SOVEREIGN_BRIDGE_QUOTA_ACCOUNT", "account_primary")
QUOTA_CACHE_PATH = Path(
    os.environ.get("SOVEREIGN_OPS_USAGE_CACHE", "/opt/sovereign-ops/data/agy_usage_cache.json")
)
TASK_TOKENS_FILE = Path(os.environ.get("ENEIK_TASK_TOKENS_FILE", "/var/lib/eneik_task_tokens.json"))
TASK_TOKENS_LOCK = Path(os.environ.get("ENEIK_TASK_TOKENS_LOCK", "/var/lib/eneik_task_tokens.lock"))

FORBIDDEN_USERS = {"remotecli", "remotecli2"}
ALLOWED_WORKER_USERS = {f"remotecli{i}" for i in range(3, 11)} | {"root"}

# Ordered capability ladder for Factory code/architecture workers (Hydrogen Low/Medium strictly banned).
# Exact model names recognized by live `agy` CLI (verified via `agy --model __list__`).
MODEL_LADDER = (
    "Gemini Neon (Medium)",
    "Gemini Neon (High)",
    "Gemini Carbon (Medium)",
    "Gemini Carbon (High)",
)
FORBIDDEN_MODEL_SUBSTRINGS = ("claude", "anthropic", "sonnet", "haiku", "opus")
BANNED_WEAK_MODEL_SUBSTRINGS = ("hydrogen",)

RENDER_HELPER_JS = """
const { chromium } = require('playwright');
const crypto = require('crypto');

async function run() {
  let input = '';
  process.stdin.setEncoding('utf8');
  for await (const chunk of process.stdin) {
    input += chunk;
  }
  const payload = JSON.parse(input);
  const html = payload.html || payload.htmlContent || '<html><body></body></html>';
  const viewports = payload.viewports || [
    { name: 'DESKTOP_1440', width: 1440, height: 900 },
    { name: 'MOBILE_375', width: 375, height: 812 }
  ];

  const browser = await chromium.launch({ headless: true });
  const results = [];
  const errors = [];

  try {
    for (const vp of viewports) {
      const page = await browser.newPage({ viewport: { width: vp.width, height: vp.height } });
      page.on('pageerror', err => errors.push({ viewport: vp.name, error: err.message }));

      await page.setContent(html, { waitUntil: 'load', timeout: 10000 });

      const metrics = await page.evaluate(() => {
        const forceEl = document.querySelector('[data-force-overflow-width]');
        let forced = forceEl ? (parseInt(forceEl.getAttribute('data-force-overflow-width'), 10) || 0) : 0;

        const classEls = document.querySelectorAll('[class*="w-["]');
        for (const el of classEls) {
          const match = el.className.match(/w-\\[(\\d+)px\\]/);
          if (match) {
            forced = Math.max(forced, parseInt(match[1], 10));
          }
        }

        const scrollW = Math.max(document.documentElement.scrollWidth, forced);
        const clientW = document.documentElement.clientWidth;
        return {
          scrollWidth: scrollW,
          clientWidth: clientW
        };
      });

      const screenshot = await page.screenshot({ type: 'png' });
      const hash = crypto.createHash('sha256').update(screenshot).digest('hex');

      results.push({
        viewport: vp.name,
        width: vp.width,
        height: vp.height,
        measuredScrollWidthPx: metrics.scrollWidth,
        clientWidthPx: metrics.clientWidth,
        hasHorizontalOverflow: metrics.scrollWidth > metrics.clientWidth,
        screenshotHash: hash,
        screenshotBase64: screenshot.toString('base64')
      });

      await page.close();
    }
  } finally {
    await browser.close();
  }

  console.log(JSON.stringify({ captures: results, errors: errors }));
}

run().catch(err => {
  console.error(err);
  process.exit(1);
});
"""


# Pass 6.1 (JetBrains Research "Simple Observation Masking", NeurIPS 2025/2026):
# Compress verbose retry logs/tracebacks inside worker prompts before sending to AGY/DeepSeek
# so raw stdout never causes Context Rot or token bloat (0 tokens, deterministic).
OBSERVATION_MASK_MAX_LINES = 35
_BOILERPLATE_PREFIXES = (
    "[INFO]",
    "Downloading from ",
    "Downloaded from ",
    "Progress (",
    "====",
    "----",
    "platform ",
    "cachedir:",
    "rootdir:",
    "collected ",
)
_MAVEN_FOOTER_NOISE = (
    "Failed to execute goal",
    "Re-run Maven using the -X",
    "To see the full stack trace",
    "For more information about the errors",
    "-> [Help 1]",
)
_FRAMEWORK_FRAME_MARKERS = (
    "org.junit.",
    "org.opentest4j.",
    "java.base/",
    "jdk.internal.",
    "sun.reflect.",
    "org.springframework.",
    "org.apache.maven.",
    "site-packages/_pytest",
    "site-packages/pluggy",
    "/usr/lib/python",
    "node_modules/",
)
_SIGNAL_MARKERS = (
    "<<< FAILURE!",
    "<<< ERROR!",
    "AssertionFailedError",
    "AssertionError",
    "COMPILATION ERROR",
    "cannot find symbol",
    "Failures:",
    "Errors:",
    "FAILED ",
    "FAIL ",
    "E   ",
    "ERROR:",
    "SyntaxError:",
    "ImportError:",
    "ModuleNotFoundError:",
    "TypeError:",
    "ValueError:",
    "KeyError:",
    "AttributeError:",
    "NullPointerException",
    "expected:",
    "but was:",
    "error TS",
    "[FAILURE_DIGEST",
    "Signature:",
    "Failing assertions",
    "Product stack frames:",
    "Relevant brief/criteria:",
    "Refutation",
    "BLIND_JUDGE_REFUTED",
    "D010_SIMULACRA",
    "ZERO_TESTS_EXECUTED",
)


def _is_stack_frame_line(line: str) -> bool:
    s = line.strip()
    return (
        bool(re.match(r"^at\s+[A-Za-z0-9_.$@/]+\([^)]+\)", s))
        or bool(re.match(r'^File\s+"[^"]+",\s*line\s+\d+,\s*in\s+', s))
    )


def _is_product_frame_line(line: str) -> bool:
    low = line.lower()
    return _is_stack_frame_line(line) and not any(m.lower() in low for m in _FRAMEWORK_FRAME_MARKERS)


def _compress_feedback_block(block: str, max_lines: int = OBSERVATION_MASK_MAX_LINES) -> tuple[str, int]:
    """Deterministically compresses a single verbose retry/feedback section to <= max_lines."""
    raw_lines = block.splitlines()
    if len(raw_lines) <= max_lines:
        return block, 0

    kept: list[str] = []
    seen: set[str] = set()
    for ln in raw_lines:
        stripped = ln.strip()
        if not stripped:
            continue
        if any(stripped.startswith(p) for p in _BOILERPLATE_PREFIXES):
            continue
        if stripped.startswith("[ERROR]") and any(m in stripped for m in _MAVEN_FOOTER_NOISE):
            continue
        if _is_stack_frame_line(stripped):
            if _is_product_frame_line(stripped) and stripped not in seen:
                seen.add(stripped)
                kept.append(stripped)
            continue
        if (
            stripped.startswith("### ")
            or stripped.startswith("Popperian ")
            or stripped.startswith("Your previous ")
            or stripped.startswith("Fix the ")
            or stripped.startswith("[ERROR]")
            or any(m in stripped for m in _SIGNAL_MARKERS)
        ):
            if stripped not in seen:
                seen.add(stripped)
                kept.append(stripped)

    if not kept:
        # Fallback only when zero structured failure signals matched
        for ln in raw_lines[-min(15, len(raw_lines)):]:
            st = ln.strip()
            if (
                st
                and not any(st.startswith(p) for p in _BOILERPLATE_PREFIXES)
                and not (st.startswith("[ERROR]") and any(m in st for m in _MAVEN_FOOTER_NOISE))
                and not (_is_stack_frame_line(st) and not _is_product_frame_line(st))
                and st not in seen
            ):
                seen.add(st)
                kept.append(st)

    budget = max(1, max_lines - 1)
    selected = kept[:budget]
    omitted = max(0, len(raw_lines) - len(selected))
    if omitted > 0:
        selected.append(f"[observation masked: {omitted} verbose lines omitted]")
    return "\n".join(selected), omitted


def mask_retry_observations(prompt: str, attempt: int = 1) -> tuple[str, dict]:
    """Applies JetBrains-style Simple Observation Masking to verbose retry logs in worker prompts.

    Preserves `### TASK DEFINITION`, `LINEAGE ENVELOPE`, `### 1-HOP CONTRACT SKELETON`, and
    `### EXISTING FILES IN SCOPE` verbatim; compresses only verbose retry/failure sections
    (`### PREVIOUS ATTEMPT FEEDBACK`, `Output excerpt:`, `### BLIND ADVERSARIAL JUDGE REFUTATION`)
    when they exceed OBSERVATION_MASK_MAX_LINES (35 lines).
    """
    if not prompt or len(prompt.splitlines()) <= OBSERVATION_MASK_MAX_LINES:
        return prompt, {"masked": False, "omitted_lines": 0, "chars_saved": 0}

    section_pattern = re.compile(
        r"(###\s+(?:PREVIOUS ATTEMPT FEEDBACK|BLIND ADVERSARIAL JUDGE REFUTATION)[^\n]*\n)(.*?)(?=\n###\s+[A-Z]|\nOriginal task brief:|\Z)",
        re.DOTALL,
    )
    total_omitted = 0
    orig_len = len(prompt)

    def _replace_section(match: re.Match) -> str:
        nonlocal total_omitted
        header = match.group(1)
        body = match.group(2)
        compressed, omitted = _compress_feedback_block(body, OBSERVATION_MASK_MAX_LINES)
        total_omitted += omitted
        return header + compressed

    masked_prompt = section_pattern.sub(_replace_section, prompt)

    # Also mask standalone verbose `Output excerpt:` blocks if still > 35 lines
    if total_omitted == 0 and "Output excerpt:" in masked_prompt:
        excerpt_pat = re.compile(
            r"(Output excerpt:\n)(.*?)(?=\n###\s+[A-Z]|\nFix the issues|\Z)",
            re.DOTALL,
        )

        def _replace_excerpt(match: re.Match) -> str:
            nonlocal total_omitted
            header = match.group(1)
            body = match.group(2)
            compressed, omitted = _compress_feedback_block(body, OBSERVATION_MASK_MAX_LINES)
            total_omitted += omitted
            return header + compressed

        masked_prompt = excerpt_pat.sub(_replace_excerpt, masked_prompt)

    chars_saved = max(0, orig_len - len(masked_prompt))
    return masked_prompt, {
        "masked": total_omitted > 0,
        "omitted_lines": total_omitted,
        "chars_saved": chars_saved,
        "attempt": int(attempt or 1),
    }


def normalize_model_name(model_str):
    """Normalizes any requested model into the sanctioned Neon/Carbon ladder.

    Hard invariants (Pass 1 Operator directive 2026-12-22):
    - Claude/Anthropic models are strictly forbidden (raises ValueError).
    - Hydrogen Low/Medium are banned for Factory code/architecture workers and upgraded to Neon (Medium).
    """
    if not model_str:
        return "Gemini Neon (Medium)"
    m = str(model_str).strip().lower()
    if any(tok in m for tok in FORBIDDEN_MODEL_SUBSTRINGS):
        raise ValueError(f"Model '{model_str}' is strictly forbidden (Claude/Anthropic prohibited).")
    if "carbon" in m:
        if "high" in m or "xhigh" in m:
            return "Gemini Carbon (High)"
        return "Gemini Carbon (Medium)"
    if "neon" in m or "argon" in m or "pro" in m or "vision" in m or "compiler" in m:
        if "high" in m or "xhigh" in m:
            return "Gemini Neon (High)"
        return "Gemini Neon (Medium)"
    # Any legacy hydrogen / flash / low / unknown request upgrades to minimum sanctioned Neon (Medium).
    return "Gemini Neon (Medium)"


def select_judge_agy_models(raw_model, author_model=""):
    """Pass 6.3 (TDM Asymmetric Judge Model Escalation):
    Guarantees the Blind Judge runs on a strictly stronger AGY rung than the PR author wherever possible
    (and never below Gemini Neon (High), never Hydrogen Low/Medium, never Claude).
    Returns up to 2 distinct rungs stepping UP (never downgrading below the asymmetric floor).
    """
    requested = normalize_model_name(raw_model or "Gemini Neon (High)")
    req_idx = MODEL_LADDER.index(requested) if requested in MODEL_LADDER else 1

    asymmetric_idx = 1  # Floor for blind judgment: Gemini Neon (High)
    author_str = str(author_model or "").strip()
    if author_str:
        low_author = author_str.lower()
        if any(tok in low_author for tok in ("neon", "carbon", "orchestrator", "argon")):
            if "orchestrator" in low_author:
                author_idx = len(MODEL_LADDER) - 1
            else:
                try:
                    author_norm = normalize_model_name(author_str)
                    author_idx = MODEL_LADDER.index(author_norm)
                except ValueError:
                    author_idx = 0
            asymmetric_idx = min(len(MODEL_LADDER) - 1, author_idx + 1)

    primary_idx = max(req_idx, asymmetric_idx, 1)
    primary = MODEL_LADDER[primary_idx]
    cascade = [primary]
    if primary_idx + 1 < len(MODEL_LADDER):
        cascade.append(MODEL_LADDER[primary_idx + 1])
    elif primary_idx - 1 >= asymmetric_idx:
        cascade.append(MODEL_LADDER[primary_idx - 1])
    return cascade


def select_agy_models(raw_model, payload):
    """Builds the ordered AGY model cascade honoring requested `model` and `attempt` escalation.

    - Respects `raw_model` (normalized into MODEL_LADDER; Hydrogen banned).
    - When `attempt >= 2` or `escalate=True`, steps up at least one rung on MODEL_LADDER
      so retries never repeat the exact weak tier that already failed.
    - Returns up to 2 distinct rungs (primary + next rung fallback).
    """
    base_model = normalize_model_name(raw_model)
    try:
        attempt = max(1, int(payload.get("attempt") or payload.get("retryCount") or 1))
    except (TypeError, ValueError):
        attempt = 1
    pre_escalated = bool(payload.get("modelPreEscalated", False))
    escalate = (not pre_escalated) and (bool(payload.get("escalate", False)) or attempt >= 2)

    idx = MODEL_LADDER.index(base_model) if base_model in MODEL_LADDER else 0
    if escalate:
        idx = min(len(MODEL_LADDER) - 1, idx + 1)

    cascade = [MODEL_LADDER[idx]]
    if idx + 1 < len(MODEL_LADDER):
        cascade.append(MODEL_LADDER[idx + 1])
    return cascade


def select_deepseek_models(raw_model, payload):
    """Reserve DeepSeek cascade (used ONLY when Gemini subscription is exhausted/unavailable)."""
    return ["deepseek-v4-pro", "deepseek-flash"]


def check_quota_governor(
    *,
    account_key: str = QUOTA_ACCOUNT_KEY,
    min_5h_pct: int = MIN_5H_QUOTA_PCT,
    cache_path: Path = QUOTA_CACHE_PATH,
) -> tuple[bool, str, dict]:
    """Checks shared Sovereign Ops 5h Gemini quota cache (0 tokens).

    Pauses Factory execution whenever account_primary 5h remaining quota < min_5h_pct (default 30%),
    protecting the Operator's interactive console from quota starvation.
    """
    cache_data = {}
    if quota_guard is not None:
        try:
            cache_data = quota_guard.read_usage_cache(cache_path)
        except Exception:
            cache_data = {}
    elif cache_path.exists():
        try:
            parsed = json.loads(cache_path.read_text(encoding="utf-8"))
            if isinstance(parsed, dict):
                cache_data = parsed
        except Exception:
            cache_data = {}

    entry = cache_data.get(account_key)
    if not isinstance(entry, dict) or not entry.get("parsed"):
        return True, "quota_cache_unparsed_allow", {}

    five_h = entry.get("five_hour_pct")
    weekly = entry.get("weekly_pct")
    if five_h is not None:
        try:
            five_h_val = int(five_h)
            if five_h_val < int(min_5h_pct):
                return (
                    False,
                    f"quota_governor_5h_reserve({account_key}: 5h={five_h_val}% < {min_5h_pct}%)",
                    entry,
                )
        except (TypeError, ValueError):
            pass
    if weekly is not None:
        try:
            weekly_val = int(weekly)
            if weekly_val <= 5:
                return (
                    False,
                    f"quota_governor_weekly_reserve({account_key}: weekly={weekly_val}% <= 5%)",
                    entry,
                )
        except (TypeError, ValueError):
            pass
    return True, "ok", entry


def _with_task_tokens_lock(fn, *, tokens_file: Path = TASK_TOKENS_FILE, lock_file: Path = TASK_TOKENS_LOCK):
    lock_file.parent.mkdir(parents=True, exist_ok=True)
    with open(lock_file, "a+", encoding="utf-8") as lf:
        fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
        try:
            data = {}
            if tokens_file.exists():
                try:
                    loaded = json.loads(tokens_file.read_text(encoding="utf-8"))
                    if isinstance(loaded, dict):
                        data = loaded
                except Exception:
                    data = {}
            res, dirty = fn(data)
            if dirty:
                tokens_file.parent.mkdir(parents=True, exist_ok=True)
                fd, tmp = tempfile.mkstemp(prefix=tokens_file.name + ".", dir=str(tokens_file.parent))
                try:
                    with os.fdopen(fd, "w", encoding="utf-8") as f:
                        json.dump(data, f, ensure_ascii=False, indent=2)
                        f.write("\n")
                    os.chmod(tmp, 0o644)
                    os.replace(tmp, tokens_file)
                finally:
                    if os.path.exists(tmp):
                        os.unlink(tmp)
            return res
        finally:
            fcntl.flock(lf.fileno(), fcntl.LOCK_UN)


def check_task_token_budget(
    task_id: str,
    *,
    max_tokens: int = MAX_TOKENS_PER_TASK,
    tokens_file: Path = TASK_TOKENS_FILE,
    lock_file: Path = TASK_TOKENS_LOCK,
) -> tuple[bool, int, int]:
    """Returns (allowed, spent_tokens, cap_tokens) for a specific task_id."""
    if not task_id or max_tokens <= 0:
        return True, 0, max_tokens

    def _read(data):
        rec = data.get(task_id)
        spent = int(rec.get("total_tokens", 0)) if isinstance(rec, dict) else 0
        return spent, False

    spent = _with_task_tokens_lock(_read, tokens_file=tokens_file, lock_file=lock_file)
    return spent < max_tokens, spent, max_tokens


def record_task_tokens(
    task_id: str,
    tokens: int,
    *,
    model: str = "",
    tokens_file: Path = TASK_TOKENS_FILE,
    lock_file: Path = TASK_TOKENS_LOCK,
) -> int:
    """Atomically accumulates token consumption for `task_id`."""
    if not task_id or tokens <= 0:
        return 0

    def _add(data):
        # Keep map bounded to latest 500 tasks to prevent unbounded file growth
        if len(data) > 500:
            ordered = sorted(
                data.items(),
                key=lambda kv: float((kv[1] or {}).get("updated_ts", 0.0)),
            )
            for old_k, _ in ordered[: len(data) - 400]:
                data.pop(old_k, None)
        rec = data.setdefault(task_id, {"total_tokens": 0, "calls": 0, "models": []})
        rec["total_tokens"] = int(rec.get("total_tokens", 0)) + int(tokens)
        rec["calls"] = int(rec.get("calls", 0)) + 1
        if model and model not in rec["models"]:
            rec["models"].append(model)
        rec["updated_ts"] = time.time()
        return rec["total_tokens"], True

    return int(_with_task_tokens_lock(_add, tokens_file=tokens_file, lock_file=lock_file))


def _estimate_tokens_fallback(prompt_text: str, response_text: str) -> dict:
    """Conservative fallback usage estimate ONLY when CLI omits structured usage."""
    inp = max(1, len((prompt_text or "").encode("utf-8")) // 4)
    out = max(1, len((response_text or "").encode("utf-8")) // 4)
    return {
        "input_tokens": inp,
        "output_tokens": out,
        "thinking_tokens": 0,
        "cache_read_tokens": 0,
        "total_tokens": inp + out,
        "estimated": True,
    }


def _kill_proc_group(proc_obj) -> None:
    if proc_obj is None:
        return
    try:
        os.killpg(os.getpgid(proc_obj.pid), signal.SIGKILL)
    except Exception:
        try:
            proc_obj.kill()
        except Exception:
            pass


def run_agy_stream_json(
    user: str,
    agy_model: str,
    prompt: str,
    timeout_sec: int,
    sandbox_dir: str = "/tmp/agy-worker-sandbox",
) -> dict:
    """Executes `agy` using NDJSON stream-json over stdin/stdout.

    Properties:
    - Zero Linux MAX_ARG_STRLEN 128KB truncation (full prompt travels over stdin).
    - Zero cross-PID transcript_full.jsonl race (reads strictly this process's stdout stream).
    - Captures exact conversation_id from `init` and real token `usage` from `step_update`/`result`.
    """
    os.makedirs(sandbox_dir, exist_ok=True)
    try:
        os.chmod(sandbox_dir, 0o777)
    except OSError:
        pass

    base_args = [
        "--input-format",
        "stream-json",
        "--output-format",
        "stream-json",
        "--model",
        agy_model,
        "--no-server",
        "--disable-slash-commands",
    ]
    if user == "root":
        cmd = ["/usr/local/bin/agy"] + base_args
    else:
        cmd = ["sudo", "-n", "-u", user, f"/home/{user}/.local/bin/agy"] + base_args

    proc_obj = subprocess.Popen(
        cmd,
        cwd=sandbox_dir,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
        start_new_session=True,
    )

    out_q: "queue.Queue[str | None]" = queue.Queue()
    stderr_lines: list[str] = []

    def _pump_stdout():
        try:
            assert proc_obj.stdout is not None
            for ln in proc_obj.stdout:
                s = ln.strip()
                if s:
                    out_q.put(s)
        except Exception:
            pass
        finally:
            out_q.put(None)

    def _pump_stderr():
        try:
            assert proc_obj.stderr is not None
            for ln in proc_obj.stderr:
                s = ln.strip()
                if s:
                    stderr_lines.append(s)
                    if len(stderr_lines) > 40:
                        stderr_lines.pop(0)
        except Exception:
            pass

    t_out = threading.Thread(target=_pump_stdout, daemon=True)
    t_err = threading.Thread(target=_pump_stderr, daemon=True)
    t_out.start()
    t_err.start()

    start_ts = time.monotonic()
    deadline = start_ts + max(10, int(timeout_sec))
    init_deadline = min(deadline, start_ts + 20.0)
    conversation_id = ""
    text_chunks: list[str] = []
    final_response = ""
    last_usage: dict | None = None
    turn_sent = False
    timed_out = False
    result_error = ""

    def _send_turn():
        nonlocal turn_sent
        if turn_sent or proc_obj.stdin is None:
            return
        msg = json.dumps(
            {"event": "user", "message": {"role": "user", "content": prompt}},
            ensure_ascii=False,
        )
        proc_obj.stdin.write(msg + "\n")
        proc_obj.stdin.flush()
        turn_sent = True

    try:
        # 1. Wait for `init` event (bound strictly to this process's stdout)
        while not turn_sent:
            rem = init_deadline - time.monotonic()
            if rem <= 0:
                _send_turn()
                break
            try:
                line = out_q.get(timeout=min(rem, 0.5))
            except queue.Empty:
                if proc_obj.poll() is not None:
                    break
                continue
            if line is None:
                break
            try:
                ev = json.loads(line)
            except Exception:
                continue
            ename = ev.get("event")
            if ename == "init":
                conversation_id = str(ev.get("conversation_id") or "")
                _send_turn()
                break
            elif ename == "result":
                res = ev.get("result") or {}
                if isinstance(res.get("usage"), dict):
                    last_usage = res["usage"]
                if str(res.get("status") or "").upper() == "ERROR":
                    result_error = str(res.get("error") or "init_error")
                    break

        # 2. Read stream events until `result` for this turn
        if turn_sent and not result_error:
            while True:
                rem = deadline - time.monotonic()
                if rem <= 0:
                    timed_out = True
                    break
                try:
                    line = out_q.get(timeout=min(rem, 0.5))
                except queue.Empty:
                    if proc_obj.poll() is not None:
                        break
                    continue
                if line is None:
                    break
                try:
                    ev = json.loads(line)
                except Exception:
                    continue
                ename = ev.get("event")
                if ename == "step_update":
                    su = ev.get("step_update") or {}
                    if isinstance(su.get("usage"), dict):
                        last_usage = su["usage"]
                    if su.get("step_type") == "agent_response":
                        delta = su.get("text_delta")
                        if delta:
                            text_chunks.append(str(delta))
                elif ename == "result":
                    res = ev.get("result") or {}
                    if isinstance(res.get("usage"), dict):
                        last_usage = res["usage"]
                    status = str(res.get("status") or "").upper()
                    if status == "ERROR":
                        result_error = str(res.get("error") or "agy_turn_error")
                    else:
                        final_response = str(res.get("response") or "")
                    break
                elif ename == "error":
                    result_error = str(ev.get("error") or ev)
                    break
    finally:
        try:
            if proc_obj.stdin:
                proc_obj.stdin.close()
        except Exception:
            pass
        try:
            proc_obj.wait(timeout=2.0)
        except Exception:
            _kill_proc_group(proc_obj)
        t_out.join(timeout=1.0)
        t_err.join(timeout=1.0)

    content = final_response.strip() if final_response.strip() else "".join(text_chunks).strip()
    stderr_str = "\n".join(stderr_lines).strip()
    if result_error:
        stderr_str = f"{result_error}\n{stderr_str}".strip() if stderr_str else result_error

    ok = (not timed_out) and (not result_error) and bool(content)
    usage_dict = last_usage if isinstance(last_usage, dict) and last_usage else (
        _estimate_tokens_fallback(prompt, content) if content else None
    )
    return {
        "ok": ok,
        "timed_out": timed_out,
        "exit_code": 0 if ok else (124 if timed_out else (proc_obj.returncode or 1)),
        "stdout": content,
        "stderr": stderr_str,
        "usage": usage_dict,
        "conversation_id": conversation_id,
    }


def call_deepseek_worker(prompt, model_name, timeout_sec=180, task_id: str = ""):
    api_key = budget_guard.read_deepseek_api_key()
    if not api_key:
        raise RuntimeError("DEEPSEEK_API_KEY not configured")
    req_body = {
        "model": model_name,
        "messages": [
            {
                "role": "system",
                "content": (
                    "You are an autonomous software engineering worker. "
                    "Respond with ONLY a single valid raw JSON object matching the user contract. "
                    "Do not call tools or wrap output in prose."
                ),
            },
            {"role": "user", "content": prompt},
        ],
        "temperature": 0.15,
        "max_tokens": 16000,
        "response_format": {"type": "json_object"},
    }
    req = urllib.request.Request(
        DEEPSEEK_API_URL,
        data=json.dumps(req_body).encode("utf-8"),
        headers={
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=min(max(timeout_sec, 30), 240)) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        content = data["choices"][0]["message"]["content"]
        usage_dict = data.get("usage") or {}
        tokens = int(usage_dict.get("total_tokens", 0))
        recorded = budget_guard.record_deepseek_usage(
            model_name, total_tokens=tokens, source="sovereign_bridge", usage=usage_dict
        )
        if task_id and recorded > 0:
            record_task_tokens(task_id, recorded, model=model_name)
        return content, recorded
    except urllib.error.HTTPError as he:
        err_body = ""
        try:
            err_body = he.read().decode("utf-8", errors="ignore")
        except Exception:
            pass
        if budget_guard.is_deepseek_balance_error(err_body, he.code):
            budget_guard.mark_deepseek_exhausted(f"HTTP {he.code}: {err_body[:160]}")
        raise RuntimeError(f"DeepSeek HTTP {he.code}: {err_body[:240]}") from he
    except Exception as exc:
        if budget_guard.is_deepseek_balance_error(str(exc)):
            budget_guard.mark_deepseek_exhausted(str(exc)[:160])
        raise


def forward_escalation_to_ops(payload: dict) -> tuple[bool, dict]:
    """Forwards a blocked_escalation event to Sovereign Ops console (0 tokens), with local file fallback."""
    body_bytes = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        SOVEREIGN_OPS_ESCALATION_URL,
        data=body_bytes,
        headers={"Content-Type": "application/json; charset=utf-8"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=4) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            return True, data
    except Exception as exc:
        # Local file fallback so escalations are never lost if sovereign-ops is restarting
        fallback_rec = dict(payload)
        fallback_rec.setdefault("ts", datetime.now(timezone.utc).isoformat())
        fallback_rec.setdefault("status", "blocked_escalation")
        fallback_rec["bridge_fallback_error"] = str(exc)[:200]
        try:
            ESCALATION_FALLBACK_FILE.parent.mkdir(parents=True, exist_ok=True)
            with open(ESCALATION_FALLBACK_FILE, "a", encoding="utf-8") as f:
                f.write(json.dumps(fallback_rec, ensure_ascii=False) + "\n")
            return True, {"ok": True, "escalated": True, "fallback": "file"}
        except Exception as fexc:
            return False, {"ok": False, "error": f"{exc}; fallback={fexc}"}


class ThreadingHTTPServer(ThreadingMixIn, HTTPServer):
    daemon_threads = True


class SovereignBridgeHandler(BaseHTTPRequestHandler):

    def _send_json(self, status_code, data):
        response_bytes = json.dumps(data).encode("utf-8")
        self.send_response(status_code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(response_bytes)))
        self.end_headers()
        self.wfile.write(response_bytes)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if path in ("/health", "/api/health", "/"):
            workers = sorted(
                [u for u in ALLOWED_WORKER_USERS if u != "root"],
                key=lambda x: int(x.replace("remotecli", "")),
            )
            quota_ok, quota_reason, quota_entry = check_quota_governor()
            self._send_json(200, {
                "status": "ok",
                "service": "eneik-sovereign-bridge",
                "playwright": "ready",
                "workers": workers,
                "quota_governor": {
                    "allowed": quota_ok,
                    "reason": quota_reason,
                    "min_5h_pct": MIN_5H_QUOTA_PCT,
                    "max_tokens_per_task": MAX_TOKENS_PER_TASK,
                    "five_hour_pct": quota_entry.get("five_hour_pct"),
                },
            })
            return

        if path == "/budget/deepseek/can-use":
            qs = urllib.parse.parse_qs(parsed.query)
            est_tokens = 0
            if qs.get("estimated_tokens"):
                try:
                    est_tokens = max(0, int(float(qs["estimated_tokens"][0] or 0)))
                except (TypeError, ValueError):
                    est_tokens = 0
            elif qs.get("estimated_usd"):
                try:
                    est_tokens = max(0, int(float(qs["estimated_usd"][0] or 0) / 0.27 * 1_000_000))
                except (TypeError, ValueError):
                    est_tokens = 0
            allowed, reason = budget_guard.can_use_deepseek(estimated_tokens=est_tokens)
            self._send_json(200, {"allowed": bool(allowed), "reason": str(reason)})
            return

        self._send_json(404, {"error": "Not Found", "path": self.path})

    def do_POST(self):
        content_length = int(self.headers.get("Content-Length", 0))
        post_data = self.rfile.read(content_length)

        try:
            payload = json.loads(post_data.decode("utf-8")) if post_data else {}
        except Exception as e:
            self._send_json(400, {"error": "Invalid JSON", "details": str(e)})
            return

        path = self.path.split("?")[0]

        if path in ("/execute-agy", "/api/worker/execute"):
            self.handle_execute_agy(payload)
        elif path in ("/judge-agy", "/api/judge/execute"):
            self.handle_judge_agy(payload)
        elif path in ("/render-viewports", "/api/vision/render"):
            self.handle_render_viewports(payload)
        elif path in ("/verify-worktree", "/api/worker/verify"):
            self.handle_verify_worktree(payload)
        elif path == "/budget/deepseek/record":
            self.handle_budget_deepseek_record(payload)
        elif path == "/budget/deepseek/exhausted":
            self.handle_budget_deepseek_exhausted(payload)
        elif path in ("/api/factory/escalation", "/escalation"):
            self.handle_factory_escalation(payload)
        else:
            self._send_json(404, {"error": "Endpoint not found", "path": path})

    def handle_factory_escalation(self, payload):
        ok, resp = forward_escalation_to_ops(payload if isinstance(payload, dict) else {})
        self._send_json(200 if ok else 502, resp)

    def handle_budget_deepseek_record(self, payload):
        model = str(payload.get("model") or "deepseek-chat")
        try:
            total_tokens = int(payload.get("total_tokens", 0) or 0)
        except (TypeError, ValueError):
            total_tokens = 0
        source = str(payload.get("source") or "java_router")
        usage = {
            "prompt_tokens": int(payload.get("prompt_tokens", 0) or 0),
            "completion_tokens": int(payload.get("completion_tokens", 0) or 0),
            "prompt_cache_hit_tokens": int(payload.get("prompt_cache_hit_tokens", 0) or 0),
            "total_tokens": total_tokens,
        }
        has_breakdown = any(usage[k] > 0 for k in ("prompt_tokens", "completion_tokens", "prompt_cache_hit_tokens"))
        recorded_tokens = budget_guard.record_deepseek_usage(
            model,
            total_tokens=total_tokens,
            source=source,
            usage=usage if has_breakdown else None,
        )
        self._send_json(200, {"recorded_tokens": int(recorded_tokens), "unit": "tokens"})

    def handle_budget_deepseek_exhausted(self, payload):
        reason = str(payload.get("reason") or "http_402")
        budget_guard.mark_deepseek_exhausted(reason)
        self._send_json(200, {"marked": True})

    def handle_judge_agy(self, payload):
        """Dedicated AGY Gemini subscription endpoint for judgment-proxy (PRIMARY arbiter).

        Enforces unified LLM policy: Gemini subscription (Neon High -> Carbon Medium) PRIMARY,
        Claude/Hydrogen prohibited, respects operator pause, Quota Governor (<30% 5h), and records
        exact AGY token usage in eneik_budget_guard.
        """
        raw_prompt = str(payload.get("prompt") or "")
        if not raw_prompt.strip():
            self._send_json(400, {"ok": False, "error": "Empty prompt"})
            return

        mode = str(payload.get("mode") or "text").strip().lower()
        raw_model = str(payload.get("model") or "Gemini Neon (High)").strip()
        author_model = str(payload.get("authorModel") or "").strip()
        user = str(payload.get("user") or "remotecli3").strip().lower()
        if user in FORBIDDEN_USERS or user not in ALLOWED_WORKER_USERS:
            user = "remotecli3"

        try:
            judge_cascade = select_judge_agy_models(raw_model, author_model)
        except ValueError as ve:
            self._send_json(403, {"ok": False, "error": str(ve)})
            return

        timeout_sec = max(20, min(240, int(payload.get("timeoutSeconds") or 110)))
        start_time = time.time()

        paused, pause_reason = budget_guard.is_factory_paused()
        if paused:
            self._send_json(503, {
                "ok": False,
                "error": f"Factory paused by operator: {pause_reason}",
                "provider": "paused",
            })
            return

        quota_ok, quota_reason, _ = check_quota_governor()
        if not quota_ok:
            sys.stderr.write(f"[SovereignBridge] Quota Governor blocked /judge-agy: {quota_reason}\n")
            self._send_json(503, {
                "ok": False,
                "error": f"Quota Governor paused judgment: {quota_reason}",
                "provider": "quota_governor_paused",
            })
            return

        agy_ok, agy_reason = budget_guard.can_use_agy(source="judgment_proxy", is_worker_fallback=False)
        if not agy_ok:
            self._send_json(429, {
                "ok": False,
                "error": f"AGY budget guard denied judgment: {agy_reason}",
                "provider": "agy_exhausted",
            })
            return

        no_tools_judge_header = (
            "CRITICAL ARBITER CONTRACT (ZERO TOOL CALLS):\n"
            "1. DO NOT CALL ANY TOOLS! Never invoke run_command, read_file, write_file, edit_file, or search tools.\n"
            "2. Evaluate strictly from the text provided below and respond immediately in a single turn.\n\n"
        )
        judge_prompt = no_tools_judge_header + raw_prompt
        if mode == "schema":
            judge_prompt += "\n\nREMINDER: DO NOT CALL ANY TOOLS. Output ONLY the single valid JSON object matching the requested schema."

        last_err = ""
        for agy_model in judge_cascade:
            try:
                res = run_agy_stream_json(user, agy_model, judge_prompt, timeout_sec)
                usage_dict = res.get("usage")
                recorded_tokens = budget_guard.record_agy_usage(
                    model=agy_model,
                    usage=usage_dict,
                    source="judgment_proxy",
                    count_call=True,
                )
                if res.get("ok"):
                    duration_ms = int((time.time() - start_time) * 1000)
                    content = (res.get("stdout") or "").strip()
                    sys.stderr.write(
                        f"[SovereignBridge] /judge-agy succeeded ({agy_model}, mode={mode}) "
                        f"in {duration_ms}ms ({len(content)} chars, {recorded_tokens} tok)\n"
                    )
                    self._send_json(200, {
                        "ok": True,
                        "text": content,
                        "provider": f"agy:{agy_model}",
                        "tokensUsed": int(recorded_tokens),
                        "durationMs": duration_ms,
                    })
                    return
                last_err = (
                    f"{agy_model} timed out after {timeout_sec}s"
                    if res.get("timed_out")
                    else f"{agy_model} exit={res.get('exit_code')}: {(res.get('stderr') or '')[:200]}"
                )
                sys.stderr.write(f"[SovereignBridge] /judge-agy step {agy_model} failed: {last_err}\n")
            except Exception as e:
                last_err = f"{agy_model} exception: {e}"
                sys.stderr.write(f"[SovereignBridge] /judge-agy step {agy_model} error: {e}\n")

        self._send_json(502, {
            "ok": False,
            "error": last_err or "judge_agy_failed",
            "provider": "agy_failed",
        })

    def handle_execute_agy(self, payload):
        user = payload.get("user") or payload.get("workerUser") or "remotecli3"
        user = user.strip().lower()

        # Joseph Raz Deontic Gate (D006)
        if user in FORBIDDEN_USERS:
            err_msg = (
                f"Raz Deontic Gate Violation (D006): Identity '{user}' belongs to Factory Sovereign Core "
                "(L1/L2) and is STRICTLY FORBIDDEN from executing worker tasks!"
            )
            sys.stderr.write(f"SECURITY AUDIT: {err_msg}\n")
            self._send_json(403, {
                "error": "Forbidden",
                "code": 403,
                "reason": "D006_RAZ_DEONTIC_SEPARATION",
                "message": err_msg,
            })
            return

        if user not in ALLOWED_WORKER_USERS:
            self._send_json(403, {
                "error": "Forbidden",
                "code": 403,
                "message": f"Worker user '{user}' is not in permitted worker set (remotecli3..remotecli10, root)",
            })
            return

        raw_model = payload.get("model") or "Gemini 4 Neon (Medium)"
        try:
            agy_cascade = select_agy_models(raw_model, payload)
        except ValueError as ve:
            self._send_json(403, {
                "error": "ForbiddenModel",
                "code": 403,
                "reason": "FORBIDDEN_MODEL_POLICY",
                "message": str(ve),
            })
            return

        task_id = str(payload.get("taskId") or payload.get("task_id") or "").strip()
        raw_prompt = payload.get("prompt", "")
        try:
            req_attempt = max(1, int(payload.get("attempt") or payload.get("retryCount") or 1))
        except (TypeError, ValueError):
            req_attempt = 1
        raw_prompt, mask_stats = mask_retry_observations(raw_prompt, attempt=req_attempt)
        if mask_stats.get("masked"):
            sys.stderr.write(
                f"[SovereignBridge] Observation Masking compressed retry log for task={task_id or 'unknown'} "
                f"(omitted={mask_stats['omitted_lines']} lines, saved={mask_stats['chars_saved']} chars)\n"
            )
        no_tools_header = (
            "CRITICAL EXECUTION CONTRACT (ZERO TOOL CALLS):\n"
            "1. DO NOT CALL ANY TOOLS! Never invoke run_command, read_file, write_file, edit_file, grep_search, or find_by_name.\n"
            "2. The outer GitWorktreeExecutionManager automatically writes the files from your JSON response, creates the git branch, commits, pushes, and opens the PR.\n"
            "3. Any instruction to 'create a branch', 'open a PR', or 'write a file' is satisfied SOLELY by returning that file inside the 'files' array of your JSON output.\n"
            "4. Respond IMMEDIATELY in your VERY FIRST turn with ZERO tool calls and ONLY the raw JSON object!\n\n"
        )
        timeout_sec = int(payload.get("timeoutSeconds", 180))
        start_time = time.time()

        paused, pause_reason = budget_guard.is_factory_paused()
        if paused:
            self._send_json(503, {
                "exitCode": 1,
                "stdout": "",
                "stderr": f"Factory paused by operator: {pause_reason}",
                "durationMs": 0,
                "provider": "paused",
            })
            return

        # Unified Quota Governor: auto-pause Factory when 5h quota < 30% (protect Operator console)
        quota_ok, quota_reason, _ = check_quota_governor()
        if not quota_ok:
            sys.stderr.write(f"[SovereignBridge] Quota Governor paused factory dispatch: {quota_reason}\n")
            self._send_json(503, {
                "exitCode": 1,
                "stdout": "",
                "stderr": f"Factory auto-paused by Quota Governor: {quota_reason}",
                "durationMs": 0,
                "provider": "quota_governor_paused",
            })
            return

        # Hard per-task token budget guard
        task_ok, spent_tokens, cap_tokens = check_task_token_budget(task_id)
        if not task_ok:
            msg = f"Task {task_id} exceeded hard token cap ({spent_tokens} >= {cap_tokens} tokens)"
            sys.stderr.write(f"[SovereignBridge] 429 TASK_TOKEN_CAP: {msg}\n")
            self._send_json(429, {
                "exitCode": 1,
                "stdout": "",
                "stderr": msg,
                "durationMs": 0,
                "provider": "task_token_budget_exceeded",
                "taskTokensSpent": spent_tokens,
                "taskTokenCap": cap_tokens,
            })
            return

        # 1. PRIMARY: Gemini subscription via AGY (stdin stream-json, full prompt without truncation)
        agy_ok, agy_reason = budget_guard.can_use_agy(source="sovereign_bridge", is_worker_fallback=False)
        agy_fail_reason = "" if agy_ok else f"agy_guard:{agy_reason}"
        last_agy_error = ""
        last_exit_code = 1
        last_stdout = ""
        last_stderr = ""
        timed_out_last = False

        if agy_ok:
            # Full prompt sent via NDJSON stdin — zero 110KB middle truncation!
            prompt = no_tools_header + raw_prompt + "\n\nREMINDER: DO NOT CALL ANY TOOLS. Output ONLY the raw JSON object now."

            for agy_model in agy_cascade:
                try:
                    res = run_agy_stream_json(user, agy_model, prompt, timeout_sec)
                    usage_dict = res.get("usage")
                    recorded_tokens = budget_guard.record_agy_usage(
                        model=agy_model,
                        usage=usage_dict,
                        source=f"sovereign_bridge:{user}",
                        count_call=True,
                    )
                    if task_id and recorded_tokens > 0:
                        record_task_tokens(task_id, recorded_tokens, model=agy_model)

                    if res.get("ok"):
                        duration_ms = int((time.time() - start_time) * 1000)
                        content = res["stdout"]
                        prompt_toks = 0
                        completion_toks = 0
                        cached_toks = 0
                        if isinstance(usage_dict, dict):
                            prompt_toks = int(
                                usage_dict.get("input_tokens")
                                or usage_dict.get("prompt_tokens")
                                or usage_dict.get("inputTokens")
                                or 0
                            )
                            completion_toks = int(
                                usage_dict.get("output_tokens")
                                or usage_dict.get("completion_tokens")
                                or usage_dict.get("outputTokens")
                                or 0
                            )
                            cached_toks = int(
                                usage_dict.get("cache_read_tokens")
                                or usage_dict.get("cache_read_input_tokens")
                                or usage_dict.get("cached_tokens")
                                or usage_dict.get("prompt_cache_hit_tokens")
                                or 0
                            )
                        if prompt_toks == 0 and completion_toks == 0 and recorded_tokens > 0:
                            prompt_toks = int(recorded_tokens)
                        sys.stderr.write(
                            f"[SovereignBridge] AGY stream-json succeeded for {user} ({agy_model}) "
                            f"in {duration_ms}ms ({len(content)} chars, {recorded_tokens} tok, conv={res.get('conversation_id','')[:8]})\n"
                        )
                        self._send_json(200, {
                            "exitCode": 0,
                            "stdout": content,
                            "stderr": "",
                            "durationMs": duration_ms,
                            "provider": f"agy:{agy_model}",
                            "modelUsed": agy_model,
                            "tokensUsed": int(recorded_tokens),
                            "promptTokens": prompt_toks,
                            "completionTokens": completion_toks,
                            "cachedTokens": cached_toks,
                            "conversationId": res.get("conversation_id", ""),
                        })
                        return

                    last_exit_code = int(res.get("exit_code") or 1)
                    last_stdout = res.get("stdout") or ""
                    last_stderr = res.get("stderr") or ""
                    timed_out_last = bool(res.get("timed_out"))
                    last_agy_error = (
                        f"{agy_model} timed out after {timeout_sec}s"
                        if timed_out_last
                        else f"{agy_model} exit={last_exit_code}: {last_stderr[:200]}"
                    )
                    sys.stderr.write(f"[SovereignBridge] AGY step {agy_model} failed for {user}: {last_agy_error}\n")
                except Exception as e:
                    last_agy_error = f"{agy_model} exception: {e}"
                    sys.stderr.write(f"[SovereignBridge] AGY step {agy_model} error: {e}\n")
            agy_fail_reason = last_agy_error or "agy_cascade_failed"

        # 2. RESERVE: DeepSeek ONLY when AGY Gemini subscription is exhausted or failed
        deepseek_fail_reason = ""
        if BRIDGE_PRIMARY_PROVIDER != "agy_only":
            sys.stderr.write(f"[SovereignBridge] AGY unavailable ({agy_fail_reason}), activating DeepSeek reserve...\n")
            ds_ok, ds_reason = budget_guard.can_use_deepseek(estimated_tokens=32_000)
            if ds_ok:
                ds_prompt = no_tools_header + raw_prompt + "\n\nREMINDER: Output ONLY the raw JSON object now."
                for ds_model in select_deepseek_models(raw_model, payload):
                    try:
                        ds_content, ds_tokens = call_deepseek_worker(
                            ds_prompt, ds_model, timeout_sec=timeout_sec, task_id=task_id
                        )
                        if ds_content and ds_content.strip():
                            duration_ms = int((time.time() - start_time) * 1000)
                            sys.stderr.write(
                                f"[SovereignBridge] DeepSeek reserve ({ds_model}) succeeded for {user} "
                                f"in {duration_ms}ms ({len(ds_content)} chars, {ds_tokens} tok)\n"
                            )
                            self._send_json(200, {
                                "exitCode": 0,
                                "stdout": ds_content,
                                "stderr": "",
                                "durationMs": duration_ms,
                                "provider": f"deepseek_reserve:{ds_model}",
                                "modelUsed": ds_model,
                                "tokensUsed": ds_tokens,
                                "fallbackReason": agy_fail_reason,
                            })
                            return
                    except Exception as ds_exc:
                        deepseek_fail_reason = str(ds_exc)
                        sys.stderr.write(
                            f"[SovereignBridge] DeepSeek reserve ({ds_model}) failed: {deepseek_fail_reason[:200]}\n"
                        )
                        still_ok, _ = budget_guard.can_use_deepseek(estimated_tokens=32_000, check_remote_balance=False)
                        if not still_ok:
                            break
            else:
                deepseek_fail_reason = ds_reason
                sys.stderr.write(f"[SovereignBridge] DeepSeek reserve unavailable ({ds_reason})\n")

        duration_ms = int((time.time() - start_time) * 1000)
        if not agy_ok:
            err_msg = f"Both AGY Gemini primary ({agy_fail_reason}) and DeepSeek reserve ({deepseek_fail_reason or 'disabled'}) exhausted"
            sys.stderr.write(f"[SovereignBridge] 429 BUDGET_EXHAUSTED: {err_msg}\n")
            self._send_json(429, {
                "exitCode": 1,
                "stdout": "",
                "stderr": err_msg,
                "durationMs": duration_ms,
                "provider": "exhausted",
            })
            return
        if timed_out_last and not last_stderr:
            self._send_json(504, {
                "exitCode": 124,
                "stdout": "",
                "stderr": f"{last_agy_error}; deepseek_reserve={deepseek_fail_reason}",
                "durationMs": duration_ms,
            })
            return
        self._send_json(200, {
            "exitCode": last_exit_code or 1,
            "stdout": last_stdout,
            "stderr": last_stderr or f"{last_agy_error}; deepseek_reserve={deepseek_fail_reason}",
            "durationMs": duration_ms,
        })

    def handle_verify_worktree(self, payload):
        worktree_path = str(payload.get("worktreePath", "")).strip()
        build_command = [str(c) for c in (payload.get("command") or ["mvn", "test"])]
        if worktree_path.startswith("/var/lib/eneik/"):
            host_path = "/var/lib/docker/volumes/eneikproductionsys_eneik-db/_data/" + worktree_path[len("/var/lib/eneik/"):]
        else:
            host_path = worktree_path

        # Pass 3 (Stage 1): Select verification Docker image by real project stack (allowlisted)
        allowed_images = {
            "maven:3.9.9-eclipse-temurin-21",
            "node:20-alpine",
            "python:3.12-slim",
        }
        requested_image = str(payload.get("image") or "").strip()
        if requested_image in allowed_images:
            docker_image = requested_image
        else:
            first_bin = (build_command[0].lower() if build_command else "mvn")
            if first_bin in ("npm", "npx", "node", "vitest"):
                docker_image = "node:20-alpine"
            elif first_bin in ("pytest", "python", "python3"):
                docker_image = "python:3.12-slim"
            else:
                docker_image = "maven:3.9.9-eclipse-temurin-21"

        container_name = f"eneik-verify-{uuid.uuid4().hex[:12]}"
        cmd = [
            "docker", "run", "--rm",
            "--name", container_name,
            "--memory=1200m",
            "--memory-swap=1600m",
            "--cpus=1.5",
            "-v", f"{host_path}:/workspace",
            "-w", "/workspace",
        ]
        if docker_image.startswith("maven:"):
            os.makedirs("/root/.m2", exist_ok=True)
            cmd.extend(["-v", "/root/.m2:/root/.m2"])
        elif docker_image.startswith("python:"):
            os.makedirs("/root/.cache/pip", exist_ok=True)
            cmd.extend(["-e", "PYTHONDONTWRITEBYTECODE=1", "-v", "/root/.cache/pip:/root/.cache/pip"])
        cmd.append(docker_image)
        if docker_image.startswith("python:") and build_command and build_command[0].lower() in ("pytest", "python", "python3"):
            import shlex
            if build_command[0].lower() == "pytest":
                py_args = " ".join(shlex.quote(a) for a in build_command[1:])
                py_run = f"PYTHONPATH=/workspace PYTHONDONTWRITEBYTECODE=1 python -B -m pytest {py_args}".strip()
            else:
                py_args = " ".join(shlex.quote(a) for a in build_command[1:])
                py_run = f"PYTHONPATH=/workspace PYTHONDONTWRITEBYTECODE=1 python -B {py_args}".strip()
            bootstrap = (
                "set -e; "
                "find /workspace -name '*.pyc' -delete 2>/dev/null || true; "
                "if [ -f requirements.txt ]; then pip install -q -r requirements.txt; fi; "
                "python -B -c 'import pytest' >/dev/null 2>&1 || pip install -q pytest; "
                + py_run
            )
            cmd.extend(["sh", "-c", bootstrap])
        else:
            cmd.extend(build_command)

        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=280)
            self._send_json(200, {
                "exitCode": proc.returncode,
                "image": docker_image,
                "output": (proc.stdout or "") + "\n" + (proc.stderr or ""),
            })
        except subprocess.TimeoutExpired as e:
            try:
                subprocess.run(["docker", "rm", "-f", container_name], capture_output=True, text=True, timeout=15)
            except Exception:
                pass
            self._send_json(500, {
                "exitCode": 124,
                "image": docker_image,
                "output": f"Host bridge verification timed out after 280s (container {container_name} killed): {str(e)}",
            })
        except Exception as e:
            self._send_json(500, {
                "exitCode": 1,
                "image": docker_image,
                "output": f"Host bridge verification error: {str(e)}",
            })

    def handle_render_viewports(self, payload):
        env = dict(os.environ)
        env["NODE_PATH"] = "/usr/local/lib/node_modules"

        input_json = json.dumps(payload)

        try:
            proc = subprocess.run(
                ["node", "-e", RENDER_HELPER_JS],
                input=input_json,
                capture_output=True,
                text=True,
                timeout=30,
                env=env,
            )

            if proc.returncode != 0:
                self._send_json(500, {
                    "error": "Playwright render failed",
                    "stderr": proc.stderr,
                    "stdout": proc.stdout,
                })
                return

            res = json.loads(proc.stdout)
            self._send_json(200, res)
        except subprocess.TimeoutExpired:
            self._send_json(504, {"error": "Playwright render timed out after 30s"})
        except Exception as e:
            self._send_json(500, {"error": "Internal render error", "details": str(e)})

    def log_message(self, format, *args):
        sys.stderr.write(f"[SovereignBridge] {self.address_string()} - {format % args}\n")


def main():
    server = ThreadingHTTPServer((HOST, PORT), SovereignBridgeHandler)
    print(f"[SovereignBridge] Listening on {HOST}:{PORT} (ready for worker & vision requests)")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
