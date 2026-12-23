package com.eneik.production.services.verification;

import com.eneik.production.models.persistence.FactoryRecordEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.repositories.FactoryRecordRepository;
import com.eneik.production.services.worker.verification.VerificationResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

/**
 * Pass 3 (Stage 1): Moves `.eneik/records/*` out of client repositories into the Factory DB
 * (`factory_records`) and stores objective Popperian runner evidence (`verification_runner_evidence`).
 *
 * Eliminates the conflict between FileScopeEnforcer (Raz D006) and gate/carrier records:
 * worktree `.eneik/records/**` files are captured into the Factory DB and removed from the worktree
 * BEFORE FileScopeEnforcer audits `git status --porcelain` and BEFORE `git commit`.
 */
@Service
public class FactoryRecordService {

    private static final Logger log = LoggerFactory.getLogger(FactoryRecordService.class);

    public static final String TYPE_VERIFICATION_RUNNER = "verification_runner_evidence";
    public static final String TYPE_QA_VERIFICATION = "qa_verification";
    public static final String TYPE_DESIGN_CHECK = "design_check";
    public static final String TYPE_REVIEW_VERDICT = "review_verdict";
    public static final String TYPE_FALSIFICATION_REPORT = "falsification_report";
    public static final String TYPE_BLIND_JUDGE = "blind_judge_verdict";
    public static final String TYPE_GENERIC_RECORD = "factory_record";

    private static final int MAX_OUTPUT_EXCERPT_CHARS = 8_000;

    private final FactoryRecordRepository repository;
    private final ObjectMapper objectMapper;

    public FactoryRecordService(FactoryRecordRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /**
     * Captures any `.eneik/records/**` files produced inside a product worktree into the Factory DB
     * and deletes `.eneik/records/` from the worktree so client repositories stay 100% clean of
     * factory metalanguage and never collide with FileScopeEnforcer.
     */
    public List<FactoryRecordEntity> captureAndCleanWorktreeRecords(Path worktreePath, TaskEntity task, UUID sessionId) {
        if (worktreePath == null || !Files.isDirectory(worktreePath)) {
            return List.of();
        }
        Path recordsRoot = worktreePath.resolve(".eneik").resolve("records");
        if (!Files.isDirectory(recordsRoot)) {
            return List.of();
        }

        List<FactoryRecordEntity> saved = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(recordsRoot)) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            for (Path file : files) {
                try {
                    String logicalPath = worktreePath.relativize(file).toString().replace('\\', '/');
                    byte[] bytes = Files.readAllBytes(file);
                    FactoryRecordEntity entity = new FactoryRecordEntity();
                    entity.setProjectId(task != null && task.getProject() != null ? task.getProject().getId() : null);
                    entity.setTaskId(task != null ? task.getId() : null);
                    entity.setSessionId(sessionId);
                    entity.setLogicalPath(logicalPath);
                    entity.setRecordType(classifyRecordType(logicalPath));
                    entity.setByteSize(bytes.length);
                    entity.setSha256(sha256Hex(bytes));
                    entity.setCreatedAt(Instant.now());

                    String lower = logicalPath.toLowerCase(Locale.ROOT);
                    if (lower.endsWith(".json")) {
                        entity.setContentType("application/json");
                        String text = new String(bytes, StandardCharsets.UTF_8);
                        entity.setTextContent(text);
                        try {
                            entity.setPayloadJson(objectMapper.readTree(text));
                        } catch (Exception ignored) {
                            // Keep malformed JSON in textContent so downstream gates can reject it explicitly
                        }
                    } else if (lower.endsWith(".png")) {
                        entity.setContentType("image/png");
                        ObjectNode meta = objectMapper.createObjectNode();
                        meta.put("binary", true);
                        meta.put("byteSize", bytes.length);
                        meta.put("sha256", entity.getSha256());
                        entity.setPayloadJson(meta);
                    } else {
                        entity.setContentType("text/plain");
                        entity.setTextContent(new String(bytes, StandardCharsets.UTF_8));
                    }

                    saved.add(repository.save(entity));
                } catch (Exception e) {
                    log.warn("FactoryRecordService: failed to capture {}: {}", file, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("FactoryRecordService: failed scanning {}: {}", recordsRoot, e.getMessage());
        }

        // Remove .eneik/records (and empty .eneik dir) from product worktree
        deleteRecursively(recordsRoot);
        Path dotEneik = worktreePath.resolve(".eneik");
        try {
            if (Files.isDirectory(dotEneik)) {
                try (Stream<Path> remaining = Files.list(dotEneik)) {
                    if (remaining.findAny().isEmpty()) {
                        Files.deleteIfExists(dotEneik);
                    }
                }
            }
        } catch (Exception ignored) {
        }

        if (!saved.isEmpty()) {
            log.info("FactoryRecordService: captured {} .eneik/records artifact(s) into Factory DB and cleaned worktree for task {}",
                    saved.size(), task != null ? task.getId() : "unknown");
        }
        return saved;
    }

    /**
     * Records objective output from LocalVerificationRunner (deterministic Popper stage 1) into Factory DB.
     * Used by VerificationEvidenceGate and BlindAdversarialJudgeService instead of trusting worker self-attestation.
     */
    public FactoryRecordEntity recordVerificationEvidence(TaskEntity task, UUID sessionId,
                                                          VerificationResult result, String commitSha) {
        if (result == null) {
            return null;
        }
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("passed", result.passed());
        payload.put("exitCode", result.exitCode());
        payload.put("testsRun", result.testsRun());
        payload.put("testsPassed", result.testsPassed());
        payload.put("testsFailed", result.testsFailed());
        payload.put("redToGreenVerified", result.redToGreenVerified());
        if (result.errorSignature() != null) {
            payload.put("errorSignature", result.errorSignature());
        }
        String rawOut = result.output() == null ? "" : result.output();
        String excerpt = rawOut.length() > MAX_OUTPUT_EXCERPT_CHARS
                ? rawOut.substring(rawOut.length() - MAX_OUTPUT_EXCERPT_CHARS)
                : rawOut;
        payload.put("outputExcerpt", excerpt);
        payload.put("source", "deterministic_local_verification_runner");

        FactoryRecordEntity entity = new FactoryRecordEntity();
        entity.setProjectId(task != null && task.getProject() != null ? task.getProject().getId() : null);
        entity.setTaskId(task != null ? task.getId() : null);
        entity.setSessionId(sessionId);
        entity.setRecordType(TYPE_VERIFICATION_RUNNER);
        entity.setLogicalPath("factory://verification/" + (task != null ? task.getId() : "unknown"));
        entity.setContentType("application/json");
        entity.setPayloadJson(payload);
        entity.setTextContent(excerpt);
        entity.setByteSize(excerpt.getBytes(StandardCharsets.UTF_8).length);
        entity.setSha256(sha256Hex(excerpt.getBytes(StandardCharsets.UTF_8)));
        entity.setCommitSha(commitSha);
        entity.setCreatedAt(Instant.now());
        return repository.save(entity);
    }

    public FactoryRecordEntity recordBlindJudgeVerdict(TaskEntity task, UUID sessionId, String commitSha,
                                                       String belnapStatus, String verdict, String reason,
                                                       String source) {
        return recordBlindJudgeVerdict(task, sessionId, commitSha, belnapStatus, verdict, reason, source,
                null, null, null, null, false, false);
    }

    /**
     * Pass 6.3: Records TDM blind judge verdict with calibration confidence, derived SCOPE cutoff,
     * and asymmetric judge/author model metadata into factory_records (no DB migration required).
     */
    public FactoryRecordEntity recordBlindJudgeVerdict(TaskEntity task, UUID sessionId, String commitSha,
                                                       String belnapStatus, String verdict, String reason,
                                                       String source,
                                                       Double confidence, Double conformalCutoff,
                                                       String judgeModel, String authorModel,
                                                       boolean tdmStructured, boolean escalated) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("belnapStatus", belnapStatus != null ? belnapStatus : "NEITHER");
        payload.put("verdict", verdict != null ? verdict : "UNDECIDABLE");
        payload.put("reason", reason != null ? reason : "");
        payload.put("source", source != null ? source : "unknown");
        payload.put("tdmStructured", tdmStructured);
        payload.put("escalated", escalated);
        if (commitSha != null) {
            payload.put("commitSha", commitSha);
        }
        if (confidence != null && Double.isFinite(confidence)) {
            payload.put("confidence", confidence);
        }
        if (conformalCutoff != null && Double.isFinite(conformalCutoff)) {
            payload.put("conformalCutoff", conformalCutoff);
        }
        if (judgeModel != null && !judgeModel.isBlank()) {
            payload.put("judgeModel", judgeModel);
        }
        if (authorModel != null && !authorModel.isBlank()) {
            payload.put("authorModel", authorModel);
        }

        FactoryRecordEntity entity = new FactoryRecordEntity();
        entity.setProjectId(task != null && task.getProject() != null ? task.getProject().getId() : null);
        entity.setTaskId(task != null ? task.getId() : null);
        entity.setSessionId(sessionId);
        entity.setRecordType(TYPE_BLIND_JUDGE);
        entity.setLogicalPath("factory://blind-judge/" + (task != null ? task.getId() : "unknown"));
        entity.setContentType("application/json");
        entity.setPayloadJson(payload);
        entity.setTextContent(reason != null ? reason : "");
        entity.setByteSize(entity.getTextContent().getBytes(StandardCharsets.UTF_8).length);
        entity.setSha256(sha256Hex(entity.getTextContent().getBytes(StandardCharsets.UTF_8)));
        entity.setCommitSha(commitSha);
        entity.setCreatedAt(Instant.now());
        return repository.save(entity);
    }

    public List<FactoryRecordEntity> findByProjectAndType(UUID projectId, String recordType) {
        if (projectId == null || recordType == null) {
            return List.of();
        }
        return repository.findByProjectIdAndRecordTypeOrderByCreatedAtDesc(projectId, recordType);
    }

    public Optional<FactoryRecordEntity> findLatestByTaskAndType(UUID taskId, String recordType) {
        if (taskId == null || recordType == null) {
            return Optional.empty();
        }
        return repository.findFirstByTaskIdAndRecordTypeOrderByCreatedAtDesc(taskId, recordType);
    }

    public Optional<FactoryRecordEntity> findLatestByTaskAndPath(UUID taskId, String logicalPath) {
        if (taskId == null || logicalPath == null) {
            return Optional.empty();
        }
        return repository.findFirstByTaskIdAndLogicalPathOrderByCreatedAtDesc(taskId, logicalPath);
    }

    public List<FactoryRecordEntity> findByTaskId(UUID taskId) {
        if (taskId == null) {
            return List.of();
        }
        return repository.findByTaskIdOrderByCreatedAtDesc(taskId);
    }

    public static String classifyRecordType(String logicalPath) {
        if (logicalPath == null) {
            return TYPE_GENERIC_RECORD;
        }
        String lower = logicalPath.toLowerCase(Locale.ROOT);
        if (lower.contains("qa-verification-")) return TYPE_QA_VERIFICATION;
        if (lower.contains("design-check-")) return TYPE_DESIGN_CHECK;
        if (lower.contains("review-verdict") || lower.contains("pr-review")) return TYPE_REVIEW_VERDICT;
        if (lower.contains("falsification")) return TYPE_FALSIFICATION_REPORT;
        return TYPE_GENERIC_RECORD;
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes != null ? bytes : new byte[0]);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
