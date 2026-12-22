package com.eneik.production.models.persistence;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/**
 * Pass 4: Immutable historical baseline snapshot (e.g. {@code pre-redesign} spam tail archival).
 * Preserves the exact counts and historical metrics of archived legacy tasks so current Six Sigma,
 * SPC, and OperationalTruth instruments measure post-redesign reality cleanly without erasing history.
 */
@Entity
@Table(name = "factory_baseline_snapshots")
public class FactoryBaselineSnapshotEntity {

    public static final String COHORT_PRE_REDESIGN = "pre-redesign";

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @Column(name = "cohort_name", nullable = false, length = 64)
    private String cohortName = COHORT_PRE_REDESIGN;

    @Column(name = "project_id")
    private UUID projectId;

    @Column(name = "archived_tasks_count", nullable = false)
    private long archivedTasksCount;

    @Column(name = "failed_tasks_count", nullable = false)
    private long failedTasksCount;

    @Column(name = "recovery_tasks_count", nullable = false)
    private long recoveryTasksCount;

    @Column(name = "done_tasks_count", nullable = false)
    private long doneTasksCount;

    @Column(name = "historical_fpy")
    private Double historicalFpy;

    @Column(name = "historical_dpmo")
    private Double historicalDpmo;

    @Column(name = "notes", columnDefinition = "TEXT")
    private String notes;

    @Column(name = "archived_at", nullable = false, updatable = false)
    private Instant archivedAt = Instant.now();

    public FactoryBaselineSnapshotEntity() {}

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public String getCohortName() { return cohortName; }
    public void setCohortName(String cohortName) { this.cohortName = cohortName; }

    public UUID getProjectId() { return projectId; }
    public void setProjectId(UUID projectId) { this.projectId = projectId; }

    public long getArchivedTasksCount() { return archivedTasksCount; }
    public void setArchivedTasksCount(long archivedTasksCount) { this.archivedTasksCount = archivedTasksCount; }

    public long getFailedTasksCount() { return failedTasksCount; }
    public void setFailedTasksCount(long failedTasksCount) { this.failedTasksCount = failedTasksCount; }

    public long getRecoveryTasksCount() { return recoveryTasksCount; }
    public void setRecoveryTasksCount(long recoveryTasksCount) { this.recoveryTasksCount = recoveryTasksCount; }

    public long getDoneTasksCount() { return doneTasksCount; }
    public void setDoneTasksCount(long doneTasksCount) { this.doneTasksCount = doneTasksCount; }

    public Double getHistoricalFpy() { return historicalFpy; }
    public void setHistoricalFpy(Double historicalFpy) { this.historicalFpy = historicalFpy; }

    public Double getHistoricalDpmo() { return historicalDpmo; }
    public void setHistoricalDpmo(Double historicalDpmo) { this.historicalDpmo = historicalDpmo; }

    public String getNotes() { return notes; }
    public void setNotes(String notes) { this.notes = notes; }

    public Instant getArchivedAt() { return archivedAt; }
    public void setArchivedAt(Instant archivedAt) { this.archivedAt = archivedAt; }
}
