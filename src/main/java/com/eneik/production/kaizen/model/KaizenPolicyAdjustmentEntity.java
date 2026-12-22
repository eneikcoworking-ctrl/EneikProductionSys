package com.eneik.production.kaizen.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/**
 * Pass 4 (Real PDCA Kaizen): measurable, persisted, and reversible rule/gate/queue adjustment
 * applied by {@link com.eneik.production.kaizen.service.KaizenService} in response to a classified
 * defect (D001..D015).
 *
 * <p>Replaces no-op {@code log.info} steps: an adjustment enters {@code ACTIVE} upon DO, requires
 * real post-apply task outcomes to pass CHECK, and transitions to {@code STANDARDIZED} (kept) or
 * {@code REVERTED} (rolled back to {@code previousValue}).
 */
@Entity
@Table(name = "kaizen_policy_adjustments")
public class KaizenPolicyAdjustmentEntity {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_STANDARDIZED = "STANDARDIZED";
    public static final String STATUS_REVERTED = "REVERTED";

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @Column(name = "proposal_id", nullable = false, length = 255)
    private String proposalId;

    @Column(name = "project_id")
    private UUID projectId;

    @Column(name = "defect_code", nullable = false, length = 16)
    private String defectCode;

    @Column(name = "rule_key", nullable = false, length = 128)
    private String ruleKey;

    @Column(name = "previous_value", length = 256)
    private String previousValue;

    @Column(name = "applied_value", nullable = false, length = 256)
    private String appliedValue;

    @Column(name = "baseline_metric")
    private Double baselineMetric;

    @Column(name = "post_metric")
    private Double postMetric;

    @Column(name = "tasks_observed_after_apply", nullable = false)
    private int tasksObservedAfterApply = 0;

    @Column(name = "required_confirmation_tasks", nullable = false)
    private int requiredConfirmationTasks = 3;

    @Column(name = "status", nullable = false, length = 32)
    private String status = STATUS_ACTIVE;

    @Column(name = "applied_at", nullable = false, updatable = false)
    private Instant appliedAt = Instant.now();

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    public KaizenPolicyAdjustmentEntity() {}

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public String getProposalId() { return proposalId; }
    public void setProposalId(String proposalId) { this.proposalId = proposalId; }

    public UUID getProjectId() { return projectId; }
    public void setProjectId(UUID projectId) { this.projectId = projectId; }

    public String getDefectCode() { return defectCode; }
    public void setDefectCode(String defectCode) { this.defectCode = defectCode; }

    public String getRuleKey() { return ruleKey; }
    public void setRuleKey(String ruleKey) { this.ruleKey = ruleKey; }

    public String getPreviousValue() { return previousValue; }
    public void setPreviousValue(String previousValue) { this.previousValue = previousValue; }

    public String getAppliedValue() { return appliedValue; }
    public void setAppliedValue(String appliedValue) { this.appliedValue = appliedValue; }

    public Double getBaselineMetric() { return baselineMetric; }
    public void setBaselineMetric(Double baselineMetric) { this.baselineMetric = baselineMetric; }

    public Double getPostMetric() { return postMetric; }
    public void setPostMetric(Double postMetric) { this.postMetric = postMetric; }

    public int getTasksObservedAfterApply() { return tasksObservedAfterApply; }
    public void setTasksObservedAfterApply(int tasksObservedAfterApply) { this.tasksObservedAfterApply = tasksObservedAfterApply; }

    public int getRequiredConfirmationTasks() { return requiredConfirmationTasks; }
    public void setRequiredConfirmationTasks(int requiredConfirmationTasks) { this.requiredConfirmationTasks = requiredConfirmationTasks; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Instant getAppliedAt() { return appliedAt; }
    public void setAppliedAt(Instant appliedAt) { this.appliedAt = appliedAt; }

    public Instant getResolvedAt() { return resolvedAt; }
    public void setResolvedAt(Instant resolvedAt) { this.resolvedAt = resolvedAt; }
}
