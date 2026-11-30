CREATE TABLE admissions.customer_conversion_policy (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  inherit_owner boolean NOT NULL DEFAULT false,
  version bigint NOT NULL CHECK (version>0),
  PRIMARY KEY(tenant_id,school_id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);
ALTER TABLE admissions.customer_conversion_policy ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.customer_conversion_policy FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.customer_conversion_policy
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON admissions.customer_conversion_policy TO ts_app;
ALTER TABLE archive.student_owner_assignment ALTER COLUMN to_account_id DROP NOT NULL;

DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin,conrelid) INTO STRICT previous FROM pg_constraint
    WHERE conname='customer_event_action_check' AND conrelid='audit.customer_event'::regclass;
  ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_action_check;
  EXECUTE format('ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_action_check
    CHECK ((%s) OR action=''CONVERSION_POLICY_UPDATED'')',previous);

  SELECT pg_get_expr(conbin,conrelid) INTO STRICT previous FROM pg_constraint
    WHERE conname='customer_event_check' AND conrelid='audit.customer_event'::regclass;
  ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_check;
  EXECUTE format('ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_check
    CHECK ((%s) OR (action=''CONVERSION_POLICY_UPDATED'' AND request_id IS NOT NULL))',previous);

  SELECT pg_get_expr(conbin,conrelid) INTO STRICT previous FROM pg_constraint
    WHERE conname='operation_failure_action_check' AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format('ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check
    CHECK ((%s) OR action=''CUSTOMER_CONVERSION_POLICY_UPDATE'')',previous);
END $$;
