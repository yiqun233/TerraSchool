CREATE TABLE admissions.customer_source_reassignment_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  source_category_id uuid NOT NULL,
  target_category_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  reassigned_customer_count bigint NOT NULL CHECK (reassigned_customer_count>=0),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id),
  FOREIGN KEY (tenant_id, source_category_id) REFERENCES admissions.source_category(tenant_id, id),
  FOREIGN KEY (tenant_id, target_category_id) REFERENCES admissions.source_category(tenant_id, id),
  CHECK (source_category_id<>target_category_id)
);
ALTER TABLE admissions.customer_source_reassignment_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.customer_source_reassignment_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.customer_source_reassignment_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT ON admissions.customer_source_reassignment_request TO ts_app;
GRANT UPDATE (source_category_id, version) ON admissions.customer TO ts_app;

DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin,conrelid) INTO STRICT previous FROM pg_constraint
    WHERE conname='customer_event_action_check' AND conrelid='audit.customer_event'::regclass;
  ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_action_check;
  EXECUTE format('ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_action_check
    CHECK ((%s) OR action=''SOURCE_REASSIGNED'')',previous);

  SELECT pg_get_expr(conbin,conrelid) INTO STRICT previous FROM pg_constraint
    WHERE conname='customer_event_check' AND conrelid='audit.customer_event'::regclass;
  ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_check;
  EXECUTE format('ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_check
    CHECK ((%s) OR (action=''SOURCE_REASSIGNED'' AND customer_id IS NOT NULL AND request_id IS NOT NULL))',previous);
END $$;
