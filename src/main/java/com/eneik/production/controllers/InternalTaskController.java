package com.eneik.production.controllers;

import com.eneik.production.models.persistence.ClaimEntity;
import com.eneik.production.models.persistence.LinearIssueMetadataEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.repositories.ClaimRepository;
import com.eneik.production.repositories.LinearIssueMetadataRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.audit.TaskTerminalOverwriteAudit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Internal API for administrative synchronization scripts and diagnostic inspection.
 *
 * <p>Enforced by {@link com.eneik.production.security.ApiAuthorizationInterceptor}:
 * <ul>
 *   <li>Safe reads (GET) are restricted to localhost/loopback or require an authorized operator token/API key.</li>
 *   <li>Mutating calls (POST, PUT, PATCH, DELETE) require a valid operator token/API key regardless of source IP.</li>
 * </ul>
 *
 * <p>Bounded Queries (PRINCIPLED_INTEGRITY / D012, CATEGORY_ERROR_SCAN / D002):
 * All listing operations are project-scoped and strictly bounded by row ceilings to prevent
 * OutOfMemoryError and database exhaustion (incident 2026-08-11).
 */
@RestController
@RequestMapping("/internal/tasks")
public class InternalTaskController {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    private final TaskRepository taskRepository;
    private final LinearIssueMetadataRepository metadataRepository;
    private final ClaimRepository claimRepository;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public InternalTaskController(TaskRepository taskRepository,
                                  LinearIssueMetadataRepository metadataRepository,
                                  ClaimRepository claimRepository,
                                  JdbcTemplate jdbcTemplate,
                                  ObjectMapper objectMapper) {
        this.taskRepository = taskRepository;
        this.metadataRepository = metadataRepository;
        this.claimRepository = claimRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * Bounded and project-scoped task list (PRINCIPLED_INTEGRITY / D012).
     * Prevents unbounded full-table dumps that previously caused OOM crashes.
     */
    @GetMapping
    public List<TaskEntity> getAllTasks(
            @RequestParam(required = false) UUID projectId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer offset) {
        int boundedLimit = Math.max(1, Math.min(limit, MAX_LIMIT));
        int effectivePage = offset != null ? Math.max(0, offset / boundedLimit) : Math.max(0, page);
        Pageable pageable = PageRequest.of(effectivePage, boundedLimit);
        if (projectId != null) {
            return taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId, pageable);
        }
        return taskRepository.findAllByOrderByCreatedAtDesc(pageable);
    }

    /** Single-task direct lookup by ID - O(1) query instead of full-table scanning. */
    @GetMapping("/{id}")
    public ResponseEntity<TaskEntity> getTaskById(@PathVariable UUID id) {
        return taskRepository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    /** Lightweight, project-scoped status counts - single GROUP BY COUNT query, no task bodies serialized.
     * Built 2026-08-11 after a real incident: repeatedly polling the unscoped {@link #getAllTasks()}
     * (a 60MB, ~1100-row dump across every project) for status-check purposes contributed to an H2
     * OutOfMemoryError that crashed the database. Use this for any repeated/monitoring status check. */
    @GetMapping("/status-counts")
    @Transactional(readOnly = true)
    public Map<String, Long> statusCounts(@RequestParam UUID projectId) {
        Map<String, Long> counts = new java.util.LinkedHashMap<>();
        List<Object[]> rows = taskRepository.countGroupedByStatusForProject(projectId);
        if (rows != null) {
            for (Object[] row : rows) {
                if (row == null || row.length < 2 || row[0] == null || !(row[1] instanceof Number number)) {
                    continue;
                }
                long count = number.longValue();
                if (count <= 0) {
                    continue;
                }
                String statusKey = row[0] instanceof TaskStatus status ? status.name() : row[0].toString();
                counts.put(statusKey, count);
            }
        }
        return counts;
    }

    @PatchMapping("/{id}")
    public ResponseEntity<?> updateTask(@PathVariable UUID id, @RequestBody Map<String, Object> updates) {
        TaskEntity task = taskRepository.findById(id).orElse(null);
        if (task == null) {
            return ResponseEntity.notFound().build();
        }

        if (updates.containsKey("linearIssueId")) {
            task.setLinearIssueId((String) updates.get("linearIssueId"));
        }
        if (updates.containsKey("title")) {
            task.setTitle((String) updates.get("title"));
        }
        // Content-rewrite fields for manual task consolidation (e.g. collapsing a multi-task epic
        // the compiler over-decomposed back down to the operator-intended scope) - same one-off
        // manual-correction pattern as dependsOnTaskId/featureId below, content still traces back to
        // real compiler output, only the task-boundary is hand-edited.
        if (updates.containsKey("description")) {
            task.setDescription((String) updates.get("description"));
        }
        if (updates.containsKey("payload")) {
            Object rawPayload = updates.get("payload");
            task.setPayload(rawPayload == null ? null : objectMapper.valueToTree(rawPayload));
        }
        if (updates.containsKey("status")) {
            TaskStatus newStatus = TaskStatus.valueOf((String) updates.get("status"));
            if (Boolean.TRUE.equals(updates.get("revive"))) {
                task.initializeStatus(newStatus);
                task.setRetryCount(0);
                task.setLastBudgetResetAt(Instant.now());
            } else if (task.isTerminal() && task.getStatus() != newStatus) {
                UUID projectId = task.getProject() != null ? task.getProject().getId() : null;
                TaskTerminalOverwriteAudit.recordAttempt(task.getId(), projectId, task.getStatus(), newStatus);
                return ResponseEntity.status(org.springframework.http.HttpStatus.CONFLICT)
                        .body(java.util.Map.of("error", "Cannot overwrite terminal task status " + task.getStatus() + " with " + newStatus));
            }
            task.setStatus(newStatus);
        }
        // Manual correction for tasks whose cynefinDomain was mis-derived before the 2026-08-03 fix (see
        // TechnicalLeadCompiler.cynefinDomain) - restores the compiler's real original per-slice value.
        if (updates.containsKey("cynefinDomain")) {
            task.setCynefinDomain((String) updates.get("cynefinDomain"));
        }
        // Wiring fields for manually-inserted tasks (e.g. an operator patching a gap the compiler missed
        // into the existing graph) - the compiler's own buildTaskGraphFromSlices sets these the same way,
        // this just exposes the same two fields for a one-off manual correction.
        if (updates.containsKey("dependsOnTaskId")) {
            String rawId = (String) updates.get("dependsOnTaskId");
            if (rawId == null || rawId.isBlank()) {
                task.setDependsOn(null);
            } else {
                TaskEntity parent = taskRepository.findById(UUID.fromString(rawId)).orElse(null);
                if (parent == null) {
                    return ResponseEntity.badRequest().build();
                }
                task.setDependsOn(parent);
            }
        }
        if (updates.containsKey("featureId")) {
            String rawFeatureId = (String) updates.get("featureId");
            task.setFeatureId(rawFeatureId == null || rawFeatureId.isBlank() ? null : UUID.fromString(rawFeatureId));
        }
        // 2026-08-08 (manual correction, same class as featureId above): OpsAuditorService.createTargetedRecoveryTask
        // deliberately creates a recovery task with no sourceWishlistId (it is not itself a compiler-planned
        // slice) - correct for dispatch (isDependencySatisfied matches by role/featureId/semantic key, not
        // wishlist linkage), but it means a SUCCESSFUL recovery's real merge evidence can never be seen by
        // ClientDeliverableReadinessService's per-planned-item fulfillment check, which only ever looks at
        // tasks reachable via the original wishlist item's own sourceWishlistId. Confirmed live
        // (test-forty-third): task 48707ded (a successful recovery, real merged PR) has no sourceWishlistId,
        // so wishlist item d3ca9563's slot could never show fulfilled even though its real work shipped.
        // Wiring the successful recovery back to the original item it fulfilled is the honest fix - not
        // dismissing the item (which would falsely claim the scope was abandoned when it was actually
        // delivered, just under a different task record).
        if (updates.containsKey("sourceWishlistId")) {
            String rawWishlistId = (String) updates.get("sourceWishlistId");
            task.setSourceWishlistId(rawWishlistId == null || rawWishlistId.isBlank() ? null : UUID.fromString(rawWishlistId));
        }

        taskRepository.save(task);
        return ResponseEntity.ok().build();
    }

    @GetMapping("/by-linear-id/{linearIssueId}")
    public ResponseEntity<TaskEntity> getTaskByLinearId(@PathVariable String linearIssueId) {
        return taskRepository.findFirstByLinearIssueId(linearIssueId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/active-claim")
    public ResponseEntity<ClaimEntity> getActiveClaim(@PathVariable UUID id) {
        return claimRepository.findFirstByTaskIdAndReleasedAtIsNullOrderByClaimedAtDesc(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/metadata")
    public ResponseEntity<LinearIssueMetadataEntity> getMetadata(@PathVariable UUID id) {
        return metadataRepository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PatchMapping("/{id}/metadata")
    @Transactional
    public ResponseEntity<Void> updateMetadata(@PathVariable UUID id, @RequestBody Map<String, Object> updates) {
        if (!taskRepository.existsById(id)) {
            return ResponseEntity.notFound().build();
        }

        jdbcTemplate.update(
                """
                MERGE INTO linear_issue_metadata (task_id, linear_issue_id, blockers, dod_text, pr_url, last_synced_at)
                KEY (task_id)
                VALUES (
                    ?,
                    COALESCE(?, (SELECT linear_issue_id FROM linear_issue_metadata WHERE task_id = ?)),
                    COALESCE(?, (SELECT blockers FROM linear_issue_metadata WHERE task_id = ?)),
                    COALESCE(?, (SELECT dod_text FROM linear_issue_metadata WHERE task_id = ?)),
                    COALESCE(?, (SELECT pr_url FROM linear_issue_metadata WHERE task_id = ?)),
                    ?
                )
                """,
                id,
                (String) updates.get("linearIssueId"), id,
                (String) updates.get("blockers"), id,
                (String) updates.get("dodText"), id,
                (String) updates.get("prUrl"), id,
                Instant.now()
        );

        return ResponseEntity.ok().build();
    }
}
