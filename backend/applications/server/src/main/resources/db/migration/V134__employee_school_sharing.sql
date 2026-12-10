-- A09-01：共享关系与员工归属分离；共享不触碰 identity 权限或账号学校范围。
ALTER TABLE organization.employee
  ADD CONSTRAINT employee_tenant_id_unique UNIQUE (tenant_id, id);

-- 负责人关联可以指向已共享到本校的员工；归属学校仍保存在 employee.school_id。
ALTER TABLE organization.unit DROP CONSTRAINT unit_campus_manager_employee;
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_campus_manager_employee
  FOREIGN KEY (tenant_id, manager_employee_id)
  REFERENCES organization.employee(tenant_id, id);
ALTER TABLE organization.unit DROP CONSTRAINT unit_department_leader_fk;
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_department_leader_fk
  FOREIGN KEY (tenant_id, leader_employee_id)
  REFERENCES organization.employee(tenant_id, id);

CREATE TABLE organization.employee_school_share (
  tenant_id uuid NOT NULL,
  owner_school_id uuid NOT NULL,
  employee_id uuid NOT NULL,
  target_school_id uuid NOT NULL,
  target_school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (target_school_kind = 'SCHOOL'),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, employee_id, target_school_id),
  CHECK (owner_school_id <> target_school_id),
  FOREIGN KEY (tenant_id, owner_school_id, employee_id)
    REFERENCES organization.employee(tenant_id, school_id, id),
  FOREIGN KEY (tenant_id, target_school_id, target_school_kind)
    REFERENCES organization.unit(tenant_id, id, kind),
  FOREIGN KEY (tenant_id, created_by) REFERENCES identity.account(tenant_id, id)
);
CREATE INDEX employee_school_share_target
  ON organization.employee_school_share(tenant_id, target_school_id, employee_id);

CREATE TABLE organization.employee_share_batch_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  source_school_id uuid NOT NULL,
  target_school_id uuid NOT NULL,
  operation varchar(10) NOT NULL CHECK (operation IN ('SHARE','REVOKE')),
  employee_ids uuid[] NOT NULL,
  expected_versions bigint[] NOT NULL,
  fingerprint varchar(64) NOT NULL,
  result_json jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  CHECK (cardinality(employee_ids) BETWEEN 1 AND 100),
  CHECK (cardinality(expected_versions) = cardinality(employee_ids)),
  FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id),
  FOREIGN KEY (tenant_id, source_school_id) REFERENCES organization.unit(tenant_id, id),
  FOREIGN KEY (tenant_id, target_school_id) REFERENCES organization.unit(tenant_id, id)
);

ALTER TABLE organization.employee_school_share ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.employee_school_share FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.employee_school_share
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT, DELETE ON organization.employee_school_share TO ts_app;

ALTER TABLE organization.employee_share_batch_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.employee_share_batch_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.employee_share_batch_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON organization.employee_share_batch_request TO ts_app;

DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='operation_failure_action_check' AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format(
    'ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check CHECK ((%s) OR action = ''ORGANIZATION_EMPLOYEE_SHARE'')',
    previous);
END $$;
