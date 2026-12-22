package com.eneik.production.controllers;

import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

@RestController
@RequestMapping("/api/quality")
public class QualityMetricsController {

    private final PrReviewRepository prReviewRepository;
    private final TaskConflictRepository taskConflictRepository;
    private final JulesSessionRepository julesSessionRepository;
    private final TaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final OnboardingAuditFindingRepository onboardingAuditFindingRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.services.audit.SixSigmaAuditService sixSigmaAuditService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.services.quality.ProcessControlService processControlService;

    public QualityMetricsController(PrReviewRepository prReviewRepository,
                                    TaskConflictRepository taskConflictRepository,
                                    JulesSessionRepository julesSessionRepository,
                                    TaskRepository taskRepository,
                                    ProjectRepository projectRepository,
                                    OnboardingAuditFindingRepository onboardingAuditFindingRepository) {
        this.prReviewRepository = prReviewRepository;
        this.taskConflictRepository = taskConflictRepository;
        this.julesSessionRepository = julesSessionRepository;
        this.taskRepository = taskRepository;
        this.projectRepository = projectRepository;
        this.onboardingAuditFindingRepository = onboardingAuditFindingRepository;
    }

    @GetMapping("/conflict-dpmo")
    @Transactional(readOnly = true)
    public Map<String, Object> getConflictDpmo() {
        long mergedAllTime = prReviewRepository.countByMergedTrue();
        long conflictsAllTime = taskConflictRepository.count();
        long totalAttemptsAllTime = mergedAllTime + conflictsAllTime;
        double dpmoAllTime = totalAttemptsAllTime > 0 ? (double) conflictsAllTime / totalAttemptsAllTime * 1_000_000 : 0;

        Instant sevenDaysAgo = Instant.now().minus(7, ChronoUnit.DAYS);
        long mergedLast7Days = prReviewRepository.countByMergedTrueAndCreatedAtAfter(sevenDaysAgo);
        long conflictsLast7Days = taskConflictRepository.countByDetectedAtAfter(sevenDaysAgo);
        long totalAttemptsLast7Days = mergedLast7Days + conflictsLast7Days;
        double dpmoLast7Days = totalAttemptsLast7Days > 0 ? (double) conflictsLast7Days / totalAttemptsLast7Days * 1_000_000 : 0;

        // Calculate project breakdown without dereferencing LAZY TaskEntity proxies on TaskConflictEntity
        // (prevents HTTP 500 LazyInitializationException / EntityNotFoundException on orphaned conflicts).
        List<ProjectEntity> projects = projectRepository.findAll();
        List<Map<String, Object>> byProjectList = new ArrayList<>();

        if (!projects.isEmpty()) {
            List<PrReviewEntity> mergedReviews = prReviewRepository.findByMergedTrueAndJulesSessionIdIsNotNull();
            List<UUID> sessionIds = mergedReviews.stream().map(PrReviewEntity::getJulesSessionId).filter(Objects::nonNull).distinct().toList();
            List<JulesSessionEntity> sessions = sessionIds.isEmpty() ? List.of() : julesSessionRepository.findAllById(sessionIds);
            List<TaskConflictEntity> allConflicts = taskConflictRepository.findAll();

            Set<UUID> allRelevantTaskIds = new LinkedHashSet<>();
            for (JulesSessionEntity s : sessions) {
                if (s.getTaskId() != null) {
                    allRelevantTaskIds.add(s.getTaskId());
                }
            }
            for (TaskConflictEntity c : allConflicts) {
                UUID conflictTaskId = safeConflictTaskId(c);
                if (conflictTaskId != null) {
                    allRelevantTaskIds.add(conflictTaskId);
                }
            }

            List<TaskEntity> tasks = allRelevantTaskIds.isEmpty() ? List.of() : taskRepository.findAllById(allRelevantTaskIds);

            Map<UUID, UUID> taskToProjectMap = tasks.stream()
                    .filter(t -> t.getId() != null && t.getProject() != null && t.getProject().getId() != null)
                    .collect(java.util.stream.Collectors.toMap(TaskEntity::getId, t -> t.getProject().getId(), (a, b) -> a));

            Map<UUID, UUID> sessionToProjectMap = new HashMap<>();
            for (JulesSessionEntity s : sessions) {
                if (s.getTaskId() != null && taskToProjectMap.containsKey(s.getTaskId())) {
                    sessionToProjectMap.put(s.getId(), taskToProjectMap.get(s.getTaskId()));
                }
            }

            for (ProjectEntity project : projects) {
                UUID projId = project.getId();
                if (projId == null) {
                    continue;
                }

                long projMergedAll = mergedReviews.stream()
                        .filter(r -> projId.equals(sessionToProjectMap.get(r.getJulesSessionId())))
                        .count();
                long projConflictsAll = allConflicts.stream()
                        .filter(c -> {
                            UUID taskId = safeConflictTaskId(c);
                            return taskId != null && projId.equals(taskToProjectMap.get(taskId));
                        })
                        .count();
                long projTotalAttemptsAll = projMergedAll + projConflictsAll;
                double projDpmoAll = projTotalAttemptsAll > 0 ? (double) projConflictsAll / projTotalAttemptsAll * 1_000_000 : 0;

                long projMerged7 = mergedReviews.stream()
                        .filter(r -> r.getCreatedAt() != null && r.getCreatedAt().isAfter(sevenDaysAgo))
                        .filter(r -> projId.equals(sessionToProjectMap.get(r.getJulesSessionId())))
                        .count();
                long projConflicts7 = allConflicts.stream()
                        .filter(c -> c.getDetectedAt() != null && c.getDetectedAt().isAfter(sevenDaysAgo))
                        .filter(c -> {
                            UUID taskId = safeConflictTaskId(c);
                            return taskId != null && projId.equals(taskToProjectMap.get(taskId));
                        })
                        .count();
                long projTotalAttempts7 = projMerged7 + projConflicts7;
                double projDpmo7 = projTotalAttempts7 > 0 ? (double) projConflicts7 / projTotalAttempts7 * 1_000_000 : 0;

                Map<String, Object> projectEntry = new LinkedHashMap<>();
                projectEntry.put("projectId", projId);
                projectEntry.put("projectName", project.getName() != null ? project.getName() : projId.toString());
                projectEntry.put("totalMergeAttempts", projTotalAttemptsAll);
                projectEntry.put("conflicts", projConflictsAll);
                projectEntry.put("dpmo", projDpmoAll);
                projectEntry.put("measured", projTotalAttemptsAll > 0);
                projectEntry.put("last7Days", Map.of(
                        "totalMergeAttempts", projTotalAttempts7,
                        "conflicts", projConflicts7,
                        "dpmo", projDpmo7
                ));
                byProjectList.add(projectEntry);
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("totalMergeAttempts", totalAttemptsAllTime);
        response.put("conflicts", conflictsAllTime);
        response.put("dpmo", dpmoAllTime);
        response.put("measured", totalAttemptsAllTime > 0);
        response.put("last7Days", Map.of(
                "totalMergeAttempts", totalAttemptsLast7Days,
                "conflicts", conflictsLast7Days,
                "dpmo", dpmoLast7Days
        ));
        response.put("byProject", byProjectList);
        return response;
    }

    private static UUID safeConflictTaskId(TaskConflictEntity conflict) {
        if (conflict == null || conflict.getTask() == null) {
            return null;
        }
        try {
            return conflict.getTask().getId();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @GetMapping("/defect-summary")
    @Transactional(readOnly = true)
    public Map<String, Object> getDefectSummary() {
        List<TaskConflictEntity> conflicts = taskConflictRepository.findAll();

        List<TaskEntity> tasksWithReport = taskRepository.findByQualityGateReportIsNotNull().stream()
                .filter(t -> !t.isBaselineArchived())
                .toList();
        long qualityGateDefects = 0;
        List<Map<String, Object>> qualityGateItems = new ArrayList<>();
        for (TaskEntity task : tasksWithReport) {
            com.fasterxml.jackson.databind.JsonNode report = task.getQualityGateReport();
            if (report != null && report.has("checks")) {
                for (com.fasterxml.jackson.databind.JsonNode check : report.get("checks")) {
                    if (!check.path("passed").asBoolean(true)) {
                        qualityGateDefects++;
                        qualityGateItems.add(Map.of(
                                "taskId", task.getId(),
                                "checkName", check.path("name").asText("unknown"),
                                "description", check.path("description").asText("")
                        ));
                    }
                }
            }
        }

        List<OnboardingAuditFindingEntity> onboardingFindings = onboardingAuditFindingRepository.findAll();

        long totalDefects = conflicts.size() + qualityGateDefects + onboardingFindings.size();

        return Map.of(
                "totalDefects", totalDefects,
                "conflicts", Map.of(
                        "total", conflicts.size(),
                        "items", conflicts.stream().map(c -> Map.of(
                                "id", c.getId(),
                                "taskId", c.getTask() != null ? c.getTask().getId() : "",
                                "conflictType", c.getConflictType() != null ? c.getConflictType() : "",
                                "status", c.getResolutionStatus() != null ? c.getResolutionStatus() : ""
                        )).toList()
                ),
                "qualityGate", Map.of(
                        "total", qualityGateDefects,
                        "items", qualityGateItems
                ),
                "onboarding", Map.of(
                        "total", onboardingFindings.size(),
                        "items", onboardingFindings.stream().map(f -> Map.of(
                                "id", f.getId(),
                                "projectId", f.getProject() != null ? f.getProject().getId() : "",
                                "roleTag", f.getRoleTag(),
                                "severity", f.getSeverity(),
                                "filePath", f.getFilePath() != null ? f.getFilePath() : "",
                                "lineNumber", f.getLineNumber() != null ? f.getLineNumber() : 0,
                                "findingText", f.getFindingText()
                        )).toList()
                )
        );
    }

    /** Pass 4: Exposes the 3 physical KPIs (FPY, Tokens per Merged Task, Post-Merge Refutation Rate) and SPC control decision. */
    @GetMapping("/physical-kpis")
    @Transactional(readOnly = true)
    public Map<String, Object> getPhysicalKpis(@RequestParam(name = "projectId", required = false) UUID projectId) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (processControlService != null) {
            var decision = processControlService.evaluatePhysicalKpiControl(projectId, false);
            out.put("projectId", decision.projectId());
            out.put("lineStopRequired", decision.lineStopRequired());
            out.put("summaryReason", decision.summaryReason());
            out.put("physicalKpis", decision.physicalKpis());
            out.put("breaches", decision.breaches());
            out.put("controlLimits", decision.controlLimits());
            out.put("evaluatedAt", decision.evaluatedAt());
            return out;
        }
        if (sixSigmaAuditService != null) {
            var kpis = sixSigmaAuditService.computePhysicalKpis(projectId);
            out.put("projectId", kpis.projectId());
            out.put("lineStopRequired", false);
            out.put("physicalKpis", kpis);
            out.put("breaches", List.of());
            out.put("evaluatedAt", Instant.now());
            return out;
        }
        out.put("status", "unavailable");
        return out;
    }
}
