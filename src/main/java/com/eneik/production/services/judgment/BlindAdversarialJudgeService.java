package com.eneik.production.services.judgment;

import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.services.quality.ProcessControlService;
import com.eneik.production.services.verification.FactoryRecordService;
import com.eneik.production.services.worker.BelnapStatus;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pass 3 (Stage 2): Pre-Merge Blind Adversarial Judge (Popper D008 + Tarski + Belnap D012).
 *
 * Strictly blind to worker self-reports: receives ONLY 3 objective inputs BEFORE merge to main:
 *   1. Verbatim operator brief from LineageEnvelope (`lineage_raw_operator_brief`) + acceptance criteria,
 *   2. Clean PR git diff with all `.eneik/**` / worker self-attestation files physically stripped,
 *   3. Objective test/CI execution log (from FactoryRecordService or GitHub CI checks).
 *
 * Belnap 4-valued fail-closed contract:
 *   - CORROBORATED (from a real LLM) -> BelnapStatus.TRUE  (may proceed to merge)
 *   - REFUTED                        -> BelnapStatus.FALSE (BLOCKS merge)
 *   - Timeout / 429 / UNAVAILABLE / heuristic-fallback / UNDECIDABLE
 *                                    -> BelnapStatus.NEITHER (BLOCKS merge; retry/escalate, NEVER SATISFIED)
 */
@Service
public class BlindAdversarialJudgeService {

    private static final Logger log = LoggerFactory.getLogger(BlindAdversarialJudgeService.class);

    public static final String MODEL_NEON_MEDIUM = "Gemini Neon (Medium)";
    public static final String MODEL_NEON_HIGH = "Gemini Neon (High)";
    public static final String MODEL_CARBON_MEDIUM = "Gemini Carbon (Medium)";
    public static final String MODEL_CARBON_HIGH = "Gemini Carbon (High)";

    private static final Pattern CONFIDENCE_PATTERN = Pattern.compile(
            "(?im)^\\s*CONFIDENCE\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)(%?)\\s*$");
    private static final Pattern COUNTEREXAMPLES_PATTERN = Pattern.compile(
            "(?im)^\\s*COUNTEREXAMPLES_CHECKED\\s*:\\s*(\\d+)\\s*/\\s*(\\d+)");

    public static final String BLIND_ADVERSARIAL_SYSTEM_INSTRUCTION = """
            You are a BLIND ADVERSARIAL POPPERIAN JUDGE auditing a pull request BEFORE it may merge into main.
            You do NOT trust the implementer. Your job is to attempt to REFUTE the pull request using the
            Top-Down Method (TDM) to eliminate anchoring bias.

            You are given ONLY three objective artifacts:
              1. The verbatim operator brief (LineageEnvelope) and acceptance criteria.
              2. The raw git diff of the pull request (stripped of any worker self-reports).
              3. The objective test/CI runner output.

            MANDATORY 3-PHASE TDM PROTOCOL:
              PHASE A — SPEC-FIRST COUNTEREXAMPLES (derived strictly from VERBATIM OPERATOR BRIEF and
                THIS TASK'S ACCEPTANCE CRITERIA BEFORE judging the diff):
                Formulate 3 concrete falsifying edge inputs / invariants (CE-1, CE-2, CE-3) that a genuine
                implementation MUST satisfy (boundary inputs, invalid payload / error handling, core contract).
              PHASE B — DIFF TRACE AGAINST PHASE A:
                Trace CE-1, CE-2, CE-3 against the actual git diff and objective test/CI log.
                Actively search for refutations:
                - Mock/hardcoded/fake implementations written only to pass a shallow test ("gaming the test").
                - Missing required behavior from THIS TASK'S declared ACCEPTANCE CRITERIA.
                - Direct contradiction of the verbatim operator brief (wrong domain, wrong stack, invented unrelated features, or violated constraints).
                - Stubs, TODO placeholders, swallowed exceptions, or zero meaningful assertions.
              PHASE C — VERDICT & CALIBRATED CONFIDENCE SIGNALS:
                Emit the exact structured header below. NEVER answer CORROBORATED if ANY CE-1..3 fails
                or if the implementation looks hardcoded to a test or omits required task behavior.

            IMPORTANT SCOPE RULE (Part vs Whole):
              - A multi-task wishlist is decomposed into vertical slices. This PR is responsible for
                completely implementing and testing THIS TASK'S ACCEPTANCE CRITERIA while staying strictly
                faithful to the domain, stack, language, and constraints of the VERBATIM OPERATOR BRIEF.
              - Do NOT refute a slice PR solely because other slices of the larger operator brief
                (e.g., UI, Dockerfile, or separate endpoints not listed in THIS TASK'S acceptance criteria)
                are assigned to sibling tasks.
              - DO refute if ANY part of THIS TASK'S acceptance criteria is missing/stubbed/hardcoded,
                or if the code contradicts the verbatim operator brief or introduces an alien domain.

            Output STRICTLY starting with one of these three verdicts on line 1:
              VERDICT: REFUTED
              VERDICT: CORROBORATED
              VERDICT: UNDECIDABLE

            Immediately followed by:
              CONFIDENCE: <0.00 to 1.00>
              COUNTEREXAMPLES_CHECKED: <passed>/<total>
              PHASE_A_SPEC_ORACLES:
              - CE-1: ...
              - CE-2: ...
              - CE-3: ...
              PHASE_B_DIFF_TRACE:
              - CE-1: PASS|FAIL|MISSING — <file/line evidence>
              - CE-2: PASS|FAIL|MISSING — <file/line evidence>
              - CE-3: PASS|FAIL|MISSING — <file/line evidence>
              EVIDENCE: <concise concrete summary citing file names and lines>""";

    private final JudgmentAgentClient judgmentAgentClient;
    private FactoryRecordService factoryRecordService;

    @Autowired(required = false)
    private ProcessControlService processControlService;

    @Autowired
    public BlindAdversarialJudgeService(JudgmentAgentClient judgmentAgentClient,
                                        @Autowired(required = false) FactoryRecordService factoryRecordService) {
        this.judgmentAgentClient = judgmentAgentClient;
        this.factoryRecordService = factoryRecordService;
    }

    public BlindAdversarialJudgeService(JudgmentAgentClient judgmentAgentClient) {
        this(judgmentAgentClient, null);
    }

    public void setFactoryRecordService(FactoryRecordService factoryRecordService) {
        this.factoryRecordService = factoryRecordService;
    }

    public void setProcessControlService(ProcessControlService processControlService) {
        this.processControlService = processControlService;
    }

    public record BlindJudgeDecision(
            BelnapStatus belnapStatus,
            String verdict,
            String reason,
            String source,
            String commitSha,
            Double confidence,
            Double conformalCutoff,
            String judgeModel,
            boolean tdmStructured,
            boolean escalated
    ) {
        public BlindJudgeDecision(BelnapStatus belnapStatus, String verdict, String reason,
                                  String source, String commitSha) {
            this(belnapStatus, verdict, reason, source, commitSha, null, null, null, false, false);
        }

        public boolean permitsMerge() {
            return belnapStatus == BelnapStatus.TRUE;
        }
    }

    /**
     * Pass 6.3 (Asymmetric Judge Model Escalation):
     * Always ranks the Blind Judge strictly above the PR author model wherever the AGY ladder permits:
     *   - Neon (Medium) / unknown / deepseek -> Neon (High)    [escalated -> Carbon (Medium)]
     *   - Neon (High)                        -> Carbon (Medium)[escalated -> Carbon (High)]
     *   - Carbon (Medium)                    -> Carbon (High)  [escalated -> Carbon (High)]
     *   - Carbon (High) / Orchestrator       -> Carbon (High)  [escalated -> Carbon (High)]
     */
    public static String resolveJudgeModelForAuthor(String authorModel, boolean escalated) {
        int authorRank = authorModelRank(authorModel);
        int baseJudgeRank = Math.max(1, Math.min(3, authorRank + 1));
        int targetRank = escalated ? Math.min(3, baseJudgeRank + 1) : baseJudgeRank;
        return switch (targetRank) {
            case 3 -> MODEL_CARBON_HIGH;
            case 2 -> MODEL_CARBON_MEDIUM;
            default -> MODEL_NEON_HIGH;
        };
    }

    private static int authorModelRank(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return 0;
        }
        String s = modelName.trim().toLowerCase(Locale.ROOT);
        if (s.contains("orchestrator")) {
            return 3;
        }
        if (s.contains("carbon")) {
            return (s.contains("high") || s.contains("xhigh")) ? 3 : 2;
        }
        if (s.contains("neon")) {
            return (s.contains("high") || s.contains("xhigh")) ? 1 : 0;
        }
        return 0;
    }

    /**
     * Runs the pre-merge blind adversarial judgment bound to the PR's head commit SHA.
     */
    public BlindJudgeDecision judgeBeforeMerge(TaskEntity task, UUID sessionId,
                                               String commitSha, String rawPrDiff, String testAndCiLog) {
        return judgeBeforeMerge(task, sessionId, commitSha, rawPrDiff, testAndCiLog, null);
    }

    /**
     * Pass 6.3: Runs TDM pre-merge blind judgment with asymmetric judge model escalation over
     * {@code authorModel} and SCOPE conformal risk control ({@code ALONZO_CHERCH_21_DERIVED_CUTOFF}).
     */
    public BlindJudgeDecision judgeBeforeMerge(TaskEntity task, UUID sessionId,
                                               String commitSha, String rawPrDiff, String testAndCiLog,
                                               String authorModel) {
        String verbatimBrief = extractVerbatimBrief(task);
        String acceptanceCriteria = extractAcceptanceCriteria(task);
        String cleanDiff = stripWorkerSelfReportsFromDiff(rawPrDiff);
        String effectiveTestLog = resolveObjectiveTestLog(task, testAndCiLog);

        UUID projectId = (task != null && task.getProject() != null) ? task.getProject().getId() : null;
        ProcessControlService.ConformalCutoffResult conformal = (processControlService != null && projectId != null)
                ? processControlService.computeDerivedConformalCutoff(projectId)
                : ProcessControlService.coldStartFallbackCutoff(projectId);

        String initialJudgeModel = resolveJudgeModelForAuthor(authorModel, false);
        String escalatedJudgeModel = resolveJudgeModelForAuthor(authorModel, true);

        String prompt = buildBlindPrompt(verbatimBrief, acceptanceCriteria, cleanDiff, effectiveTestLog);
        JudgmentAgentClient.TextJudgmentResult llmResult = judgmentAgentClient.judgeBlindText(
                prompt, BLIND_ADVERSARIAL_SYSTEM_INSTRUCTION, commitSha, initialJudgeModel, authorModel);

        if (llmResult.belnapStatus() != BelnapStatus.TRUE) {
            BlindJudgeDecision neither = new BlindJudgeDecision(
                    BelnapStatus.NEITHER,
                    "UNDECIDABLE",
                    "Blind judge unavailable (Belnap NEITHER): " + llmResult.reason(),
                    llmResult.source(),
                    commitSha,
                    null,
                    conformal.cutoff(),
                    initialJudgeModel,
                    false,
                    false);
            persistDecision(task, sessionId, authorModel, neither);
            log.warn("[BLIND-JUDGE] Task {} SHA {} -> Belnap NEITHER (blocking merge): {}",
                    task != null ? task.getId() : "null", commitSha, neither.reason());
            return neither;
        }

        BlindJudgeDecision decision = parseBlindVerdict(
                llmResult.text(), llmResult.source(), commitSha, conformal.cutoff(), initialJudgeModel, false);

        boolean belowConformalCutoff = decision.belnapStatus() == BelnapStatus.TRUE
                && (decision.confidence() == null || decision.confidence() < conformal.cutoff());
        boolean tdmContradiction = decision.belnapStatus() == BelnapStatus.NEITHER
                && decision.reason() != null
                && decision.reason().contains("TDM_COUNTEREXAMPLE_CONTRADICTION");

        if (belowConformalCutoff || tdmContradiction) {
            if (!initialJudgeModel.equals(escalatedJudgeModel)) {
                log.warn("[BLIND-JUDGE-SCOPE] Task {} SHA {} borderline/contradictory under {} (conf={}, cutoff={}, mode={}) -> escalating to {}",
                        task != null ? task.getId() : "null", commitSha, initialJudgeModel,
                        decision.confidence(), conformal.cutoff(), conformal.mode(), escalatedJudgeModel);
                String escalatedCommitKey = (commitSha == null ? "" : commitSha) + ":tdm-escalated:" + escalatedJudgeModel;
                JudgmentAgentClient.TextJudgmentResult escalatedResult = judgmentAgentClient.judgeBlindText(
                        prompt, BLIND_ADVERSARIAL_SYSTEM_INSTRUCTION, escalatedCommitKey, escalatedJudgeModel, authorModel);

                if (escalatedResult.belnapStatus() != BelnapStatus.TRUE) {
                    decision = new BlindJudgeDecision(
                            BelnapStatus.NEITHER,
                            "UNDECIDABLE",
                            String.format(Locale.US,
                                    "SCOPE conformal abstention: borderline under %s (conf=%s < cutoff=%.4f) and escalation to %s unavailable (%s)",
                                    initialJudgeModel, decision.confidence(), conformal.cutoff(),
                                    escalatedJudgeModel, escalatedResult.reason()),
                            escalatedResult.source(),
                            commitSha,
                            decision.confidence(),
                            conformal.cutoff(),
                            escalatedJudgeModel,
                            decision.tdmStructured(),
                            true);
                } else {
                    BlindJudgeDecision escalatedDecision = parseBlindVerdict(
                            escalatedResult.text(), escalatedResult.source(), commitSha,
                            conformal.cutoff(), escalatedJudgeModel, true);
                    if (escalatedDecision.belnapStatus() == BelnapStatus.TRUE
                            && (escalatedDecision.confidence() == null || escalatedDecision.confidence() < conformal.cutoff())) {
                        String escConfStr = escalatedDecision.confidence() == null
                                ? "missing/null"
                                : String.format(Locale.US, "%.4f", escalatedDecision.confidence());
                        decision = new BlindJudgeDecision(
                                BelnapStatus.NEITHER,
                                "UNDECIDABLE",
                                String.format(Locale.US,
                                        "SCOPE conformal abstention after escalation to %s: confidence %s < %s cutoff %.4f (%s)",
                                        escalatedJudgeModel, escConfStr,
                                        conformal.mode(), conformal.cutoff(), escalatedDecision.reason()),
                                escalatedDecision.source(),
                                commitSha,
                                escalatedDecision.confidence(),
                                conformal.cutoff(),
                                escalatedJudgeModel,
                                escalatedDecision.tdmStructured(),
                                true);
                    } else {
                        decision = escalatedDecision;
                    }
                }
            } else if (belowConformalCutoff) {
                String confStr = decision.confidence() == null
                        ? "missing/null"
                        : String.format(Locale.US, "%.4f", decision.confidence());
                decision = new BlindJudgeDecision(
                        BelnapStatus.NEITHER,
                        "UNDECIDABLE",
                        String.format(Locale.US,
                                "SCOPE conformal abstention at top judge rank %s: confidence %s < %s cutoff %.4f (%s)",
                                initialJudgeModel, confStr, conformal.mode(), conformal.cutoff(), decision.reason()),
                        decision.source(),
                        commitSha,
                        decision.confidence(),
                        conformal.cutoff(),
                        initialJudgeModel,
                        decision.tdmStructured(),
                        false);
            }
        }

        persistDecision(task, sessionId, authorModel, decision);
        log.info("[BLIND-JUDGE] Task {} SHA {} judge={} author={} conf={} cutoff={} ({}) escalated={} -> {} ({})",
                task != null ? task.getId() : "null", commitSha, decision.judgeModel(), authorModel,
                decision.confidence(), decision.conformalCutoff(), conformal.mode(), decision.escalated(),
                decision.belnapStatus(), decision.verdict());
        return decision;
    }

    public static String extractVerbatimBrief(TaskEntity task) {
        if (task == null) {
            return "(no task)";
        }
        JsonNode payload = task.getPayload();
        if (payload != null) {
            String rawBrief = payload.path("lineage_raw_operator_brief").asText("").trim();
            if (!rawBrief.isEmpty()) {
                return rawBrief;
            }
        }
        StringBuilder sb = new StringBuilder();
        if (task.getTitle() != null && !task.getTitle().isBlank()) {
            sb.append(task.getTitle().trim());
        }
        if (task.getDescription() != null && !task.getDescription().isBlank()) {
            if (!sb.isEmpty()) sb.append("\n");
            sb.append(task.getDescription().trim());
        }
        return sb.isEmpty() ? "(empty brief)" : sb.toString();
    }

    public static String extractAcceptanceCriteria(TaskEntity task) {
        if (task == null) return "";
        if (task.getAcceptanceCriteria() != null && !task.getAcceptanceCriteria().isBlank()) {
            return task.getAcceptanceCriteria().trim();
        }
        JsonNode payload = task.getPayload();
        if (payload != null) {
            JsonNode ac = payload.has("acceptanceCriteria") ? payload.get("acceptanceCriteria") : payload.get("acceptance_criteria");
            if (ac != null && !ac.isNull()) {
                return ac.isTextual() ? ac.asText().trim() : ac.toString();
            }
        }
        return "";
    }

    /**
     * Physically strips all `.eneik/**`, `qa-verification-*`, `task-plan-*`, and worker self-report
     * sections from a unified git diff so the Blind Judge sees ONLY real product code & tests.
     */
    public static String stripWorkerSelfReportsFromDiff(String rawDiff) {
        if (rawDiff == null || rawDiff.isBlank()) {
            return "";
        }
        String[] sections = rawDiff.split("(?=^diff --git )", -1);
        List<String> kept = new ArrayList<>();
        for (String section : sections) {
            if (section.isBlank()) continue;
            String firstLine = section.split("\\r?\\n", 2)[0];
            String lower = firstLine.toLowerCase(Locale.ROOT);
            if (lower.contains("a/.eneik/") || lower.contains("b/.eneik/")
                    || lower.contains("qa-verification-")
                    || lower.contains("task-plan-")
                    || lower.contains("review-verdict-")
                    || lower.contains("design-check-")) {
                continue;
            }
            kept.add(section);
        }
        return String.join("", kept).trim();
    }

    private String resolveObjectiveTestLog(TaskEntity task, String ciLog) {
        StringBuilder sb = new StringBuilder();
        if (factoryRecordService != null && task != null && task.getId() != null) {
            factoryRecordService.findLatestByTaskAndType(task.getId(), FactoryRecordService.TYPE_VERIFICATION_RUNNER)
                    .ifPresent(rec -> {
                        if (rec.getPayloadJson() != null) {
                            JsonNode p = rec.getPayloadJson();
                            sb.append("LOCAL POPPER RUNNER: passed=").append(p.path("passed").asBoolean(false))
                                    .append(", testsRun=").append(p.path("testsRun").asInt(0))
                                    .append(", testsPassed=").append(p.path("testsPassed").asInt(0))
                                    .append(", testsFailed=").append(p.path("testsFailed").asInt(0))
                                    .append(", redToGreen=").append(p.path("redToGreenVerified").asBoolean(false))
                                    .append("\n");
                            String excerpt = p.path("outputExcerpt").asText("");
                            if (!excerpt.isBlank()) {
                                sb.append(excerpt.length() > 4000 ? excerpt.substring(excerpt.length() - 4000) : excerpt).append("\n");
                            }
                        }
                    });
        }
        if (ciLog != null && !ciLog.isBlank()) {
            sb.append("CI CHECKS LOG:\n").append(ciLog.trim());
        }
        return sb.isEmpty() ? "(no test/CI log available)" : sb.toString().trim();
    }

    public static String buildBlindPrompt(String verbatimBrief, String acceptanceCriteria,
                                          String cleanDiff, String testLog) {
        return "VERBATIM OPERATOR BRIEF (LineageEnvelope)\n"
                + verbatimBrief + "\n\n"
                + "ACCEPTANCE CRITERIA THIS TASK CARRIED\n"
                + (acceptanceCriteria == null || acceptanceCriteria.isBlank() ? "(none declared)" : acceptanceCriteria) + "\n\n"
                + "OBJECTIVE TEST AND CI LOG\n"
                + (testLog == null || testLog.isBlank() ? "(none)" : testLog) + "\n\n"
                + "DIFF\n"
                + (cleanDiff == null || cleanDiff.isBlank() ? "(empty diff)" : cleanDiff);
    }

    public static BlindJudgeDecision parseBlindVerdict(String rawText, String source, String commitSha) {
        return parseBlindVerdict(rawText, source, commitSha, null, null, false);
    }

    public static BlindJudgeDecision parseBlindVerdict(String rawText, String source, String commitSha,
                                                       Double conformalCutoff, String judgeModel, boolean escalated) {
        if (rawText == null || rawText.isBlank()) {
            return new BlindJudgeDecision(BelnapStatus.NEITHER, "UNDECIDABLE",
                    "Empty response from blind judge", source, commitSha,
                    null, conformalCutoff, judgeModel, false, escalated);
        }
        String trimmed = rawText.trim();
        String firstLine = trimmed.split("\\r?\\n", 2)[0].trim().toUpperCase(Locale.ROOT);
        String body = trimmed.contains("\n") ? trimmed.substring(trimmed.indexOf('\n') + 1).trim() : trimmed;

        Double confidence = extractConfidence(trimmed);
        int[] ceCounts = extractCounterexamplesChecked(trimmed);
        boolean tdmStructured = confidence != null
                || ceCounts != null
                || trimmed.toUpperCase(Locale.ROOT).contains("PHASE_A_SPEC_ORACLES")
                || trimmed.toUpperCase(Locale.ROOT).contains("PHASE A");

        if (firstLine.contains("REFUTED") || firstLine.contains("REJECTED") || firstLine.contains("REQUEST_CHANGES")) {
            return new BlindJudgeDecision(BelnapStatus.FALSE, "REFUTED",
                    body.isBlank() ? trimmed : body, source, commitSha,
                    confidence, conformalCutoff, judgeModel, tdmStructured, escalated);
        }
        if (firstLine.contains("UNDECIDABLE") || firstLine.contains("NEITHER") || firstLine.contains("UNAVAILABLE")) {
            return new BlindJudgeDecision(BelnapStatus.NEITHER, "UNDECIDABLE",
                    body.isBlank() ? trimmed : body, source, commitSha,
                    confidence, conformalCutoff, judgeModel, tdmStructured, escalated);
        }
        if (firstLine.equals("VERDICT: CORROBORATED") || firstLine.equals("CORROBORATED")
                || firstLine.equals("VERDICT: SATISFIED") || firstLine.equals("SATISFIED")) {
            // Pass 6.3 TDM consistency guard: CORROBORATED with failed Phase-A counterexamples is contradictory -> fail-closed
            if (ceCounts != null && ceCounts[1] > 0 && ceCounts[0] < ceCounts[1]) {
                return new BlindJudgeDecision(
                        BelnapStatus.NEITHER,
                        "UNDECIDABLE",
                        String.format(Locale.US,
                                "TDM_COUNTEREXAMPLE_CONTRADICTION: judge output CORROBORATED despite only %d/%d spec counterexamples passing. %s",
                                ceCounts[0], ceCounts[1], body),
                        source,
                        commitSha,
                        confidence,
                        conformalCutoff,
                        judgeModel,
                        true,
                        escalated);
            }
            return new BlindJudgeDecision(BelnapStatus.TRUE, "CORROBORATED",
                    body.isBlank() ? "Corroborated by blind adversarial judge" : body, source, commitSha,
                    confidence, conformalCutoff, judgeModel, tdmStructured, escalated);
        }
        // Fail-closed: unrecognized prose never silently passes
        return new BlindJudgeDecision(BelnapStatus.NEITHER, "UNDECIDABLE",
                "Unrecognized blind judge response format: " + firstLine, source, commitSha,
                confidence, conformalCutoff, judgeModel, tdmStructured, escalated);
    }

    static Double extractConfidence(String rawText) {
        if (rawText == null || rawText.isBlank()) return null;
        Matcher m = CONFIDENCE_PATTERN.matcher(rawText);
        if (!m.find()) return null;
        try {
            double val = Double.parseDouble(m.group(1));
            boolean pct = "%".equals(m.group(2)) || val > 1.0;
            if (pct && val <= 100.0) {
                val = val / 100.0;
            }
            if (!Double.isFinite(val) || val < 0.0 || val > 1.0) {
                return null;
            }
            return Math.round(val * 10_000.0) / 10_000.0;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static int[] extractCounterexamplesChecked(String rawText) {
        if (rawText == null || rawText.isBlank()) return null;
        Matcher m = COUNTEREXAMPLES_PATTERN.matcher(rawText);
        if (!m.find()) return null;
        try {
            int passed = Integer.parseInt(m.group(1));
            int total = Integer.parseInt(m.group(2));
            return new int[]{passed, total};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void persistDecision(TaskEntity task, UUID sessionId, String authorModel, BlindJudgeDecision decision) {
        if (factoryRecordService == null || task == null) return;
        try {
            factoryRecordService.recordBlindJudgeVerdict(
                    task, sessionId, decision.commitSha(),
                    decision.belnapStatus().name(), decision.verdict(), decision.reason(), decision.source(),
                    decision.confidence(), decision.conformalCutoff(), decision.judgeModel(), authorModel,
                    decision.tdmStructured(), decision.escalated());
        } catch (Exception e) {
            log.debug("[BLIND-JUDGE] failed to persist verdict record: {}", e.getMessage());
        }
    }
}
