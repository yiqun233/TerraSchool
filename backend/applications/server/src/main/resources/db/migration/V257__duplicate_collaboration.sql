-- 需在来源学校和目标学校同时显式授权。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''CUSTOMER_DUPLICATE_COLLABORATE'',''CONTRACT_PRINT'',''CONTRACT_REPRINT'',''CONTRACT_BATCH_PRINT'',''EXPORT_DOWNLOAD'',''ATTACHMENT_DOWNLOAD'',''PERSONNEL_ATTACHMENT_DOWNLOAD''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
