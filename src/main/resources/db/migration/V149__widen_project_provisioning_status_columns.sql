-- Work Order #15 (Mechanism #17, D003/D002/D008):
-- 1. Widen projects.github_repository_status and projects.linear_project_status from VARCHAR(512)
--    to VARCHAR(4096) so external provisioning diagnostics (e.g., 901-char webhook warnings) never
--    overflow SQL 22001.
-- 2. Idempotently finish onboarding of eneik-factory-v2 (a5e92846-907c-4f8a-ae55-f7f85403e7ab)
--    strictly when repository_url IS NULL, without altering status='active' or other projects.

ALTER TABLE projects ALTER COLUMN github_repository_status VARCHAR(4096);
ALTER TABLE projects ALTER COLUMN linear_project_status VARCHAR(4096);

UPDATE projects
SET repository_url = 'https://github.com/eneikdru/eneik-factory-v2',
    repo_url = 'https://github.com/eneikdru/eneik-factory-v2',
    github_repository_id = '1476742914',
    github_repository_status = 'created_with_webhook_warning',
    factory_status = 'ready_with_warnings'
WHERE id = 'a5e92846-907c-4f8a-ae55-f7f85403e7ab'
  AND repository_url IS NULL;
