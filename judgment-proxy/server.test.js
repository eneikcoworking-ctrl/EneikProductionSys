const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const {
  loadConfig,
  resolveAgyJudgeModel,
  createJudgmentProxy,
  sanitizeJsonControlChars,
  parseJsonResilient,
} = require('./server');

function startServer(server) {
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      const { port } = server.address();
      resolve(`http://127.0.0.1:${port}`);
    });
  });
}

function closeServer(server) {
  return new Promise((resolve, reject) => {
    server.close((err) => (err ? reject(err) : resolve()));
  });
}

function createTempShadowDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'judgment-proxy-test-'));
}

async function startMockHttpServer(handler) {
  const requests = [];
  const server = http.createServer((req, res) => {
    let body = '';
    req.on('data', (chunk) => {
      body += chunk;
    });
    req.on('end', () => {
      let parsedBody = null;
      try {
        parsedBody = body ? JSON.parse(body) : null;
      } catch (_) {
        parsedBody = body;
      }
      requests.push({
        method: req.method,
        url: req.url,
        headers: req.headers,
        body: parsedBody,
      });
      handler(req, res, parsedBody, requests.length);
    });
  });
  const baseUrl = await startServer(server);
  return { server, baseUrl, requests };
}

const TEST_SCHEMA = {
  type: 'object',
  properties: {
    verdict: { type: 'string', enum: ['ABSTAIN', 'FINDING'] },
    reason: { type: 'string' },
    title: { type: 'string' },
    action: { type: 'string' },
  },
  required: ['verdict', 'reason', 'title', 'action'],
  additionalProperties: false,
};

test('sanitizeJsonControlChars escapes raw control chars inside strings without breaking valid escapes', () => {
  const raw = '{\n  "verdict": "FINDING",\n  "reason": "Line 1\nLine 2\twith tab",\n  "title": "Already \\"escaped\\"\\nkept",\n  "action": "Fix it"\n}';
  const sanitized = sanitizeJsonControlChars(raw);
  const parsed = JSON.parse(sanitized);
  assert.equal(parsed.verdict, 'FINDING');
  assert.equal(parsed.reason, 'Line 1\nLine 2\twith tab');
  assert.equal(parsed.title, 'Already "escaped"\nkept');
});

test('parseJsonResilient handles markdown fences and unescaped newlines', () => {
  const raw = '```json\n{"verdict":"FINDING","reason":"Raw\nnewline","title":"T1","action":"A1"}\n```';
  const parsed = parseJsonResilient(raw);
  assert.deepEqual(parsed, {
    verdict: 'FINDING',
    reason: 'Raw\nnewline',
    title: 'T1',
    action: 'A1',
  });
});

test('GET /health reports honest DeepSeek primary status with and without API keys', async () => {
  const shadow1 = createTempShadowDir();
  const proxyWithKey = createJudgmentProxy({
    shadowDir: shadow1,
    primary: 'deepseek',
    deepseekApiKey: 'sk-test-key',
    geminiApiKey: '',
    allowHeuristicFallback: true,
  });
  const url1 = await startServer(proxyWithKey.server);
  try {
    const res = await fetch(`${url1}/health`);
    assert.equal(res.status, 200);
    const body = await res.json();
    assert.equal(body.ok, true);
    assert.equal(body.primary, 'deepseek');
    assert.equal(body.activeProvider, 'deepseek');
    assert.equal(body.deepseekAvailable, true);
    assert.equal(body.geminiAvailable, false);
    assert.deepEqual(body.fallbackChain, ['deepseek', 'heuristic-fallback']);
    assert.equal(body.shadowDir, shadow1);
  } finally {
    await closeServer(proxyWithKey.server);
    fs.rmSync(shadow1, { recursive: true, force: true });
  }

  const shadow2 = createTempShadowDir();
  const proxyNoKey = createJudgmentProxy({
    shadowDir: shadow2,
    primary: 'deepseek',
    deepseekApiKey: '',
    geminiApiKey: '',
    allowHeuristicFallback: true,
  });
  const url2 = await startServer(proxyNoKey.server);
  try {
    const res = await fetch(`${url2}/health`);
    const body = await res.json();
    assert.equal(body.primary, 'deepseek');
    assert.equal(body.activeProvider, 'heuristic-fallback');
    assert.equal(body.deepseekAvailable, false);
    assert.equal(body.geminiAvailable, false);
    assert.deepEqual(body.fallbackChain, ['heuristic-fallback']);
  } finally {
    await closeServer(proxyNoKey.server);
    fs.rmSync(shadow2, { recursive: true, force: true });
  }

  const shadow3 = createTempShadowDir();
  const proxyNoKeyNoHeuristic = createJudgmentProxy({
    shadowDir: shadow3,
    primary: 'deepseek',
    deepseekApiKey: '',
    geminiApiKey: '',
    allowHeuristicFallback: false,
  });
  const url3 = await startServer(proxyNoKeyNoHeuristic.server);
  try {
    const res = await fetch(`${url3}/health`);
    const body = await res.json();
    assert.equal(body.primary, 'deepseek');
    assert.equal(body.activeProvider, 'unavailable');
    assert.equal(body.deepseekAvailable, false);
    assert.deepEqual(body.fallbackChain, ['unavailable']);
  } finally {
    await closeServer(proxyNoKeyNoHeuristic.server);
    fs.rmSync(shadow3, { recursive: true, force: true });
  }

  const shadow4 = createTempShadowDir();
  const proxyWithGeminiSecondary = createJudgmentProxy({
    shadowDir: shadow4,
    primary: 'deepseek',
    deepseekApiKey: '',
    geminiApiKey: 'gem-test-key',
    allowHeuristicFallback: true,
  });
  const url4 = await startServer(proxyWithGeminiSecondary.server);
  try {
    const res = await fetch(`${url4}/health`);
    const body = await res.json();
    assert.equal(body.primary, 'deepseek');
    assert.equal(body.activeProvider, 'gemini');
    assert.equal(body.deepseekAvailable, false);
    assert.equal(body.geminiAvailable, true);
    assert.deepEqual(body.fallbackChain, ['gemini', 'heuristic-fallback']);
  } finally {
    await closeServer(proxyWithGeminiSecondary.server);
    fs.rmSync(shadow4, { recursive: true, force: true });
  }
});

test('POST /judge schema mode resolves FINDING and ABSTAIN via DeepSeek primary with json_object and resilient parsing', async () => {
  const shadowDir = createTempShadowDir();
  const mockDeepSeek = await startMockHttpServer((req, res, body, callCount) => {
    if (callCount === 1) {
      // Return markdown-fenced JSON with raw newline inside string value
      const rawContent = '```json\n{"verdict":"FINDING","reason":"Loop detected\nin retry budget","title":"Retry loop","action":"Fix ClaimService"}\n```';
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ choices: [{ message: { content: rawContent } }] }));
      return;
    }
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(
      JSON.stringify({
        choices: [
          {
            message: {
              content: JSON.stringify({
                verdict: 'ABSTAIN',
                reason: 'Normal transition',
                title: '',
                action: '',
              }),
            },
          },
        ],
      })
    );
  });

  const proxy = createJudgmentProxy({
    shadowDir,
    primary: 'deepseek',
    deepseekApiKey: 'sk-mock-deepseek',
    deepseekBaseUrl: mockDeepSeek.baseUrl,
    deepseekModel: 'deepseek-chat',
    geminiApiKey: '',
    allowHeuristicFallback: false,
  });
  const proxyUrl = await startServer(proxy.server);

  try {
    const res1 = await fetch(`${proxyUrl}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Inspect finding transition', schema: TEST_SCHEMA }),
    });
    assert.equal(res1.status, 200);
    const verdict1 = await res1.json();
    assert.equal(verdict1.outcome, 'FINDING');
    assert.equal(verdict1.reason, 'Loop detected\nin retry budget');
    assert.equal(verdict1.title, 'Retry loop');
    assert.equal(verdict1.action, 'Fix ClaimService');
    assert.equal(verdict1.source, 'deepseek');

    assert.equal(mockDeepSeek.requests.length, 1);
    assert.equal(mockDeepSeek.requests[0].url, '/chat/completions');
    assert.equal(mockDeepSeek.requests[0].headers.authorization, 'Bearer sk-mock-deepseek');
    assert.equal(mockDeepSeek.requests[0].body.model, 'deepseek-chat');
    assert.equal(mockDeepSeek.requests[0].body.temperature, 0.1);
    assert.deepEqual(mockDeepSeek.requests[0].body.response_format, { type: 'json_object' });

    const res2 = await fetch(`${proxyUrl}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Inspect normal transition', schema: TEST_SCHEMA }),
    });
    assert.equal(res2.status, 200);
    const verdict2 = await res2.json();
    assert.equal(verdict2.outcome, 'ABSTAIN');
    assert.equal(verdict2.reason, 'Normal transition');
    assert.equal(verdict2.source, 'deepseek');
  } finally {
    await closeServer(proxy.server);
    await closeServer(mockDeepSeek.server);
    fs.rmSync(shadowDir, { recursive: true, force: true });
  }
});

test('POST /judge text mode resolves TEXT via DeepSeek primary without response_format', async () => {
  const shadowDir = createTempShadowDir();
  const mockDeepSeek = await startMockHttpServer((req, res) => {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(
      JSON.stringify({
        choices: [{ message: { content: 'VERDICT: PROGRESSING\nBLOCKER: n/a\nFIX: n/a' } }],
      })
    );
  });

  const proxy = createJudgmentProxy({
    shadowDir,
    primary: 'deepseek',
    deepseekApiKey: 'sk-mock-deepseek',
    deepseekBaseUrl: mockDeepSeek.baseUrl,
    geminiApiKey: '',
    allowHeuristicFallback: false,
  });
  const proxyUrl = await startServer(proxy.server);

  try {
    const res = await fetch(`${proxyUrl}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Classify session progress', schema: {} }),
    });
    assert.equal(res.status, 200);
    const verdict = await res.json();
    assert.equal(verdict.outcome, 'TEXT');
    assert.equal(verdict.text, 'VERDICT: PROGRESSING\nBLOCKER: n/a\nFIX: n/a');
    assert.equal(verdict.source, 'deepseek');
    assert.equal(mockDeepSeek.requests[0].body.response_format, undefined);
  } finally {
    await closeServer(proxy.server);
    await closeServer(mockDeepSeek.server);
    fs.rmSync(shadowDir, { recursive: true, force: true });
  }
});

test('POST /judge falls back to secondary LLM (Gemini) when primary DeepSeek returns HTTP 500', async () => {
  const shadowDir = createTempShadowDir();
  const mockDeepSeek = await startMockHttpServer((req, res) => {
    res.writeHead(500, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'internal server error' }));
  });
  const mockGemini = await startMockHttpServer((req, res) => {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [
                {
                  text: JSON.stringify({
                    verdict: 'FINDING',
                    reason: 'Caught by Gemini secondary',
                    title: 'Secondary finding',
                    action: 'Inspect logs',
                  }),
                },
              ],
            },
          },
        ],
      })
    );
  });

  const proxy = createJudgmentProxy({
    shadowDir,
    primary: 'deepseek',
    deepseekApiKey: 'sk-mock-deepseek',
    deepseekBaseUrl: mockDeepSeek.baseUrl,
    geminiApiKey: 'gem-mock-key',
    geminiBaseUrl: mockGemini.baseUrl,
    geminiModels: ['gemini-2.5-flash'],
    allowHeuristicFallback: false,
  });
  const proxyUrl = await startServer(proxy.server);

  try {
    const res = await fetch(`${proxyUrl}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Evaluate fallback to secondary', schema: TEST_SCHEMA }),
    });
    assert.equal(res.status, 200);
    const verdict = await res.json();
    assert.equal(verdict.outcome, 'FINDING');
    assert.equal(verdict.source, 'gemini');
    assert.equal(verdict.title, 'Secondary finding');
    assert.equal(mockDeepSeek.requests.length, 1);
    assert.equal(mockGemini.requests.length, 1);
  } finally {
    await closeServer(proxy.server);
    await closeServer(mockDeepSeek.server);
    await closeServer(mockGemini.server);
    fs.rmSync(shadowDir, { recursive: true, force: true });
  }
});

test('POST /judge uses explicit heuristic-fallback on HTTP 429 when allowed, and UNAVAILABLE when disabled', async () => {
  const shadowAllowed = createTempShadowDir();
  const mockDeepSeek429 = await startMockHttpServer((req, res) => {
    res.writeHead(429, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'rate limited' }));
  });

  const proxyAllowed = createJudgmentProxy({
    shadowDir: shadowAllowed,
    primary: 'deepseek',
    deepseekApiKey: 'sk-mock-deepseek',
    deepseekBaseUrl: mockDeepSeek429.baseUrl,
    geminiApiKey: '',
    allowHeuristicFallback: true,
  });
  const urlAllowed = await startServer(proxyAllowed.server);

  try {
    const res = await fetch(`${urlAllowed}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Evaluate under 429', schema: TEST_SCHEMA }),
    });
    assert.equal(res.status, 200);
    const verdict = await res.json();
    assert.equal(verdict.outcome, 'ABSTAIN');
    assert.equal(verdict.source, 'heuristic-fallback');
    // Heuristic fallback must NOT poison verdicts/ cache
    const cachedFiles = fs.readdirSync(path.join(shadowAllowed, 'verdicts'));
    assert.equal(cachedFiles.length, 0);
  } finally {
    await closeServer(proxyAllowed.server);
    fs.rmSync(shadowAllowed, { recursive: true, force: true });
  }

  const shadowDisabled = createTempShadowDir();
  const proxyDisabled = createJudgmentProxy({
    shadowDir: shadowDisabled,
    primary: 'deepseek',
    deepseekApiKey: 'sk-mock-deepseek',
    deepseekBaseUrl: mockDeepSeek429.baseUrl,
    geminiApiKey: '',
    allowHeuristicFallback: false,
  });
  const urlDisabled = await startServer(proxyDisabled.server);

  try {
    const res = await fetch(`${urlDisabled}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Evaluate under 429 strict', schema: TEST_SCHEMA }),
    });
    assert.equal(res.status, 200);
    const verdict = await res.json();
    assert.equal(verdict.outcome, 'UNAVAILABLE');
    assert.equal(verdict.belnapStatus, 'NEITHER');
    assert.equal(verdict.source, 'unavailable');
  } finally {
    await closeServer(proxyDisabled.server);
    await closeServer(mockDeepSeek429.server);
    fs.rmSync(shadowDisabled, { recursive: true, force: true });
  }
});

test('Pass 3: default config disables heuristic fallback, raises maxOutputTokens, binds cache to commitSha & TTL, and never fabricates SATISFIED on 429', async () => {
  const defaultCfg = loadConfig({});
  assert.equal(defaultCfg.allowHeuristicFallback, false);
  assert.ok(defaultCfg.maxTokensSchema >= 2048);
  assert.ok(defaultCfg.maxTokensText >= 4096);
  assert.ok(defaultCfg.cacheTtlMs > 0);

  let callCount = 0;
  let observedMaxTokens = 0;
  const mockDeepSeek = await startMockHttpServer((req, res, parsed) => {
    callCount += 1;
    observedMaxTokens = parsed?.max_tokens || 0;
    const content = parsed?.messages?.[0]?.content || '';
    if (content.includes('FAIL_429')) {
      res.writeHead(429, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: 'rate limited' }));
      return;
    }
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({
      choices: [{ message: { content: `VERDICT: CORROBORATED\ncall=${callCount}` } }],
    }));
  });

  const shadowDir = createTempShadowDir();
  const proxy = createJudgmentProxy({
    shadowDir,
    primary: 'deepseek',
    deepseekApiKey: 'sk-mock-deepseek',
    deepseekBaseUrl: mockDeepSeek.baseUrl,
    geminiApiKey: '',
    cacheTtlMs: 60000,
  });
  const url = await startServer(proxy.server);

  try {
    // 1. Same prompt with two different commitShas must NOT share cache
    const r1 = await fetch(`${url}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Judge PR diff', schema: {}, commitSha: 'sha-111' }),
    }).then((r) => r.json());
    const r1Cached = await fetch(`${url}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Judge PR diff', schema: {}, commitSha: 'sha-111' }),
    }).then((r) => r.json());
    const r2 = await fetch(`${url}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Judge PR diff', schema: {}, commitSha: 'sha-222' }),
    }).then((r) => r.json());

    assert.ok(observedMaxTokens >= 4096, 'max_tokens limit must be raised above 300..800');
    assert.equal(r1.text, 'VERDICT: CORROBORATED\ncall=1');
    assert.equal(r1Cached.text, 'VERDICT: CORROBORATED\ncall=1', 'same commitSha hits cache');
    assert.equal(r2.text, 'VERDICT: CORROBORATED\ncall=2', 'new commitSha invalidates cache');

    // 2. Text-mode 429 MUST return UNAVAILABLE / Belnap NEITHER — NEVER fake SATISFIED
    const r429 = await fetch(`${url}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'FAIL_429 blind judge', schema: {}, commitSha: 'sha-429' }),
    }).then((r) => r.json());
    assert.equal(r429.outcome, 'UNAVAILABLE');
    assert.equal(r429.belnapStatus, 'NEITHER');
    assert.notEqual(r429.text, 'SATISFIED');
  } finally {
    await closeServer(proxy.server);
    await closeServer(mockDeepSeek.server);
    fs.rmSync(shadowDir, { recursive: true, force: true });
  }
});

test('Pass 5.1: default primary is AGY Gemini subscription via bridge, with DeepSeek reserve reporting usage to budget guard', async () => {
  const defaultCfg = loadConfig({});
  assert.equal(defaultCfg.primary, 'agy');
  assert.equal(defaultCfg.bridgeBaseUrl, 'http://host.docker.internal:8095');

  const recordedBudgetCalls = [];
  let failBridgeOnce = false;
  const mockBridge = await startMockHttpServer((req, res, body) => {
    if (req.url === '/judge-agy') {
      if (failBridgeOnce) {
        res.writeHead(503, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: false, error: 'Quota Governor paused' }));
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        ok: true,
        text: 'VERDICT: CORROBORATED\nREASON: Diff strictly matches brief.',
        provider: 'agy:Gemini Neon (High)',
        tokensUsed: 18500,
      }));
      return;
    }
    if (req.url === '/budget/deepseek/record') {
      recordedBudgetCalls.push(body);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ recorded_tokens: body.total_tokens || 0 }));
      return;
    }
    res.writeHead(404);
    res.end();
  });

  const mockDeepSeek = await startMockHttpServer((req, res) => {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({
      choices: [{ message: { content: 'VERDICT: REFUTED\nREASON: Reserve caught drift.' } }],
      usage: { prompt_tokens: 1200, completion_tokens: 150, total_tokens: 1350 },
    }));
  });

  const shadowDir = createTempShadowDir();
  const proxy = createJudgmentProxy({
    shadowDir,
    primary: 'agy',
    bridgeBaseUrl: mockBridge.baseUrl,
    agyModel: 'Gemini Neon (High)',
    deepseekApiKey: 'sk-reserve-test',
    deepseekBaseUrl: mockDeepSeek.baseUrl,
    geminiApiKey: '',
    allowHeuristicFallback: false,
  });
  const url = await startServer(proxy.server);

  try {
    const health = await fetch(`${url}/health`).then((r) => r.json());
    assert.equal(health.primary, 'agy');
    assert.equal(health.activeProvider, 'agy');
    assert.equal(health.agyBridgeAvailable, true);
    assert.deepEqual(health.fallbackChain, ['agy', 'deepseek']);

    // 1. Primary AGY bridge serves verdict directly (0 DeepSeek calls)
    const rPrimary = await fetch(`${url}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Judge primary AGY', schema: {}, commitSha: 'sha-agy-1' }),
    }).then((r) => r.json());
    assert.equal(rPrimary.outcome, 'TEXT');
    assert.ok(rPrimary.text.includes('CORROBORATED'));
    assert.equal(rPrimary.source, 'agy:Gemini Neon (High)');
    assert.equal(mockDeepSeek.requests.length, 0);

    // 2. When AGY bridge is unavailable (503), DeepSeek reserve handles it AND reports usage to /budget/deepseek/record
    failBridgeOnce = true;
    const rReserve = await fetch(`${url}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt: 'Judge reserve fallback', schema: {}, commitSha: 'sha-ds-2' }),
    }).then((r) => r.json());
    assert.equal(rReserve.outcome, 'TEXT');
    assert.ok(rReserve.text.includes('REFUTED'));
    assert.equal(rReserve.source, 'deepseek');
    assert.equal(mockDeepSeek.requests.length, 1);
    assert.equal(recordedBudgetCalls.length, 1);
    assert.equal(recordedBudgetCalls[0].source, 'judgment_proxy_reserve');
    assert.equal(recordedBudgetCalls[0].total_tokens, 1350);
  } finally {
    await closeServer(proxy.server);
    await closeServer(mockBridge.server);
    await closeServer(mockDeepSeek.server);
    fs.rmSync(shadowDir, { recursive: true, force: true });
  }
});

test('Pass 6.3: TDM asymmetric judge model escalation and cache isolation per judge model', async () => {
  const cfg = loadConfig({ JUDGMENT_PRIMARY: 'agy', JUDGMENT_AGY_MODEL: 'Gemini Neon (High)' });

  // Strict asymmetric ladder: judge > author wherever ladder permits; Claude/Hydrogen rejected
  assert.equal(resolveAgyJudgeModel({ authorModel: 'Gemini Neon (Medium)' }, cfg), 'Gemini Neon (High)');
  assert.equal(resolveAgyJudgeModel({ authorModel: 'Gemini Neon (High)' }, cfg), 'Gemini Carbon (Medium)');
  assert.equal(resolveAgyJudgeModel({ authorModel: 'Gemini Carbon (Medium)' }, cfg), 'Gemini Carbon (High)');
  assert.equal(resolveAgyJudgeModel({ authorModel: 'Gemini Carbon (High)' }, cfg), 'Gemini Carbon (High)');
  assert.equal(resolveAgyJudgeModel({ authorModel: 'Gemini Neon (High)', model: 'Claude Sonnet 5.5' }, cfg), 'Gemini Carbon (Medium)');
  assert.equal(resolveAgyJudgeModel({ authorModel: 'Gemini Neon (Medium)', model: 'Gemini Hydrogen (Low)' }, cfg), 'Gemini Neon (High)');

  const seenBridgeCalls = [];
  const mockBridge = await startMockHttpServer((req, res, body) => {
    if (req.url === '/judge-agy') {
      seenBridgeCalls.push({ model: body.model, authorModel: body.authorModel });
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        ok: true,
        text: `VERDICT: CORROBORATED\nCONFIDENCE: ${body.model.includes('Carbon') ? '0.94' : '0.66'}\nCOUNTEREXAMPLES_CHECKED: 3/3`,
        provider: `agy:${body.model}`,
      }));
      return;
    }
    res.writeHead(404);
    res.end();
  });

  const shadowDir = createTempShadowDir();
  const proxy = createJudgmentProxy({
    shadowDir,
    primary: 'agy',
    bridgeBaseUrl: mockBridge.baseUrl,
    agyModel: 'Gemini Neon (High)',
    deepseekApiKey: '',
    geminiApiKey: '',
    allowHeuristicFallback: false,
  });
  const url = await startServer(proxy.server);

  try {
    // 1. Author Neon (High) automatically escalates judge to Carbon (Medium)
    const r1 = await fetch(`${url}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        prompt: 'TDM prompt for PR',
        schema: {},
        commitSha: 'sha-tdm-1',
        authorModel: 'Gemini Neon (High)',
      }),
    }).then((r) => r.json());
    assert.equal(r1.outcome, 'TEXT');
    assert.equal(r1.source, 'agy:Gemini Carbon (Medium)');
    assert.equal(seenBridgeCalls[0].model, 'Gemini Carbon (Medium)');
    assert.equal(seenBridgeCalls[0].authorModel, 'Gemini Neon (High)');

    // 2. Explicit escalation to Carbon (High) for the SAME commitSha must NOT hit the Carbon (Medium) cache
    const r2 = await fetch(`${url}/judge`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        prompt: 'TDM prompt for PR',
        schema: {},
        commitSha: 'sha-tdm-1',
        authorModel: 'Gemini Neon (High)',
        model: 'Gemini Carbon (High)',
      }),
    }).then((r) => r.json());
    assert.equal(r2.outcome, 'TEXT');
    assert.equal(r2.source, 'agy:Gemini Carbon (High)');
    assert.equal(seenBridgeCalls.length, 2);
    assert.equal(seenBridgeCalls[1].model, 'Gemini Carbon (High)');
  } finally {
    await closeServer(proxy.server);
    await closeServer(mockBridge.server);
    fs.rmSync(shadowDir, { recursive: true, force: true });
  }
});
