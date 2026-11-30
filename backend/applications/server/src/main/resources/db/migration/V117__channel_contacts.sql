ALTER TABLE admissions.channel
  ADD COLUMN contact_name varchar(50),
  ADD COLUMN contact_method varchar(50);

-- 使用升级时已有的动作约束，避免漏掉历史审计或权限动作。
DO $$
DECLARE
  rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression,
           CASE WHEN c.conrelid='audit.channel_event'::regclass THEN 'CONTACT_VIEWED'
                WHEN c.conrelid='audit.operation_failure'::regclass THEN 'CHANNEL_CONTACT_VIEW'
                ELSE 'CHANNEL_CONTACT_READ' END AS added_action
    FROM pg_constraint c
    WHERE (c.conrelid,c.conname) IN (
      ('identity.role_action'::regclass,'role_action_action_check'),
      ('identity.account_permission'::regclass,'account_permission_action_check'),
      ('audit.channel_event'::regclass,'channel_event_action_check'),
      ('audit.operation_failure'::regclass,'operation_failure_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action=%L)',
        rule.target,rule.conname,rule.expression,rule.added_action);
  END LOOP;
END $$;
