-- 角色可在指定学校、资源与读写级别上显式关联团队成员。
CREATE TABLE identity.role_team_member (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  resource_kind varchar(20) NOT NULL CHECK (resource_kind IN (
    'EMPLOYEE','TEACHER','ROOM','PERSONNEL','STUDENT','PRODUCT','ENROLLMENT',
    'FUNDS','TEACHING','APPROVAL','PERIOD','MIGRATION','CHANNEL','CUSTOMER'
  )),
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  member_account_id uuid NOT NULL,
  PRIMARY KEY(role_id,school_id,resource_kind,access_level,member_account_id),
  FOREIGN KEY(tenant_id,role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY(tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind),
  FOREIGN KEY(tenant_id,member_account_id) REFERENCES identity.account(tenant_id,id)
);

CREATE INDEX role_team_member_lookup
  ON identity.role_team_member(tenant_id,school_id,resource_kind,access_level,role_id);

ALTER TABLE identity.role_team_member ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_team_member FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_team_member
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,DELETE ON identity.role_team_member TO ts_app;
GRANT SELECT ON identity.role_team_member TO ts_identity;
