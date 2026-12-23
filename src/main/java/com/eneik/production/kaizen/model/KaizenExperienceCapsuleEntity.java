package com.eneik.production.kaizen.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/**
 * Pass 6.4 (ReasoningBank + GEPA): Contrastive experience capsule persisted in H2/PostgreSQL.
 *
 * <p>A capsule is distilled deterministically (0 LLM tokens) ONLY when an Attempt #2 task
 * that previously suffered {@code judge_refuted} reaches a real {@code MERGED} PR.
 * Only top-2 capsules ({@code <= 180 tokens}) matching stack and defect class are injected into
 * new task prompts, and any capsule that fails to improve the Pareto front
 * {@code (FPY, Tokens/Merged)} over {@code >= 3} follow-up tasks is automatically {@code REVERTED}.
 */
@Entity
@Table(name = "kaizen_experience_capsules")
public class KaizenExperienceCapsuleEntity {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_PARETO_CONFIRMED = "PARETO_CONFIRMED";
    public static final String STATUS_REVERTED = "REVERTED";
    public static final String STATUS_SUPERSEDED = "SUPERSEDED";

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @Column(name = "project_id")
    private UUID projectId;

    @Column(name = "source_task_id")
    private UUID sourceTaskId;

    @Column(name = "defect_code", nullable = false, length = 16)
    private String defectCode;

    @Column(name = "stack_tag", nullable = false, length = 64)
    private String stackTag;

    @Column(name = "anti_pattern_digest", nullable = false, length = 512)
    private String antiPatternDigest;

    @Column(name = "verified_fix_rule", nullable = false, length = 512)
    private String verifiedFixRule;

    @Column(name = "q_utility", nullable = false)
    @JsonProperty("q_utility")
    private double utilityScore = 0.5;

    @Column(name = "tokens_delta", nullable = false)
    private double tokensDelta = 0.0;

    @Column(name = "causal_witness_count", nullable = false)
    private int causalWitnessCount = 1;

    @Column(name = "tasks_observed_after_activation", nullable = false)
    private int tasksObservedAfterActivation = 0;

    @Column(name = "required_confirmation_tasks", nullable = false)
    private int requiredConfirmationTasks = 3;

    @Column(name = "baseline_fpy")
    private Double baselineFpy;

    @Column(name = "baseline_tokens_per_merged")
    private Double baselineTokensPerMerged;

    @Column(name = "post_fpy")
    private Double postFpy;

    @Column(name = "post_tokens_per_merged")
    private Double postTokensPerMerged;

    @Column(name = "supersedes_id")
    private UUID supersedesId;

    @Column(name = "status", nullable = false, length = 32)
    private String status = STATUS_ACTIVE;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    public KaizenExperienceCapsuleEntity() {}

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public UUID getProjectId() { return projectId; }
    public void setProjectId(UUID projectId) { this.projectId = projectId; }

    public UUID getSourceTaskId() { return sourceTaskId; }
    public void setSourceTaskId(UUID sourceTaskId) { this.sourceTaskId = sourceTaskId; }

    public String getDefectCode() { return defectCode; }
    public void setDefectCode(String defectCode) { this.defectCode = defectCode; }

    public String getStackTag() { return stackTag; }
    public void setStackTag(String stackTag) { this.stackTag = stackTag; }

    public String getAntiPatternDigest() { return antiPatternDigest; }
    public void setAntiPatternDigest(String antiPatternDigest) { this.antiPatternDigest = antiPatternDigest; }

    public String getVerifiedFixRule() { return verifiedFixRule; }
    public void setVerifiedFixRule(String verifiedFixRule) { this.verifiedFixRule = verifiedFixRule; }

    public double getUtilityScore() { return utilityScore; }
    public void setUtilityScore(double utilityScore) { this.utilityScore = utilityScore; }

    public double getTokensDelta() { return tokensDelta; }
    public void setTokensDelta(double tokensDelta) { this.tokensDelta = tokensDelta; }

    public int getCausalWitnessCount() { return causalWitnessCount; }
    public void setCausalWitnessCount(int causalWitnessCount) { this.causalWitnessCount = causalWitnessCount; }

    public int getTasksObservedAfterActivation() { return tasksObservedAfterActivation; }
    public void setTasksObservedAfterActivation(int tasksObservedAfterActivation) {
        this.tasksObservedAfterActivation = tasksObservedAfterActivation;
    }

    public int getRequiredConfirmationTasks() { return requiredConfirmationTasks; }
    public void setRequiredConfirmationTasks(int requiredConfirmationTasks) {
        this.requiredConfirmationTasks = requiredConfirmationTasks;
    }

    public Double getBaselineFpy() { return baselineFpy; }
    public void setBaselineFpy(Double baselineFpy) { this.baselineFpy = baselineFpy; }

    public Double getBaselineTokensPerMerged() { return baselineTokensPerMerged; }
    public void setBaselineTokensPerMerged(Double baselineTokensPerMerged) {
        this.baselineTokensPerMerged = baselineTokensPerMerged;
    }

    public Double getPostFpy() { return postFpy; }
    public void setPostFpy(Double postFpy) { this.postFpy = postFpy; }

    public Double getPostTokensPerMerged() { return postTokensPerMerged; }
    public void setPostTokensPerMerged(Double postTokensPerMerged) {
        this.postTokensPerMerged = postTokensPerMerged;
    }

    public UUID getSupersedesId() { return supersedesId; }
    public void setSupersedesId(UUID supersedesId) { this.supersedesId = supersedesId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getResolvedAt() { return resolvedAt; }
    public void setResolvedAt(Instant resolvedAt) { this.resolvedAt = resolvedAt; }
}
