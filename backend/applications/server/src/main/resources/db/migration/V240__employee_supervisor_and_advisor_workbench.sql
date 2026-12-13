-- EX27-01 / I01-01：员工直属主管、学习顾问工作台与下属团队数据范围。

-- 一、员工直属主管：自引用外键要求主管与下属同一归属学校；跨校共享员工以归属学校为准，共享校不单独设主管。
ALTER TABLE organization.employee ADD COLUMN manager_id uuid;
ALTER TABLE organization.employee ADD CONSTRAINT employee_manager_not_self
  CHECK (manager_id IS NULL OR manager_id<>id);
-- 同校外键需要 (tenant_id,school_id,id) 的唯一索引作为引用目标；employee 原有唯一键只有 (tenant_id,id)。
CREATE UNIQUE INDEX employee_tenant_school_id_unique
  ON organization.employee(tenant_id,school_id,id);
ALTER TABLE organization.employee ADD CONSTRAINT employee_manager_same_school
  FOREIGN KEY (tenant_id,school_id,manager_id) REFERENCES organization.employee(tenant_id,school_id,id);
CREATE INDEX employee_manager_lookup
  ON organization.employee(tenant_id,school_id,manager_id) WHERE manager_id IS NOT NULL;
-- employee 采用列级授权，新增列必须单独授权，否则写主管会被拒绝。
GRANT UPDATE(manager_id) ON organization.employee TO ts_app;

-- 二、主管变更请求去重：同一次请求重放返回同一结果。
CREATE TABLE organization.employee_supervisor_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  employee_id uuid NOT NULL,
  fingerprint varchar(200) NOT NULL,
  result_manager_id uuid,
  result_version bigint NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,actor_id,request_id)
);
ALTER TABLE organization.employee_supervisor_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.employee_supervisor_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.employee_supervisor_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON organization.employee_supervisor_request TO ts_app;

-- 三、班级学习顾问分派请求去重：班级负责人写入 teaching.class.owner_account_id，版本号防并发覆盖。
CREATE TABLE teaching.class_advisor_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  class_id uuid NOT NULL,
  fingerprint varchar(200) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,actor_id,request_id)
);
CREATE INDEX class_advisor_request_lookup
  ON teaching.class_advisor_request(tenant_id,class_id,created_at DESC);
ALTER TABLE teaching.class_advisor_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.class_advisor_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.class_advisor_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.class_advisor_request TO ts_app;

-- 四、下属团队数据范围：角色在指定学校的学员/班级维度上按直属主管链收窄；配置即收窄，未配置保持原学校口径。
CREATE TABLE identity.role_supervision_scope (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  resource_kind varchar(20) NOT NULL CHECK (resource_kind IN ('STUDENT','CLASS')),
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  include_indirect boolean NOT NULL DEFAULT true,
  PRIMARY KEY(role_id,school_id,resource_kind,access_level),
  FOREIGN KEY (tenant_id,role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind)
);
CREATE INDEX role_supervision_scope_lookup
  ON identity.role_supervision_scope(tenant_id,school_id,resource_kind,access_level,role_id);
ALTER TABLE identity.role_supervision_scope ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_supervision_scope FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_supervision_scope
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,DELETE ON identity.role_supervision_scope TO ts_app;
GRANT SELECT ON identity.role_supervision_scope TO ts_identity;

-- 五、跟进类型扩展：续费意愿与访谈到期沿用同一跟进流，待办按 next_follow_up_on 计算。
ALTER TABLE archive.student_followup DROP CONSTRAINT student_followup_kind_check;
ALTER TABLE archive.student_followup ADD CONSTRAINT student_followup_kind_check
  CHECK (kind IN ('PHONE','VISIT','ONLINE','OTHER','RENEWAL','INTERVIEW'));

-- 六、权限动作目录：学习顾问工作台、分派、主管看板与员工主管维护。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid,c.conname) IN (
      ('identity.role_action'::regclass,'role_action_action_check'),
      ('identity.account_permission'::regclass,'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''ADVISOR_WORKBENCH_READ'',''ADVISOR_ASSIGN'',''ADVISOR_TEAM_READ'',''EMPLOYEE_SUPERVISOR_MAINTAIN''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;

-- 七、审计动作：班级顾问分派写入教学事件流，角色下属团队范围变更写入角色模板事件流。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid='audit.teaching_event'::regclass
      AND c.conname='teaching_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''CLASS_ADVISOR_ASSIGNED''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;

ALTER TABLE audit.role_template_event DROP CONSTRAINT role_template_event_action_check;
ALTER TABLE audit.role_template_event ADD CONSTRAINT role_template_event_action_check
  CHECK (action IN ('ROLE_TEMPLATE_CREATE','ROLE_TEMPLATE_REPLACE','ROLE_CURRICULUM_SCOPE_REPLACE','ROLE_SUPERVISION_SCOPE_REPLACE'));
