package com.eneik.production.services.judgment;

import com.eneik.production.models.persistence.TaskEntity;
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

    public static final String BLIND_ADVERSARIAL_SYSTEM_INSTRUCTION = """
            You are a BLIND ADVERSARIAL POPPERIAN JUDGE auditing a pull request BEFORE it may merge into main.
            You do NOT trust the implementer. Your job is to attempt to REFUTE the pull request.

            You are given ONLY three objective artifacts:
              1. The verbatim operator brief (LineageEnvelope) and acceptance criteria.
              2. The raw git diff of the pull request (stripped of any worker self-reports).
              3. The objective test/CI runner output.

            Actively search for refutations:
              - Mock/hardcoded/fake implementations written only to pass a shallow test ("gaming the test").
              - Missing required behavior from THIS TASK'S declared ACCEPTANCE CRITERIA.
              - Direct contradiction of the verbatim operator brief (wrong domain, wrong stack, invented unrelated features, or violated constraints).
              - Stubs, TODO placeholders, swallowed exceptions, or zero meaningful assertions.
              - Mismatch between declared acceptance criteria and actual code in the diff.

            IMPORTANT SCOPE RULE (Part vs Whole):
              - A multi-task wishlist is decomposed into vertical slices. This PR is responsible for
                completely implementing and testing THIS TASK'S ACCEPTANCE CRITERIA while staying strictly
                faithful to the domain, stack, language, and constraints of the VERBATIM OPERATOR BRIEF.
              - Do NOT refute a slice PR solely because other slices of the larger operator brief
                (e.g., UI, Dockerfile, or separate endpoints not listed in THIS TASK'S acceptance criteria)
                are assigned to sibling tasks.
              - DO refute if ANY part of THIS TASK'S acceptance criteria is missing/stubbed/hardcoded,
                or if the code contradicts the verbatim operator brief or introduces an alien domain.

            Output strictly starting with one of these three verdicts on the first line:
              VERDICT: REFUTED
              VERDICT: CORROBORATED
              VERDICT: UNDECIDABLE

            Follow with concise, concrete evidence citing file names and lines from the diff or test log.
            NEVER answer CORROBORATED if the implementation looks hardcoded to a test or omits required task behavior.""";

    private final JudgmentAgentClient judgmentAgentClient;
    private FactoryRecordService factoryRecordService;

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

    public record BlindJudgeDecision(
            BelnapStatus belnapStatus,
            String verdict,
            String reason,
            String source,
            String commitSha
    ) {
        public boolean permitsMerge() {
            return belnapStatus == BelnapStatus.TRUE;
        }
    }

    /**
     * Runs the pre-merge blind adversarial judgment bound to the PR's head commit SHA.
     */
    public BlindJudgeDecision judgeBeforeMerge(TaskEntity task, UUID sessionId,
                                               String commitSha, String rawPrDiff, String testAndCiLog) {
        String verbatimBrief = extractVerbatimBrief(task);
        String acceptanceCriteria = extractAcceptanceCriteria(task);
        String cleanDiff = stripWorkerSelfReportsFromDiff(rawPrDiff);
        String effectiveTestLog = resolveObjectiveTestLog(task, testAndCiLog);

        String prompt = buildBlindPrompt(verbatimBrief, acceptanceCriteria, cleanDiff, effectiveTestLog);
        JudgmentAgentClient.TextJudgmentResult llmResult =
                judgmentAgentClient.judgeBlindText(prompt, BLIND_ADVERSARIAL_SYSTEM_INSTRUCTION, commitSha);

        if (llmResult.belnapStatus() != BelnapStatus.TRUE) {
            BlindJudgeDecision neither = new BlindJudgeDecision(
                    BelnapStatus.NEITHER,
                    "UNDECIDABLE",
                    "Blind judge unavailable (Belnap NEITHER): " + llmResult.reason(),
                    llmResult.source(),
                    commitSha);
            persistDecision(task, sessionId, neither);
            log.warn("[BLIND-JUDGE] Task {} SHA {} -> Belnap NEITHER (blocking merge): {}",
                    task != null ? task.getId() : "null", commitSha, neither.reason());
            return neither;
        }

        BlindJudgeDecision decision = parseBlindVerdict(llmResult.text(), llmResult.source(), commitSha);
        persistDecision(task, sessionId, decision);
        log.info("[BLIND-JUDGE] Task {} SHA {} -> {} ({})",
                task != null ? task.getId() : "null", commitSha, decision.belnapStatus(), decision.verdict());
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
        if (rawText == null || rawText.isBlank()) {
            return new BlindJudgeDecision(BelnapStatus.NEITHER, "UNDECIDABLE",
                    "Empty response from blind judge", source, commitSha);
        }
        String trimmed = rawText.trim();
        String firstLine = trimmed.split("\\r?\\n", 2)[0].trim().toUpperCase(Locale.ROOT);
        String body = trimmed.contains("\n") ? trimmed.substring(trimmed.indexOf('\n') + 1).trim() : trimmed;

        if (firstLine.contains("REFUTED") || firstLine.contains("REJECTED") || firstLine.contains("REQUEST_CHANGES")) {
            return new BlindJudgeDecision(BelnapStatus.FALSE, "REFUTED",
                    body.isBlank() ? trimmed : body, source, commitSha);
        }
        if (firstLine.contains("UNDECIDABLE") || firstLine.contains("NEITHER") || firstLine.contains("UNAVAILABLE")) {
            return new BlindJudgeDecision(BelnapStatus.NEITHER, "UNDECIDABLE",
                    body.isBlank() ? trimmed : body, source, commitSha);
        }
        if (firstLine.equals("VERDICT: CORROBORATED") || firstLine.equals("CORROBORATED")
                || firstLine.equals("VERDICT: SATISFIED") || firstLine.equals("SATISFIED")) {
            return new BlindJudgeDecision(BelnapStatus.TRUE, "CORROBORATED",
                    body.isBlank() ? "Corroborated by blind adversarial judge" : body, source, commitSha);
        }
        // Fail-closed: unrecognized prose never silently passes
        return new BlindJudgeDecision(BelnapStatus.NEITHER, "UNDECIDABLE",
                "Unrecognized blind judge response format: " + firstLine, source, commitSha);
    }

    private void persistDecision(TaskEntity task, UUID sessionId, BlindJudgeDecision decision) {
        if (factoryRecordService == null || task == null) return;
        try {
            factoryRecordService.recordBlindJudgeVerdict(
                    task, sessionId, decision.commitSha(),
                    decision.belnapStatus().name(), decision.verdict(), decision.reason(), decision.source());
        } catch (Exception e) {
            log.debug("[BLIND-JUDGE] failed to persist verdict record: {}", e.getMessage());
        }
    }
}
