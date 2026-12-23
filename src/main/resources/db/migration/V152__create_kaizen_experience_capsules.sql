-- Pass 6.4 (ReasoningBank + GEPA): Contrastive Kaizen Experience Capsules on Pareto Front (FPY, Tokens/Merged).
-- ANSI SQL compatible with both H2 and PostgreSQL.

CREATE TABLE IF NOT EXISTS kaizen_experience_capsules (
    id UUID PRIMARY KEY,
    project_id UUID,
    source_task_id UUID,
    defect_code VARCHAR(16) NOT NULL,
    stack_tag VARCHAR(64) NOT NULL,
    anti_pattern_digest VARCHAR(512) NOT NULL,
    verified_fix_rule VARCHAR(512) NOT NULL,
    q_utility DOUBLE PRECISION NOT NULL DEFAULT 0.5,
    tokens_delta DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    causal_witness_count INT NOT NULL DEFAULT 1,
    tasks_observed_after_activation INT NOT NULL DEFAULT 0,
    required_confirmation_tasks INT NOT NULL DEFAULT 3,
    baseline_fpy DOUBLE PRECISION,
    baseline_tokens_per_merged DOUBLE PRECISION,
    post_fpy DOUBLE PRECISION,
    post_tokens_per_merged DOUBLE PRECISION,
    supersedes_id UUID,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    resolved_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX IF NOT EXISTS idx_kaizen_capsules_lookup
    ON kaizen_experience_capsules (stack_tag, defect_code, status, q_utility DESC);

CREATE INDEX IF NOT EXISTS idx_kaizen_capsules_project_status
    ON kaizen_experience_capsules (project_id, status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_kaizen_capsules_source_task
    ON kaizen_experience_capsules (source_task_id);
