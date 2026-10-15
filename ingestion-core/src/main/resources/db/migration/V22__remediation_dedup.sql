UPDATE remediation_actions a
   SET state = 'SUPERSEDED', updated_at = now()
 WHERE a.state IN ('PROPOSED', 'AUTO_APPROVED', 'APPROVED', 'DISPATCHED')
   AND EXISTS (
        SELECT 1 FROM remediation_actions b
         WHERE b.incident_id = a.incident_id AND b.target = a.target AND b.action_type = a.action_type
           AND b.state IN ('PROPOSED', 'AUTO_APPROVED', 'APPROVED', 'DISPATCHED')
           AND (b.created_at > a.created_at OR (b.created_at = a.created_at AND b.id > a.id)));

DROP INDEX IF EXISTS ux_rem_actions_dedup;
CREATE UNIQUE INDEX ux_rem_actions_dedup ON remediation_actions (incident_id, target, action_type)
    WHERE state IN ('PROPOSED', 'AUTO_APPROVED', 'APPROVED', 'DISPATCHED');
