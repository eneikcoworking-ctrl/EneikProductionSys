package com.eneik.production.services.judgment;

import com.eneik.production.models.persistence.FactoryRecordEntity;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.services.quality.ProcessControlService;
import com.eneik.production.services.quality.ProcessControlService.ConformalCutoffResult;
import com.eneik.production.services.quality.ProcessControlService.ConformalObservation;
import com.eneik.production.services.verification.FactoryRecordService;
import com.eneik.production.services.worker.BelnapStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Pass 6.3 Falsification Suite:
 *  - TDM (Top-Down Method) Blind Adversarial Judge: 3-phase Spec-First Counterexamples + consistency guard
 *  - Asymmetric Judge Model Escalation (judge rank strictly > PR author model rank)
 *  - SCOPE Conformal Risk Control / ALONZO_CHERCH_21_DERIVED_CUTOFF (cold start, zero spread, empirical derivation)
 */
class Pass63TdmConformalJudgeTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ProcessControlService newMinimalProcessControlService() {
        return new ProcessControlService(
                null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private TaskEntity sampleTask(UUID projectId, String brief) {
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setName("Pass63Calib");

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setProject(project);
        task.setTitle("Implement /measurements POST validation");
        task.setAcceptanceCriteria("POST /measurements validates numeric value and returns 400 on invalid payload");
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("lineage_raw_operator_brief", brief);
        task.setPayload(payload);
        return task;
    }

    @Test
    void asymmetricJudgeLadderAlwaysOutranksAuthorWherePossible() {
        assertEquals(BlindAdversarialJudgeService.MODEL_NEON_HIGH,
                BlindAdversarialJudgeService.resolveJudgeModelForAuthor("Gemini Neon (Medium)", false));
        assertEquals(BlindAdversarialJudgeService.MODEL_CARBON_MEDIUM,
                BlindAdversarialJudgeService.resolveJudgeModelForAuthor("Gemini Neon (Medium)", true));

        assertEquals(BlindAdversarialJudgeService.MODEL_CARBON_MEDIUM,
                BlindAdversarialJudgeService.resolveJudgeModelForAuthor("Gemini Neon (High)", false));
        assertEquals(BlindAdversarialJudgeService.MODEL_CARBON_HIGH,
                BlindAdversarialJudgeService.resolveJudgeModelForAuthor("Gemini Neon (High)", true));

        assertEquals(BlindAdversarialJudgeService.MODEL_CARBON_HIGH,
                BlindAdversarialJudgeService.resolveJudgeModelForAuthor("Gemini Carbon (Medium)", false));
        assertEquals(BlindAdversarialJudgeService.MODEL_CARBON_HIGH,
                BlindAdversarialJudgeService.resolveJudgeModelForAuthor("Gemini Carbon (High)", false));
        assertEquals(BlindAdversarialJudgeService.MODEL_NEON_HIGH,
                BlindAdversarialJudgeService.resolveJudgeModelForAuthor(null, false));
    }

    @Test
    void tdmParserRejectsContradictoryCorroboratedWhenCounterexampleFailed() {
        String contradictory = """
                VERDICT: CORROBORATED
                CONFIDENCE: 0.91
                COUNTEREXAMPLES_CHECKED: 2/3
                PHASE_A_SPEC_ORACLES:
                - CE-1: empty JSON returns 400
                - CE-2: negative reading rejected
                - CE-3: valid reading persisted
                PHASE_B_DIFF_TRACE:
                - CE-1: PASS
                - CE-2: FAIL — missing validation
                - CE-3: PASS
                EVIDENCE: Mostly fine except CE-2.
                """;
        var decision = BlindAdversarialJudgeService.parseBlindVerdict(
                contradictory, "agy:Gemini Neon (High)", "sha-contradict");

        assertEquals(BelnapStatus.NEITHER, decision.belnapStatus());
        assertEquals("UNDECIDABLE", decision.verdict());
        assertFalse(decision.permitsMerge());
        assertTrue(decision.reason().contains("TDM_COUNTEREXAMPLE_CONTRADICTION"));
        assertTrue(decision.tdmStructured());
        assertEquals(0.91, decision.confidence());
    }

    @Test
    void scopeDerivedCutoffEnforcesChurchColdStartZeroSpreadAndEmpiricalDistributions() {
        ProcessControlService pcs = newMinimalProcessControlService();
        UUID projectId = UUID.randomUUID();

        // 1. Cold start (N = 5 < 10) -> explicit DECLARED_COLD_START fallback 0.75
        List<ConformalObservation> smallSample = List.of(
                new ConformalObservation(0.90, false, "CORROBORATED"),
                new ConformalObservation(0.88, false, "CORROBORATED"),
                new ConformalObservation(0.85, false, "CORROBORATED"),
                new ConformalObservation(0.92, false, "CORROBORATED"),
                new ConformalObservation(0.81, false, "CORROBORATED")
        );
        ConformalCutoffResult coldStart = pcs.computeDerivedConformalCutoffFromObservations(projectId, smallSample);
        assertFalse(coldStart.derived());
        assertEquals("DECLARED_COLD_START", coldStart.mode());
        assertEquals(0.75, coldStart.cutoff(), 1e-6);
        assertTrue(coldStart.explanation().contains("ALONZO_CHERCH_21_DERIVED_CUTOFF"));

        // 2. Zero spread (N = 10, all 0.90) -> explicit DECLARED_ZERO_SPREAD fallback 0.75
        List<ConformalObservation> flatSample = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            flatSample.add(new ConformalObservation(0.90, false, "CORROBORATED"));
        }
        ConformalCutoffResult zeroSpread = pcs.computeDerivedConformalCutoffFromObservations(projectId, flatSample);
        assertFalse(zeroSpread.derived());
        assertEquals("DECLARED_ZERO_SPREAD", zeroSpread.mode());
        assertEquals(0.0, zeroSpread.spread(), 1e-6);
        assertEquals(0.75, zeroSpread.cutoff(), 1e-6);

        // 3. Empirical clean distribution (N = 10, [0.82..0.98], alpha = 0.10) -> derived from distribution (0.82)
        double[] cleanVals = {0.82, 0.85, 0.88, 0.90, 0.91, 0.92, 0.94, 0.95, 0.96, 0.98};
        List<ConformalObservation> cleanSample = new ArrayList<>();
        for (double v : cleanVals) {
            cleanSample.add(new ConformalObservation(v, false, "CORROBORATED"));
        }
        ConformalCutoffResult cleanDerived = pcs.computeDerivedConformalCutoffFromObservations(projectId, cleanSample);
        assertTrue(cleanDerived.derived());
        assertEquals("EMPIRICAL_CONFORMAL", cleanDerived.mode());
        assertEquals(0.82, cleanDerived.cutoff(), 1e-4);
        assertEquals(0.16, cleanDerived.spread(), 1e-4);

        // 4. Empirical adverse distribution (N = 10 with 4 REFUTED/UNDECIDABLE at [0.68, 0.76, 0.81, 0.87])
        // Split-conformal upper quantile at alpha=0.10 -> ceil(5*0.9)=5 -> clamped to max adverse 0.87
        List<ConformalObservation> adverseSample = List.of(
                new ConformalObservation(0.95, false, "CORROBORATED"),
                new ConformalObservation(0.94, false, "CORROBORATED"),
                new ConformalObservation(0.92, false, "CORROBORATED"),
                new ConformalObservation(0.91, false, "CORROBORATED"),
                new ConformalObservation(0.90, false, "CORROBORATED"),
                new ConformalObservation(0.89, false, "CORROBORATED"),
                new ConformalObservation(0.68, true, "REFUTED"),
                new ConformalObservation(0.76, true, "REFUTED"),
                new ConformalObservation(0.81, true, "UNDECIDABLE"),
                new ConformalObservation(0.87, true, "REFUTED")
        );
        ConformalCutoffResult adverseDerived = pcs.computeDerivedConformalCutoffFromObservations(projectId, adverseSample);
        assertTrue(adverseDerived.derived());
        assertEquals("EMPIRICAL_CONFORMAL", adverseDerived.mode());
        assertEquals(0.87, adverseDerived.cutoff(), 1e-4);
    }

    @Test
    void borderlineConfidenceTriggersEscalationToStrongerJudgeModelAndBlocksStubs() throws Exception {
        List<JsonNode> receivedRequests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/judge", exchange -> {
            String reqStr = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode reqJson = objectMapper.readTree(reqStr);
            receivedRequests.add(reqJson);

            String model = reqJson.path("model").asText("");
            ObjectNode resp = objectMapper.createObjectNode();
            resp.put("outcome", "TEXT");
            if (model.contains("Neon")) {
                // Weak judge is uncertain / anchored -> borderline confidence 0.68 < derived cutoff 0.82
                resp.put("source", "agy:Gemini Neon (High)");
                resp.put("text", """
                        VERDICT: CORROBORATED
                        CONFIDENCE: 0.68
                        COUNTEREXAMPLES_CHECKED: 3/3
                        PHASE_A_SPEC_ORACLES:
                        - CE-1: invalid payload returns 400
                        PHASE_B_DIFF_TRACE:
                        - CE-1: PASS
                        EVIDENCE: Looks plausible.""");
            } else {
                // Escalated Carbon (Medium) catches the stub and refutes it
                resp.put("source", "agy:Gemini Carbon (Medium)");
                resp.put("text", """
                        VERDICT: REFUTED
                        CONFIDENCE: 0.94
                        COUNTEREXAMPLES_CHECKED: 1/3
                        PHASE_A_SPEC_ORACLES:
                        - CE-1: invalid payload returns 400
                        PHASE_B_DIFF_TRACE:
                        - CE-1: FAIL — handler returns hardcoded 200 without validating value
                        EVIDENCE: Hardcoded stub detected in server.py:42.""");
            }
            byte[] out = resp.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        try {
            UUID projectId = UUID.randomUUID();
            // Seed 10 clean historical blind-judge records -> empirical cutoff = 0.82
            FactoryRecordService mockRecordService = mock(FactoryRecordService.class);
            List<FactoryRecordEntity> history = new ArrayList<>();
            double[] histConfs = {0.82, 0.84, 0.86, 0.88, 0.90, 0.91, 0.93, 0.94, 0.95, 0.97};
            for (double c : histConfs) {
                FactoryRecordEntity rec = new FactoryRecordEntity();
                ObjectNode p = objectMapper.createObjectNode();
                p.put("confidence", c);
                p.put("belnapStatus", "TRUE");
                p.put("verdict", "CORROBORATED");
                rec.setPayloadJson(p);
                history.add(rec);
            }
            when(mockRecordService.findByProjectAndType(projectId, FactoryRecordService.TYPE_BLIND_JUDGE))
                    .thenReturn(history);

            ProcessControlService pcs = newMinimalProcessControlService();
            pcs.setFactoryRecordService(mockRecordService);

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            JudgmentAgentClient client = new JudgmentAgentClient(objectMapper, baseUrl);
            BlindAdversarialJudgeService judge = new BlindAdversarialJudgeService(client, mockRecordService);
            judge.setProcessControlService(pcs);

            TaskEntity task = sampleTask(projectId, "Сервис замеров на Python 3.12 с валидацией POST /measurements");
            var decision = judge.judgeBeforeMerge(
                    task, UUID.randomUUID(), "sha-borderline-1",
                    "diff --git a/server.py b/server.py\n+return 200",
                    "Ran 3 tests in 0.01s OK",
                    "Gemini Neon (Medium)");

            // Verify 2 calls happened: Neon (High) first, then automatic escalation to Carbon (Medium)
            assertEquals(2, receivedRequests.size());
            assertEquals("Gemini Neon (High)", receivedRequests.get(0).path("model").asText());
            assertEquals("Gemini Neon (Medium)", receivedRequests.get(0).path("authorModel").asText());
            assertEquals("Gemini Carbon (Medium)", receivedRequests.get(1).path("model").asText());
            assertTrue(receivedRequests.get(1).path("commitSha").asText().contains(":tdm-escalated:"));
            assertTrue(receivedRequests.get(0).path("prompt").asText().contains("PHASE A"));

            // Escalated Carbon (Medium) refuted the stub
            assertEquals(BelnapStatus.FALSE, decision.belnapStatus());
            assertEquals("REFUTED", decision.verdict());
            assertFalse(decision.permitsMerge());
            assertTrue(decision.escalated());
            assertEquals("Gemini Carbon (Medium)", decision.judgeModel());
            assertEquals(0.82, decision.conformalCutoff(), 1e-4);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void borderlineConfidenceAtTopJudgeRankAbstainsAsBelnapNeitherWithoutLooping() throws Exception {
        List<JsonNode> receivedRequests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/judge", exchange -> {
            String reqStr = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedRequests.add(objectMapper.readTree(reqStr));

            ObjectNode resp = objectMapper.createObjectNode();
            resp.put("outcome", "TEXT");
            resp.put("source", "agy:Gemini Carbon (High)");
            resp.put("text", """
                    VERDICT: CORROBORATED
                    CONFIDENCE: 0.61
                    COUNTEREXAMPLES_CHECKED: 3/3
                    EVIDENCE: Uncertain about edge case concurrency.""");
            byte[] out = resp.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        try {
            UUID projectId = UUID.randomUUID();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            JudgmentAgentClient client = new JudgmentAgentClient(objectMapper, baseUrl);
            BlindAdversarialJudgeService judge = new BlindAdversarialJudgeService(client);

            TaskEntity task = sampleTask(projectId, "Сервис замеров на Python 3.12");
            // Author Carbon (Medium) -> initial judge is already top rung Carbon (High)
            var decision = judge.judgeBeforeMerge(
                    task, UUID.randomUUID(), "sha-top-rung",
                    "diff --git a/server.py b/server.py\n+def handle(): pass",
                    "Ran 3 tests OK",
                    "Gemini Carbon (Medium)");

            assertEquals(1, receivedRequests.size(), "Already at top judge rank; must not re-invoke");
            assertEquals("Gemini Carbon (High)", receivedRequests.get(0).path("model").asText());
            assertEquals(BelnapStatus.NEITHER, decision.belnapStatus());
            assertEquals("UNDECIDABLE", decision.verdict());
            assertFalse(decision.permitsMerge());
            assertTrue(decision.reason().contains("SCOPE conformal abstention"));
            assertEquals(0.75, decision.conformalCutoff(), 1e-4);
        } finally {
            server.stop(0);
        }
    }
}
