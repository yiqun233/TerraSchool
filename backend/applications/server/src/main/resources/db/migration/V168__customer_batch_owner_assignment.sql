CREATE TABLE admissions.customer_assignment_batch_request (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  owner_account_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  assigned_count integer NOT NULL CHECK (assigned_count BETWEEN 1 AND 100),
  reason varchar(300) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,actor_id,request_id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,owner_account_id) REFERENCES identity.account(tenant_id,id)
);
ALTER TABLE admissions.customer_assignment_batch_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.customer_assignment_batch_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.customer_assignment_batch_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON admissions.customer_assignment_batch_request TO ts_app;

DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid,c.conname) IN (
      ('audit.customer_event'::regclass,'customer_event_action_check'),
      ('audit.customer_event'::regclass,'customer_event_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    IF rule.conname='customer_event_action_check' THEN
      EXECUTE format(
        'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action=''BATCH_OWNER_ASSIGNED'')',
        rule.target,rule.conname,rule.expression);
    ELSE
      EXECUTE format(
        'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR (action=''BATCH_OWNER_ASSIGNED'' AND customer_id IS NOT NULL AND request_id IS NOT NULL))',
        rule.target,rule.conname,rule.expression);
    END IF;
  END LOOP;
END $$;
