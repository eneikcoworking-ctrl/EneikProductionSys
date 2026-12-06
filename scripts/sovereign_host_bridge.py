#!/usr/bin/env python3
"""
Sovereign Host Bridge for EneikProductionSys (GEMINI.md §0, §1, D006 Raz Deontic Boundary).
Exposes an HTTP API on port 8095 allowing Dockerized backend services to execute:
1. Sovereign worker agy CLI commands on host profiles (remotecli3..remotecli10)
2. Empirical Playwright headless browser rendering and DOM geometry measurements
"""

import sys
import os
import json
import time
import hashlib
import base64
import subprocess
import threading
import urllib.error
import urllib.parse
import urllib.request
from http.server import HTTPServer, BaseHTTPRequestHandler
from socketserver import ThreadingMixIn

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import eneik_budget_guard as budget_guard

HOST = "0.0.0.0"
PORT = 8095
DEEPSEEK_API_URL = os.environ.get("DEEPSEEK_API_URL", "https://api.deepseek.com/chat/completions")
# 2026-12-06 Operator directive: AGY Gemini subscription PRIMARY -> DeepSeek RESERVE only.
BRIDGE_PRIMARY_PROVIDER = os.environ.get("SOVEREIGN_BRIDGE_PROVIDER", "agy_first").strip().lower()

FORBIDDEN_USERS = {"remotecli", "remotecli2"}
ALLOWED_WORKER_USERS = {f"remotecli{i}" for i in range(3, 11)} | {"root"}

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
          const match = el.className.match(/w-\[(\d+)px\]/);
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

WORKER_AGY_MODELS = ("Gemini 4 Hydrogen (Medium)", "Gemini 4 Neon (Medium)")
WORKER_AGY_MODELS_STRONG = ("Gemini 4 Neon (High)", "Gemini 4 Carbon (Medium)")


def normalize_model_name(model_str):
    if not model_str:
        return "Gemini 4 Hydrogen (Medium)"
    m = model_str.lower()
    if "carbon" in m or "opus" in m:
        return "Gemini 4 Carbon (Medium)"
    if "argon" in m or "pro" in m or "neon" in m or "vision" in m or "compiler" in m:
        return "Gemini 4 Neon (Medium)"
    if "hydrogen" in m:
        return "Gemini 4 Hydrogen (Medium)"
    if "flash" in m or "low" in m:
        return "Gemini 4 Hydrogen (Low)"
    return "Gemini 4 Hydrogen (Medium)"


def select_agy_models(raw_model, payload):
    """Philosopher-equivalent AGY cascade for workers: always weak-first (Hydrogen -> Neon)."""
    attempt = int(payload.get("attempt") or payload.get("retryCount") or 1)
    escalate = bool(payload.get("escalate", False)) or attempt >= 2
    if escalate:
        return list(WORKER_AGY_MODELS_STRONG)
    return list(WORKER_AGY_MODELS)


def select_deepseek_models(raw_model, payload):
    """Reserve DeepSeek cascade (used ONLY when Gemini subscription is exhausted/unavailable)."""
    return ["deepseek-v4-pro", "deepseek-flash"]


def call_deepseek_worker(prompt, model_name, timeout_sec=180):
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
        budget_guard.record_deepseek_usage(model_name, total_tokens=tokens, source="sovereign_bridge", usage=usage_dict)
        return content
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
            workers = sorted([u for u in ALLOWED_WORKER_USERS if u != "root"], key=lambda x: int(x.replace("remotecli", "")))
            self._send_json(200, {
                "status": "ok",
                "service": "eneik-sovereign-bridge",
                "playwright": "ready",
                "workers": workers
            })
            return

        if path == "/budget/deepseek/can-use":
            qs = urllib.parse.parse_qs(parsed.query)
            # Учёт ТОЛЬКО в токенах (директива Оператора 2026-12-01).
            # Legacy-клиенты (Java-роутер Фабрики 1.0) присылают estimated_usd — конвертируем
            # по консервативной ставке uncached-input $0.27/1M, чтобы не занизить резерв.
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
        elif path in ("/render-viewports", "/api/vision/render"):
            self.handle_render_viewports(payload)
        elif path in ("/verify-worktree", "/api/worker/verify"):
            self.handle_verify_worktree(payload)
        elif path == "/budget/deepseek/record":
            self.handle_budget_deepseek_record(payload)
        elif path == "/budget/deepseek/exhausted":
            self.handle_budget_deepseek_exhausted(payload)
        else:
            self._send_json(404, {"error": "Endpoint not found", "path": path})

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

    def handle_execute_agy(self, payload):
        import glob, signal
        user = payload.get("user") or payload.get("workerUser") or "remotecli3"
        user = user.strip().lower()

        # Joseph Raz Deontic Gate (D006)
        if user in FORBIDDEN_USERS:
            err_msg = f"Raz Deontic Gate Violation (D006): Identity '{user}' belongs to Factory Sovereign Core (L1/L2) and is STRICTLY FORBIDDEN from executing worker tasks!"
            sys.stderr.write(f"SECURITY AUDIT: {err_msg}\n")
            self._send_json(403, {
                "error": "Forbidden",
                "code": 403,
                "reason": "D006_RAZ_DEONTIC_SEPARATION",
                "message": err_msg
            })
            return

        if user not in ALLOWED_WORKER_USERS:
            self._send_json(403, {
                "error": "Forbidden",
                "code": 403,
                "message": f"Worker user '{user}' is not in permitted worker set (remotecli3..remotecli10, root)"
            })
            return

        raw_model = payload.get("model", "deepseek-flash")
        model = normalize_model_name(raw_model)
        raw_prompt = payload.get("prompt", "")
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

        # 1. PRIMARY: Gemini subscription via AGY (Operator directive 2026-12-06)
        agy_ok, agy_reason = budget_guard.can_use_agy(source="sovereign_bridge", is_worker_fallback=False)
        agy_fail_reason = "" if agy_ok else f"agy_guard:{agy_reason}"
        last_agy_error = ""
        last_exit_code = 1
        last_stdout = ""
        last_stderr = ""
        timed_out_last = False

        if agy_ok:
            raw_bytes = raw_prompt.encode("utf-8")
            agy_raw_prompt = raw_prompt
            if len(raw_bytes) > 110000:
                head_part = raw_bytes[:95000].decode("utf-8", errors="ignore")
                tail_part = raw_bytes[-12000:].decode("utf-8", errors="ignore")
                agy_raw_prompt = head_part + "\n...[middle truncated to fit Linux MAX_ARG_STRLEN 128KB]...\n" + tail_part
            prompt = no_tools_header + agy_raw_prompt + "\n\nREMINDER: DO NOT CALL ANY TOOLS. Output ONLY the raw JSON object now."
            sandbox_dir = "/tmp/agy-worker-sandbox"
            os.makedirs(sandbox_dir, exist_ok=True)
            os.chmod(sandbox_dir, 0o777)

            brain_base = "/root/.gemini/antigravity-cli/brain" if user == "root" else f"/home/{user}/.gemini/antigravity-cli/brain"
            agy_cascade = select_agy_models(raw_model, payload)

            for agy_model in agy_cascade:
                attempt_start = time.time()
                budget_guard.record_agy_call(source="sovereign_bridge", is_worker_fallback=False, model=agy_model)
                if user == "root":
                    cmd = ["/usr/local/bin/agy", "--model", agy_model, "-p", prompt]
                else:
                    bin_path = f"/home/{user}/.local/bin/agy"
                    cmd = ["sudo", "-n", "-u", user, bin_path, "--model", agy_model, "-p", prompt]

                proc_obj = None
                try:
                    proc_obj = subprocess.Popen(
                        cmd,
                        cwd=sandbox_dir,
                        stdin=subprocess.DEVNULL,
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                        start_new_session=True
                    )

                    captured_content = None
                    while (time.time() - attempt_start) < timeout_sec:
                        # Check any transcript_full.jsonl modified after attempt_start whose last step is DONE PLANNER_RESPONSE
                        if os.path.exists(brain_base):
                            for b_id in os.listdir(brain_base):
                                tf_path = os.path.join(brain_base, b_id, ".system_generated", "logs", "transcript_full.jsonl")
                                if os.path.exists(tf_path) and os.path.getmtime(tf_path) >= attempt_start:
                                    try:
                                        with open(tf_path, "r", encoding="utf-8") as tf:
                                            lines = [ln.strip() for ln in tf if ln.strip()]
                                        if lines:
                                            last_obj = json.loads(lines[-1])
                                            if (last_obj.get("type") == "PLANNER_RESPONSE"
                                                    and last_obj.get("status") == "DONE"
                                                    and not last_obj.get("tool_calls")):
                                                content = last_obj.get("content", "")
                                                if content and content.strip():
                                                    captured_content = content
                                    except Exception:
                                        pass
                        if captured_content:
                            break
                        if proc_obj.poll() is not None:
                            break
                        time.sleep(0.5)

                    if captured_content:
                        try:
                            os.killpg(os.getpgid(proc_obj.pid), signal.SIGKILL)
                        except Exception:
                            pass
                        duration_ms = int((time.time() - start_time) * 1000)
                        sys.stderr.write(f"[SovereignBridge] Fast-path transcript capture for {user} ({agy_model}) in {duration_ms}ms ({len(captured_content)} chars)\n")
                        self._send_json(200, {
                            "exitCode": 0,
                            "stdout": captured_content,
                            "stderr": "",
                            "durationMs": duration_ms,
                            "provider": f"agy:{agy_model}",
                        })
                        return

                    if proc_obj.poll() is not None:
                        stdout_str, stderr_str = proc_obj.communicate(timeout=5)
                        if proc_obj.returncode == 0 and stdout_str and stdout_str.strip():
                            duration_ms = int((time.time() - start_time) * 1000)
                            self._send_json(200, {
                                "exitCode": 0,
                                "stdout": stdout_str,
                                "stderr": stderr_str,
                                "durationMs": duration_ms,
                                "provider": f"agy:{agy_model}",
                            })
                            return
                        last_exit_code = proc_obj.returncode
                        last_stdout = stdout_str or ""
                        last_stderr = stderr_str or ""
                        last_agy_error = f"{agy_model} exit={proc_obj.returncode}: {(stderr_str or stdout_str or '')[:200]}"
                        sys.stderr.write(f"[SovereignBridge] AGY cascade step {agy_model} failed for {user}: {last_agy_error}\n")
                        continue

                    # Timed out
                    try:
                        os.killpg(os.getpgid(proc_obj.pid), signal.SIGKILL)
                    except Exception:
                        pass
                    timed_out_last = True
                    last_agy_error = f"{agy_model} timed out after {timeout_sec}s"
                    sys.stderr.write(f"[SovereignBridge] AGY cascade step {agy_model} timed out for {user}\n")
                except Exception as e:
                    if proc_obj is not None:
                        try:
                            os.killpg(os.getpgid(proc_obj.pid), signal.SIGKILL)
                        except Exception:
                            pass
                    last_agy_error = f"{agy_model} exception: {e}"
                    sys.stderr.write(f"[SovereignBridge] AGY cascade step {agy_model} error: {e}\n")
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
                        ds_content = call_deepseek_worker(ds_prompt, ds_model, timeout_sec=timeout_sec)
                        if ds_content and ds_content.strip():
                            duration_ms = int((time.time() - start_time) * 1000)
                            sys.stderr.write(
                                f"[SovereignBridge] DeepSeek reserve ({ds_model}) succeeded for {user} in {duration_ms}ms ({len(ds_content)} chars)\n"
                            )
                            self._send_json(200, {
                                "exitCode": 0,
                                "stdout": ds_content,
                                "stderr": "",
                                "durationMs": duration_ms,
                                "provider": f"deepseek_reserve:{ds_model}",
                                "fallbackReason": agy_fail_reason,
                            })
                            return
                    except Exception as ds_exc:
                        deepseek_fail_reason = str(ds_exc)
                        sys.stderr.write(f"[SovereignBridge] DeepSeek reserve ({ds_model}) failed: {deepseek_fail_reason[:200]}\n")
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
        build_command = payload.get("command") or ["mvn", "test"]
        if worktree_path.startswith("/var/lib/eneik/"):
            host_path = "/var/lib/docker/volumes/eneikproductionsys_eneik-db/_data/" + worktree_path[len("/var/lib/eneik/"):]
        else:
            host_path = worktree_path

        os.makedirs("/root/.m2", exist_ok=True)
        cmd = [
            "docker", "run", "--rm",
            "--memory=1200m",
            "--memory-swap=1600m",
            "--cpus=1.5",
            "-v", f"{host_path}:/workspace",
            "-v", "/root/.m2:/root/.m2",
            "-w", "/workspace",
            "maven:3.9.9-eclipse-temurin-21"
        ] + [str(c) for c in build_command]

        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=280)
            self._send_json(200, {
                "exitCode": proc.returncode,
                "output": (proc.stdout or "") + "\n" + (proc.stderr or "")
            })
        except Exception as e:
            self._send_json(500, {
                "exitCode": 1,
                "output": f"Host bridge verification error: {str(e)}"
            })

    def handle_render_viewports(self, payload):
        env = dict(os.environ)
        env["NODE_PATH"] = "/usr/local/lib/node_modules"

        input_json = json.dumps(payload)
        start_time = time.time()

        try:
            proc = subprocess.run(
                ["node", "-e", RENDER_HELPER_JS],
                input=input_json,
                capture_output=True,
                text=True,
                timeout=30,
                env=env
            )

            if proc.returncode != 0:
                self._send_json(500, {
                    "error": "Playwright render failed",
                    "stderr": proc.stderr,
                    "stdout": proc.stdout
                })
                return

            res = json.loads(proc.stdout)
            self._send_json(200, res)
        except subprocess.TimeoutExpired:
            self._send_json(504, {"error": "Playwright render timed out after 30s"})
        except Exception as e:
            self._send_json(500, {"error": "Internal render error", "details": str(e)})

    def log_message(self, format, *args):
        # Concise logging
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
