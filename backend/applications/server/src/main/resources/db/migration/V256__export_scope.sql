-- 不从读取权限推导导出权限。存量学员文件无原始范围，须重新生成。
ALTER TABLE infra.export_task ADD COLUMN snapshot_student_ids text;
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''ENROLLMENT_EXPORT'',''RECEIPTS_EXPORT'',''LESSONS_EXPORT'',''STUDENT_CLEAR_EXPORT''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
