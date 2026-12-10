-- A07-01 批量启停：每人独立复核/事务，重放只续办未成功项。
-- 请求冻结所选员工、版本、目标状态和统一生效日期；成功项与员工变更原子持久化。

CREATE TABLE organization.employee_status_batch_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  target_active boolean NOT NULL,
  effective_date date NOT NULL,
  employee_ids uuid[] NOT NULL,
  expected_versions bigint[] NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  CHECK (cardinality(employee_ids) BETWEEN 1 AND 100),
  CHECK (cardinality(expected_versions) = cardinality(employee_ids)),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);

CREATE TABLE organization.employee_status_batch_item (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  employee_id uuid NOT NULL,
  school_id uuid NOT NULL,
  active boolean NOT NULL,
  version bigint NOT NULL CHECK (version >= 0),
  hire_date date,
  termination_date date,
  completed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id, employee_id),
  FOREIGN KEY (tenant_id, actor_id, request_id)
    REFERENCES organization.employee_status_batch_request(tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, school_id, employee_id)
    REFERENCES organization.employee(tenant_id, school_id, id),
  CHECK (hire_date IS NULL OR termination_date IS NULL OR termination_date >= hire_date)
);

ALTER TABLE organization.employee_status_batch_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.employee_status_batch_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.employee_status_batch_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE organization.employee_status_batch_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.employee_status_batch_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.employee_status_batch_item
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT ON organization.employee_status_batch_request TO ts_app;
GRANT SELECT, INSERT ON organization.employee_status_batch_item TO ts_app;

DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='operation_failure_action_check'
      AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format(
    'ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check '
    'CHECK ((%s) OR action IN (''ORGANIZATION_EMPLOYEE_BATCH_STATUS''))', previous);
END $$;
