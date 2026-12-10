-- A07-01 员工目录批量归属：只维护所选员工的校区/部门，不改变启停、账号、教师或人事正文。
--
-- 设计取舍：
-- 1. 请求身份按租户+操作账号+requestId 唯一；学校、显式字段、目标值和所选员工及确认版本生成指纹，
--    换参数重放直接拒绝，不能借旧请求号改另一批员工或另一目标。
-- 2. 第一次请求的员工顺序和各自确认版本持久化；重放返回已成功项，只续办未成功项。
-- 3. 成功项与员工写入、成功审计同事务提交；回滚时成功记录一起回滚。
-- 4. 两张表都启用并强制 RLS；应用只追加请求和成功结果，不更新/删除历史。
-- 5. 目标校区、部门用带 kind 的复合外键绑定同租户/同校节点；部门停用保护仍由应用在机构锁内复检。

CREATE TABLE organization.employee_assignment_batch_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  campus_selected boolean NOT NULL,
  campus_id uuid,
  campus_kind varchar(20) NOT NULL DEFAULT 'CAMPUS' CHECK (campus_kind = 'CAMPUS'),
  department_selected boolean NOT NULL,
  department_id uuid,
  department_kind varchar(20) NOT NULL DEFAULT 'DEPARTMENT'
    CHECK (department_kind = 'DEPARTMENT'),
  employee_ids uuid[] NOT NULL,
  expected_versions bigint[] NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  CHECK (cardinality(employee_ids) BETWEEN 1 AND 100),
  CHECK (cardinality(expected_versions) = cardinality(employee_ids)),
  CHECK (campus_selected OR department_selected),
  CHECK (campus_selected OR campus_id IS NULL),
  CHECK (department_selected OR department_id IS NULL),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id),
  FOREIGN KEY (tenant_id, campus_id, school_id, campus_kind)
    REFERENCES organization.unit(tenant_id, id, school_id, kind),
  FOREIGN KEY (tenant_id, department_id, school_id, department_kind)
    REFERENCES organization.unit(tenant_id, id, school_id, kind)
);

CREATE TABLE organization.employee_assignment_batch_item (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  employee_id uuid NOT NULL,
  school_id uuid NOT NULL,
  version bigint NOT NULL CHECK (version >= 0),
  campus_id uuid,
  campus_kind varchar(20) NOT NULL DEFAULT 'CAMPUS' CHECK (campus_kind = 'CAMPUS'),
  department_id uuid,
  department_kind varchar(20) NOT NULL DEFAULT 'DEPARTMENT'
    CHECK (department_kind = 'DEPARTMENT'),
  completed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id, employee_id),
  FOREIGN KEY (tenant_id, actor_id, request_id)
    REFERENCES organization.employee_assignment_batch_request(tenant_id, actor_id, request_id),
  -- 成功项只能指向同租户、同校的员工；历史结果不能跨校冒用。
  FOREIGN KEY (tenant_id, school_id, employee_id)
    REFERENCES organization.employee(tenant_id, school_id, id),
  FOREIGN KEY (tenant_id, campus_id, school_id, campus_kind)
    REFERENCES organization.unit(tenant_id, id, school_id, kind),
  FOREIGN KEY (tenant_id, department_id, school_id, department_kind)
    REFERENCES organization.unit(tenant_id, id, school_id, kind)
);

ALTER TABLE organization.employee_assignment_batch_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.employee_assignment_batch_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.employee_assignment_batch_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE organization.employee_assignment_batch_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.employee_assignment_batch_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.employee_assignment_batch_item
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT ON organization.employee_assignment_batch_request TO ts_app;
GRANT SELECT, INSERT ON organization.employee_assignment_batch_item TO ts_app;

-- 失败审计动作：保留既有全部取值，只追加员工批量归属。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='operation_failure_action_check' AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format('ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check
      CHECK ((%s) OR action IN (''ORGANIZATION_EMPLOYEE_BATCH_ASSIGN''))', previous);
END $$;
