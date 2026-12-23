-- 执行登记只锁定付款任务，确认结果后才结算。
ALTER TABLE funds.cash_refund DROP CONSTRAINT cash_refund_phase_check,
 ADD COLUMN executor_id uuid,
 ADD CONSTRAINT cash_refund_phase_check CHECK (
   phase IN ('LEGACY','PENDING','READY','UNKNOWN','FAILED')
   OR (phase='EXECUTING' AND executor_id IS NOT NULL));
CREATE INDEX refund_result_by_payment ON funds.refund_result_event(tenant_id,refund_id,created_at DESC,id DESC);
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''REFUND_EXECUTE'',''REFUND_CANCEL''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
