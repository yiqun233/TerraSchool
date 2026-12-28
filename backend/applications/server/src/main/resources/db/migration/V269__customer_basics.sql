CREATE TABLE admissions.customer_basics_request (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,actor_id,request_id),
  FOREIGN KEY (tenant_id,actor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,customer_id) REFERENCES admissions.customer(tenant_id,id)
);
ALTER TABLE admissions.customer_basics_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.customer_basics_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.customer_basics_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON admissions.customer_basics_request TO ts_app;
GRANT UPDATE(name,phone,normalized_phone,version) ON admissions.customer TO ts_app;

DO $$
DECLARE constraint_row record;
BEGIN
  FOR constraint_row IN
    SELECT conname,pg_get_expr(conbin,conrelid) AS expression
    FROM pg_constraint
    WHERE conrelid='audit.customer_event'::regclass
      AND conname IN ('customer_event_action_check','customer_event_check')
  LOOP
    EXECUTE format('ALTER TABLE audit.customer_event DROP CONSTRAINT %I',constraint_row.conname);
    IF constraint_row.conname='customer_event_action_check' THEN
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR action=''BASICS_UPDATED'')',
        constraint_row.conname,constraint_row.expression);
    ELSE
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR (action=''BASICS_UPDATED'' AND customer_id IS NOT NULL AND request_id IS NOT NULL))',
        constraint_row.conname,constraint_row.expression);
    END IF;
  END LOOP;
END $$;
