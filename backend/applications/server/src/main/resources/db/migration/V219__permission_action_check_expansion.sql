-- fcc9f3c 在 PermissionCatalog 与 StartingRoleTemplates 新增了 5 个结算/审计动作，
-- 但漏了 identity.role_action 与 identity.account_permission 的动作 CHECK 扩容，
-- 导致建校铺开角色权限、给账号授予这些动作时都会被约束拒绝。
-- 这里只对旧表达式做并集，不改动已有动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid,c.conname) IN (
      ('identity.role_action'::regclass,'role_action_action_check'),
      ('identity.account_permission'::regclass,'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''AUDIT_READ'',''SERVICE_FEE_REVIEW'',''EXTRA_CONSUMPTION_MAINTAIN'',''DIFFERENCE_REVIEW'',''FINANCE_REPORT_READ''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
