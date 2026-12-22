-- Pass 3 (Stage 1): Move .eneik/records/* out of client repositories into the Factory DB.
-- Eliminates the structural conflict between FileScopeEnforcer (Raz D006) and gate/carrier records,
-- and provides an independent factory-owned store for deterministic Popper verification evidence.

CREATE TABLE IF NOT EXISTS factory_records (
    id UUID PRIMARY KEY,
    project_id UUID,
    task_id UUID,
    session_id UUID,
    record_type VARCHAR(64) NOT NULL,
    logical_path TEXT NOT NULL,
    content_type VARCHAR(64) NOT NULL DEFAULT 'application/json',
    payload_json JSON,
    text_content TEXT,
    byte_size BIGINT NOT NULL DEFAULT 0,
    sha256 VARCHAR(64),
    commit_sha VARCHAR(64),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_factory_records_task_id
    ON factory_records (task_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_factory_records_task_type
    ON factory_records (task_id, record_type, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_factory_records_project_type
    ON factory_records (project_id, record_type, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_factory_records_logical_path
    ON factory_records (task_id, logical_path);
