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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''SERVICE_FEE_BUSINESS_CONFIRM'',''SERVICE_FEE_FINANCE_APPROVE'',''SERVICE_FEE_FINANCE_SUPERVISE''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
ALTER TABLE approval.request_stage ADD COLUMN required_action text
 CHECK (required_action IN ('SERVICE_FEE_BUSINESS_CONFIRM','SERVICE_FEE_FINANCE_APPROVE','SERVICE_FEE_FINANCE_SUPERVISE','SERVICE_FEE_REVIEW'));
ALTER TABLE funds.cash_refund ADD COLUMN confirmed_at timestamptz;
-- 历史单据不推断实付或确认时间。
