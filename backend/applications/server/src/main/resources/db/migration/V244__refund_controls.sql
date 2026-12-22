ALTER TABLE enrollment.hours_cancellation
 ADD COLUMN curriculum_id uuid,
 ADD COLUMN calculated_amount numeric(18,2),
 ADD COLUMN adjustment numeric(18,2) GENERATED ALWAYS AS (amount-calculated_amount) STORED,
 ADD COLUMN approval_id uuid,
 ADD COLUMN requested_by uuid,
 ADD COLUMN approved_by uuid,
 ADD CHECK (calculated_amount IS NULL OR amount=calculated_amount OR
 (approval_id IS NOT NULL AND requested_by IS NOT NULL AND approved_by IS NOT NULL AND requested_by<>approved_by AND nullif(trim(reason),'') IS NOT NULL));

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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''REFUND_OVERRIDE'',''RECEIPT_REVERSAL_APPROVE''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;

CREATE TABLE funds.reversal_application (
 tenant_id uuid NOT NULL,
 receipt_id uuid PRIMARY KEY REFERENCES funds.receipt(id),
 request_id uuid NOT NULL,
 requester uuid NOT NULL,
 reason varchar(500) NOT NULL CHECK (trim(reason)<>''),
 proof varchar(200) NOT NULL CHECK (trim(proof)<>''),
 created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 UNIQUE (tenant_id,request_id)
);
ALTER TABLE funds.reversal_application ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.reversal_application FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.reversal_application
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.reversal_application TO ts_app;

ALTER TABLE funds.receipt ADD COLUMN replaces_receipt_id uuid UNIQUE REFERENCES funds.receipt(id);

-- 原单留存供追溯，实收、结账和收款凭据不再将整笔冲正的原单计入。
CREATE VIEW funds.unreversed_receipt WITH (security_invoker=true) AS
 SELECT r.* FROM funds.receipt r
 WHERE NOT EXISTS (SELECT 1 FROM funds.receipt_reversal x
                   WHERE x.tenant_id=r.tenant_id AND x.receipt_id=r.id);
GRANT SELECT ON funds.unreversed_receipt TO ts_app;
