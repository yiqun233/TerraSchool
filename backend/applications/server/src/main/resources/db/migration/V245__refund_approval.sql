-- 账务仍为 PREPARED，待批、失败及待核实都占用原冻结。
ALTER TABLE funds.cash_refund
 ADD COLUMN approval_id uuid,
 ADD COLUMN applicant uuid,
 ADD COLUMN payee varchar(100),
 ADD COLUMN channel varchar(32),
 ADD COLUMN phase varchar(16) NOT NULL DEFAULT 'LEGACY' CHECK(phase IN ('LEGACY','PENDING','READY','UNKNOWN','FAILED')),
 ADD UNIQUE(tenant_id,approval_id,source_receipt_id);
CREATE TABLE funds.refund_result_event (
 id uuid PRIMARY KEY DEFAULT uuidv7(), tenant_id uuid NOT NULL, refund_id uuid NOT NULL,
 actor_id uuid NOT NULL, result varchar(20) NOT NULL, evidence varchar(100) NOT NULL,
 created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 FOREIGN KEY(tenant_id,refund_id) REFERENCES funds.cash_refund(tenant_id,id)
);
ALTER TABLE funds.refund_result_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.refund_result_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.refund_result_event USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.refund_result_event TO ts_app;
ALTER TABLE approval.policy ADD COLUMN refund_hours_limit numeric(10,2) CHECK(refund_hours_limit>0),
 ADD COLUMN refund_daily_amount numeric(14,2) CHECK(refund_daily_amount>0),
 ADD COLUMN refund_daily_hours numeric(10,2) CHECK(refund_daily_hours>0);
ALTER TABLE enrollment.hours_cancellation ADD COLUMN exempt boolean NOT NULL DEFAULT false;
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''REFUND_RECONCILE'',''REFUND_COMBINED_PAY''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;


DROP INDEX approval.approval_request_pending;
CREATE UNIQUE INDEX approval_request_pending ON approval.request(enrollment_id,action) WHERE status='PENDING' AND action<>'CASH_REFUND';
