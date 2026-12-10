-- A08-01 教师目录按同校所选教师批量增减授课资质。
-- 请求指纹冻结原始成员、版本、方向和课程；逐教师成功项与资质变更/审计同事务提交，重放只续办未成功项。

ALTER TABLE organization.teacher
  ADD CONSTRAINT teacher_tenant_school_id_key UNIQUE (tenant_id, school_id, id);

CREATE TABLE organization.teacher_course_batch_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  operation varchar(10) NOT NULL CHECK (operation IN ('ADD','REMOVE')),
  curriculum_ids uuid[] NOT NULL,
  teacher_ids uuid[] NOT NULL,
  expected_versions bigint[] NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  CHECK (cardinality(curriculum_ids) BETWEEN 1 AND 100),
  CHECK (cardinality(teacher_ids) BETWEEN 1 AND 100),
  CHECK (cardinality(expected_versions) = cardinality(teacher_ids)),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);

CREATE TABLE organization.teacher_course_batch_item (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  school_id uuid NOT NULL,
  version bigint NOT NULL CHECK (version >= 0),
  curriculum_ids uuid[] NOT NULL,
  completed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id, teacher_id),
  FOREIGN KEY (tenant_id, actor_id, request_id)
    REFERENCES organization.teacher_course_batch_request(tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, school_id, teacher_id)
    REFERENCES organization.teacher(tenant_id, school_id, id)
);

ALTER TABLE organization.teacher_course_batch_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.teacher_course_batch_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.teacher_course_batch_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON organization.teacher_course_batch_request TO ts_app;

ALTER TABLE organization.teacher_course_batch_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.teacher_course_batch_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.teacher_course_batch_item
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON organization.teacher_course_batch_item TO ts_app;

DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='operation_failure_action_check' AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format('ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check
      CHECK ((%s) OR action IN (''ORGANIZATION_TEACHER_COURSE_BATCH''))', previous);
END $$;
