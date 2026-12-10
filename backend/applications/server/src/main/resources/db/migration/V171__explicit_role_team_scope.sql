-- 显式记录某角色/学校/资源/操作级别已启用团队范围。
-- 单独的标记可表达“范围已配置但成员为空”，避免将空集误当作旧的未配置状态。
CREATE TABLE identity.role_team_scope (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  resource_kind varchar(20) NOT NULL CHECK (resource_kind IN (
    'EMPLOYEE','TEACHER','ROOM','PERSONNEL','STUDENT','PRODUCT','ENROLLMENT',
    'FUNDS','TEACHING','APPROVAL','PERIOD','MIGRATION','CHANNEL','CUSTOMER'
  )),
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  PRIMARY KEY (role_id,school_id,resource_kind,access_level),
  FOREIGN KEY (tenant_id,role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind)
);

INSERT INTO identity.role_team_scope(tenant_id,role_id,school_id,resource_kind,access_level)
SELECT DISTINCT tenant_id,role_id,school_id,resource_kind,access_level
FROM identity.role_team_member;

CREATE INDEX role_team_scope_lookup
  ON identity.role_team_scope(tenant_id,school_id,resource_kind,access_level,role_id);

ALTER TABLE identity.role_team_scope ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_team_scope FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_team_scope
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,DELETE ON identity.role_team_scope TO ts_app;
GRANT SELECT ON identity.role_team_scope TO ts_identity;
