-- The V2 index filtered on states that do not exist ('AWAITING_APPROVAL', 'EXECUTING'), so the reaper never used it.
DROP INDEX IF EXISTS idx_rem_actions_pending;
CREATE INDEX IF NOT EXISTS idx_rem_actions_pending ON remediation_actions(state, updated_at)
    WHERE state IN ('PROPOSED', 'DISPATCHED');

CREATE INDEX IF NOT EXISTS idx_findings_service ON findings (service);
