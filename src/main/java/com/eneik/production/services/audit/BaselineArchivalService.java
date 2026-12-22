package com.eneik.production.services.audit;

import com.eneik.production.models.persistence.FactoryBaselineSnapshotEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.repositories.FactoryBaselineSnapshotRepository;
import com.eneik.production.repositories.TaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * Pass 4: Archives legacy pre-redesign spam tails (e.g., 1,150+ failed {@code Recovery:} clones)
 * into an immutable historical baseline cohort ({@code pre-redesign}) without deleting rows.
 * Live Six Sigma, SPC, and OperationalTruth instruments exclude archived cohorts so post-redesign
 * measurements stay physically clean while the historical baseline remains auditable.
 */
@Service
public class BaselineArchivalService {

    private static final Logger log = LoggerFactory.getLogger(BaselineArchivalService.class);

    public static final Instant DEFAULT_REDESIGN_CUTOVER = Instant.parse("2026-12-22T00:00:00Z");

    private final TaskRepository taskRepository;
    private final FactoryBaselineSnapshotRepository snapshotRepository;

    public BaselineArchivalService(TaskRepository taskRepository,
                                   FactoryBaselineSnapshotRepository snapshotRepository) {
        this.taskRepository = taskRepository;
        this.snapshotRepository = snapshotRepository;
    }

    public record ArchivalResult(
            String cohortName,
            UUID projectId,
            long newlyArchivedCount,
            long totalArchivedInCohort,
            long failedTasksInCohort,
            long recoveryTasksInCohort,
            long doneTasksInCohort,
            double historicalFpy,
            UUID snapshotId,
            Instant archivedAt
    ) {}

    /**
     * Archives legacy failed / Recovery tasks created before {@code cutover} into {@code cohortName}
     * and persists an immutable {@link FactoryBaselineSnapshotEntity} summarizing the archived baseline.
     */
    @Transactional
    public ArchivalResult archiveLegacyTail(UUID projectId, String cohortName, Instant cutover, String notes) {
        String cohort = (cohortName == null || cohortName.isBlank())
                ? FactoryBaselineSnapshotEntity.COHORT_PRE_REDESIGN
                : cohortName.trim();
        Instant cutoff = cutover != null ? cutover : DEFAULT_REDESIGN_CUTOVER;

        List<TaskEntity> scopedTasks = projectId != null
                ? taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId)
                : taskRepository.findAll();

        Instant now = Instant.now();
        List<TaskEntity> toArchive = new ArrayList<>();
        for (TaskEntity task : scopedTasks) {
            if (task.isBaselineArchived()) {
                continue;
            }
            boolean beforeCutover = task.getCreatedAt() != null && task.getCreatedAt().isBefore(cutoff);
            boolean isLegacySpam = task.getStatus() == TaskStatus.failed || task.isRecoveryTaskName();
            if (beforeCutover && isLegacySpam) {
                task.setBaselineCohort(cohort);
                task.setArchivedAt(now);
                toArchive.add(task);
            }
        }
        if (!toArchive.isEmpty()) {
            taskRepository.saveAll(toArchive);
        }

        // Compute full cohort totals (including rows already tagged by migration V151)
        List<TaskEntity> cohortTasks = scopedTasks.stream()
                .filter(t -> cohort.equals(t.getBaselineCohort()))
                .toList();
        long failedCount = cohortTasks.stream().filter(t -> t.getStatus() == TaskStatus.failed).count();
        long recoveryCount = cohortTasks.stream().filter(TaskEntity::isRecoveryTaskName).count();
        long doneCount = cohortTasks.stream()
                .filter(t -> t.getStatus() == TaskStatus.done || t.getStatus() == TaskStatus.spike_completed)
                .count();
        long terminalTotal = failedCount + doneCount;
        double historicalFpy = terminalTotal > 0 ? (double) doneCount / terminalTotal : 0.0;

        FactoryBaselineSnapshotEntity snapshot = new FactoryBaselineSnapshotEntity();
        snapshot.setCohortName(cohort);
        snapshot.setProjectId(projectId);
        snapshot.setArchivedTasksCount(cohortTasks.size());
        snapshot.setFailedTasksCount(failedCount);
        snapshot.setRecoveryTasksCount(recoveryCount);
        snapshot.setDoneTasksCount(doneCount);
        snapshot.setHistoricalFpy(Math.round(historicalFpy * 10000.0) / 10000.0);
        snapshot.setHistoricalDpmo(terminalTotal > 0
                ? SixSigmaAuditService.calculateDpmo(failedCount, terminalTotal)
                : 0.0);
        snapshot.setNotes(notes != null && !notes.isBlank()
                ? notes
                : "Archived pre-redesign legacy failed/Recovery task tail before " + cutoff);
        snapshot.setArchivedAt(now);
        FactoryBaselineSnapshotEntity saved = snapshotRepository.save(snapshot);

        log.info("[BASELINE-ARCHIVE] cohort={} project={} newlyArchived={} totalInCohort={} failed={} recovery={}",
                cohort, projectId, toArchive.size(), cohortTasks.size(), failedCount, recoveryCount);

        return new ArchivalResult(
                cohort,
                projectId,
                toArchive.size(),
                cohortTasks.size(),
                failedCount,
                recoveryCount,
                doneCount,
                snapshot.getHistoricalFpy(),
                saved.getId(),
                now
        );
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getBaselineSummary(UUID projectId) {
        List<FactoryBaselineSnapshotEntity> snapshots = projectId != null
                ? snapshotRepository.findByProjectIdOrderByArchivedAtDesc(projectId)
                : snapshotRepository.findAllByOrderByArchivedAtDesc();

        List<TaskEntity> scopedTasks = projectId != null
                ? taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId)
                : taskRepository.findAll();

        long archivedCount = scopedTasks.stream().filter(TaskEntity::isBaselineArchived).count();
        long archivedFailed = scopedTasks.stream()
                .filter(TaskEntity::isBaselineArchived)
                .filter(t -> t.getStatus() == TaskStatus.failed)
                .count();
        long archivedRecovery = scopedTasks.stream()
                .filter(TaskEntity::isBaselineArchived)
                .filter(TaskEntity::isRecoveryTaskName)
                .count();
        long activeLiveCount = scopedTasks.size() - archivedCount;

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("cohortName", FactoryBaselineSnapshotEntity.COHORT_PRE_REDESIGN);
        summary.put("projectId", projectId);
        summary.put("archivedTasksCount", archivedCount);
        summary.put("archivedFailedCount", archivedFailed);
        summary.put("archivedRecoveryCount", archivedRecovery);
        summary.put("livePostRedesignTasksCount", activeLiveCount);
        summary.put("snapshots", snapshots);
        return summary;
    }
}
