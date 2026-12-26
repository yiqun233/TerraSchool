DO $$
DECLARE
  rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,
      c.conname,
      pg_get_expr(c.conbin, c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid, c.conname) IN (
      ('identity.role_action'::regclass, 'role_action_action_check'),
      ('identity.account_permission'::regclass, 'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rule.target, rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''APPROVAL_CONFIG_PUBLISH'',''APPROVAL_AUDIT_EXPORT''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
ALTER TABLE approval.policy_revision
 DROP CONSTRAINT policy_revision_status_check,
 ADD CONSTRAINT policy_revision_status_check CHECK(status IN ('PENDING','REVIEWED','PUBLISHED','REJECTED')),
 ADD COLUMN returned_by uuid,ADD COLUMN returned_at timestamptz,ADD COLUMN return_note text,ADD COLUMN publisher uuid,
 ADD COLUMN published_at timestamptz;
GRANT UPDATE(publisher,published_at,returned_by,returned_at,return_note) ON approval.policy_revision TO ts_app;
DROP INDEX approval.policy_one_pending;
CREATE UNIQUE INDEX policy_one_pending ON approval.policy_revision(tenant_id,school_id,action) WHERE status IN ('PENDING','REVIEWED');
