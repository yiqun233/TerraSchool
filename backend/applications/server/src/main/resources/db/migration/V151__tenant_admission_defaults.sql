ALTER TABLE enrollment.admission_policy
  ADD COLUMN inherit_tenant_default boolean NOT NULL DEFAULT false;

ALTER TABLE organization.unit
  ADD COLUMN block_consumed_service_fee_refund_override boolean NOT NULL DEFAULT false
    CHECK (kind = 'SCHOOL' OR NOT block_consumed_service_fee_refund_override);

UPDATE organization.unit
   SET block_consumed_service_fee_refund_override = true
 WHERE kind = 'SCHOOL';

CREATE TABLE enrollment.tenant_admission_policy (
  tenant_id uuid PRIMARY KEY REFERENCES identity.tenant(id),
  deposit_before_sign boolean NOT NULL,
  tuition_requires_signed boolean NOT NULL,
  receipt_requires_review boolean NOT NULL,
  block_consumed_service_fee_refund boolean NOT NULL,
  version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE enrollment.tenant_payment_gate (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  class_kind varchar(16) NOT NULL CHECK (class_kind IN ('GROUP','ONE_ON_ONE')),
  checkpoint varchar(12) NOT NULL CHECK (checkpoint IN ('HOLD','JOIN','START')),
  mode varchar(12) NOT NULL CHECK (mode IN ('PARTIAL','FULL','MINIMUM')),
  minimum numeric(14,2),
  PRIMARY KEY (tenant_id, class_kind, checkpoint),
  CHECK ((mode = 'MINIMUM' AND minimum IS NOT NULL AND minimum > 0)
      OR (mode <> 'MINIMUM' AND minimum IS NULL))
);

DO $$
DECLARE target text;
BEGIN
  FOREACH target IN ARRAY ARRAY['enrollment.tenant_admission_policy','enrollment.tenant_payment_gate'] LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', target);
    EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', target);
    EXECUTE format('CREATE POLICY tenant_scope ON %s USING (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid) WITH CHECK (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)', target);
  END LOOP;
END $$;

GRANT SELECT, INSERT, UPDATE ON enrollment.tenant_admission_policy TO ts_app;
GRANT SELECT, INSERT, DELETE ON enrollment.tenant_payment_gate TO ts_app;
GRANT UPDATE(block_consumed_service_fee_refund_override)
  ON organization.unit TO ts_app;

CREATE TABLE audit.tenant_admission_event (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  action varchar(50) NOT NULL,
  detail varchar(500) NOT NULL DEFAULT '',
  occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id)
);

ALTER TABLE audit.tenant_admission_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.tenant_admission_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON audit.tenant_admission_event
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON audit.tenant_admission_event TO ts_app;
