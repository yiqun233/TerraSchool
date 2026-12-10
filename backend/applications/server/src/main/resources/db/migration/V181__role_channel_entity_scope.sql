-- A11-03：渠道实体可以在已有学校授权内进一步按角色限定。
ALTER TABLE admissions.channel
  ADD CONSTRAINT channel_tenant_school_id UNIQUE (tenant_id,school_id,id);

CREATE TABLE identity.role_channel_scope (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  scope_mode varchar(20) NOT NULL CHECK (scope_mode IN ('SELECTED','ALL_AVAILABLE')),
  PRIMARY KEY (role_id,school_id,access_level),
  UNIQUE (tenant_id,role_id,school_id,access_level),
  FOREIGN KEY (tenant_id,role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);

CREATE TABLE identity.role_channel_member (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  channel_id uuid NOT NULL,
  PRIMARY KEY (role_id,school_id,access_level,channel_id),
  FOREIGN KEY (tenant_id,role_id,school_id,access_level)
    REFERENCES identity.role_channel_scope(tenant_id,role_id,school_id,access_level)
    ON DELETE CASCADE,
  FOREIGN KEY (tenant_id,school_id,channel_id)
    REFERENCES admissions.channel(tenant_id,school_id,id)
);

CREATE INDEX role_channel_scope_lookup
  ON identity.role_channel_scope(tenant_id,school_id,role_id,access_level);
CREATE INDEX role_channel_member_lookup
  ON identity.role_channel_member(tenant_id,school_id,access_level,channel_id,role_id);

ALTER TABLE identity.role_channel_scope ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_channel_scope FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_channel_scope
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE identity.role_channel_member ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_channel_member FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_channel_member
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,DELETE ON identity.role_channel_scope TO ts_app;
GRANT SELECT,INSERT,DELETE ON identity.role_channel_member TO ts_app;
GRANT SELECT ON identity.role_channel_scope,identity.role_channel_member TO ts_identity;
