ALTER TABLE projects ADD COLUMN IF NOT EXISTS owner_username VARCHAR(100);
CREATE INDEX IF NOT EXISTS idx_projects_owner ON projects(owner_username);
