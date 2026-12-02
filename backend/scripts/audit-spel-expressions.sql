-- Issue #417: audit stored workflow transition expressions before enforcing the runtime sandbox.
--
-- Run against a read replica or a restored dump. Every returned row is an expression that the
-- runtime will reject with VALIDATION_FAILED (legacy_invalid). Repair or whitelist it before the
-- release, then re-run until the result set is empty.
--
-- Usage:
--   psql "$DATABASE_URL" -f backend/scripts/audit-spel-expressions.sql
SELECT tenant_id,
       id,
       from_node_id,
       to_node_id,
       condition_expression
FROM workflow_transitions
WHERE condition_expression IS NOT NULL
  AND (
      length(condition_expression) > 2000
      OR condition_expression LIKE '%T(%'
      OR condition_expression LIKE '%new %'
      OR condition_expression LIKE '%.class%'
      OR condition_expression LIKE '%getClass%'
      OR condition_expression LIKE '%System%'
      OR condition_expression LIKE '%Runtime%'
      OR condition_expression LIKE '%ProcessBuilder%'
      OR condition_expression LIKE '%ClassLoader%'
      OR condition_expression LIKE '%exec%'
      OR condition_expression LIKE '%reflect%'
  )
ORDER BY tenant_id, id;
