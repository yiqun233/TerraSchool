-- 员工角色范围可按学校配置部门、保存时快照或动态覆盖当前与未来部门。
CREATE TABLE identity.role_department_scope (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  resource_kind varchar(20) NOT NULL CHECK (resource_kind = 'EMPLOYEE'),
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  scope_mode varchar(30) NOT NULL CHECK (scope_mode IN ('SELECTED','ALL_CURRENT','ALL_CURRENT_AND_FUTURE')),
  PRIMARY KEY (role_id,school_id,resource_kind,access_level),
  UNIQUE (tenant_id,role_id,school_id,resource_kind,access_level),
  FOREIGN KEY (tenant_id,role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind)
);

CREATE TABLE identity.role_department_member (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  resource_kind varchar(20) NOT NULL CHECK (resource_kind = 'EMPLOYEE'),
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  department_id uuid NOT NULL,
  department_kind varchar(20) NOT NULL DEFAULT 'DEPARTMENT' CHECK (department_kind = 'DEPARTMENT'),
  include_subdepartments boolean NOT NULL DEFAULT false,
  PRIMARY KEY (role_id,school_id,resource_kind,access_level,department_id),
  FOREIGN KEY (tenant_id,role_id,school_id,resource_kind,access_level)
    REFERENCES identity.role_department_scope(tenant_id,role_id,school_id,resource_kind,access_level)
    ON DELETE CASCADE,
  FOREIGN KEY (tenant_id,department_id,school_id,department_kind)
    REFERENCES organization.unit(tenant_id,id,school_id,kind)
);

CREATE INDEX role_department_scope_lookup
  ON identity.role_department_scope(tenant_id,school_id,resource_kind,access_level,role_id);
CREATE INDEX role_department_member_lookup
  ON identity.role_department_member(tenant_id,school_id,resource_kind,access_level,department_id,role_id);

ALTER TABLE identity.role_department_scope ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_department_scope FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_department_scope
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE identity.role_department_member ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_department_member FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_department_member
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,DELETE ON identity.role_department_scope TO ts_app;
GRANT SELECT,INSERT,DELETE ON identity.role_department_member TO ts_app;
GRANT SELECT ON identity.role_department_scope,identity.role_department_member TO ts_identity;
