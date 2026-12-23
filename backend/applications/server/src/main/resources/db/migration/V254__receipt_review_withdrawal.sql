-- 经办人只认原始入账审计，缺失或冲突时不得猜测。
CREATE INDEX receipt_operator_lookup ON audit.funds_event(tenant_id,resource_id,school_id,actor_id)
 WHERE action='RECEIPT_CONFIRMED';
CREATE VIEW funds.receipt_operator WITH (security_invoker=true) AS
 SELECT tenant_id,school_id,resource_id AS receipt_id,min(actor_id::text)::uuid AS operator_id
 FROM audit.funds_event WHERE action='RECEIPT_CONFIRMED'
 GROUP BY tenant_id,school_id,resource_id HAVING count(DISTINCT actor_id)=1;
GRANT SELECT ON funds.receipt_operator TO ts_app;
ALTER TABLE funds.receipt_review ADD COLUMN withdrawn_at timestamptz;
ALTER TABLE funds.receipt_review_request DROP CONSTRAINT receipt_review_request_kind_check,
 ADD CONSTRAINT receipt_review_request_kind_check CHECK(kind IN ('RECEIPT_REVIEW_BATCH','RECEIPT_REVIEW_DATE','REVIEW_WITHDRAW'));
DO $$
DECLARE expr text;
BEGIN
 SELECT pg_get_expr(conbin,conrelid) INTO STRICT expr FROM pg_constraint
 WHERE conrelid='audit.funds_event'::regclass AND conname='funds_event_action_check';
 ALTER TABLE audit.funds_event DROP CONSTRAINT funds_event_action_check;
 EXECUTE format('ALTER TABLE audit.funds_event ADD CONSTRAINT funds_event_action_check CHECK ((%s) OR action=''RECEIPT_REVIEW_WITHDRAWN'')',expr);
END $$;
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''RECEIPT_REVIEW_WITHDRAW''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
