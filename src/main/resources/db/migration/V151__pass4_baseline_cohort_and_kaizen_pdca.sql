-- Pass 4: Honest Six Sigma, Physical KPIs + SPC Line Stop, Real PDCA Kaizen (D001..D015),
-- and Pre-Redesign Baseline Archival (ANSI SQL compatible with both H2 and PostgreSQL).

-- 1. Baseline cohort archival columns on tasks (preserves full history while isolating post-redesign metrics)
ALTER TABLE tasks ADD COLUMN IF NOT EXISTS baseline_cohort VARCHAR(64);
ALTER TABLE tasks ADD COLUMN IF NOT EXISTS archived_at TIMESTAMP WITH TIME ZONE;

CREATE INDEX IF NOT EXISTS idx_tasks_baseline_cohort
    ON tasks (project_id, baseline_cohort);

-- 2. Structured D001..D015 philosophy defect code on defect_journal
ALTER TABLE defect_journal ADD COLUMN IF NOT EXISTS defect_code VARCHAR(16);

CREATE INDEX IF NOT EXISTS idx_defect_journal_defect_code
    ON defect_journal (project_id, defect_code, created_at DESC);

-- 3. Measurable, reversible PDCA rule/gate adjustments applied by KaizenService
CREATE TABLE IF NOT EXISTS kaizen_policy_adjustments (
    id UUID PRIMARY KEY,
    proposal_id VARCHAR(255) NOT NULL,
    project_id UUID,
    defect_code VARCHAR(16) NOT NULL,
    rule_key VARCHAR(128) NOT NULL,
    previous_value VARCHAR(256),
    applied_value VARCHAR(256) NOT NULL,
    baseline_metric DOUBLE PRECISION,
    post_metric DOUBLE PRECISION,
    tasks_observed_after_apply INT NOT NULL DEFAULT 0,
    required_confirmation_tasks INT NOT NULL DEFAULT 3,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    applied_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    resolved_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX IF NOT EXISTS idx_kaizen_policy_adj_proposal
    ON kaizen_policy_adjustments (proposal_id);

CREATE INDEX IF NOT EXISTS idx_kaizen_policy_adj_active
    ON kaizen_policy_adjustments (project_id, rule_key, status);

-- 4. Immutable historical baseline snapshots (e.g. pre-redesign spam tail archive)
CREATE TABLE IF NOT EXISTS factory_baseline_snapshots (
    id UUID PRIMARY KEY,
    cohort_name VARCHAR(64) NOT NULL,
    project_id UUID,
    archived_tasks_count BIGINT NOT NULL DEFAULT 0,
    failed_tasks_count BIGINT NOT NULL DEFAULT 0,
    recovery_tasks_count BIGINT NOT NULL DEFAULT 0,
    done_tasks_count BIGINT NOT NULL DEFAULT 0,
    historical_fpy DOUBLE PRECISION,
    historical_dpmo DOUBLE PRECISION,
    notes TEXT,
    archived_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_factory_baseline_cohort
    ON factory_baseline_snapshots (cohort_name, project_id);

-- 5. Archive legacy pre-redesign failed/Recovery spam tail (created before 2026-12-22 redesign cutover)
-- Records remain intact in tasks for historical audit, tagged with baseline_cohort = 'pre-redesign'.
UPDATE tasks
SET baseline_cohort = 'pre-redesign',
    archived_at = CURRENT_TIMESTAMP
WHERE baseline_cohort IS NULL
  AND created_at < TIMESTAMP '2026-12-22 00:00:00'
  AND (
      status = 'failed'
      OR LOWER(COALESCE(title, '')) LIKE 'recovery:%'
      OR LOWER(COALESCE(description, '')) LIKE 'recovery:%'
  );
