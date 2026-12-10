-- 收款记录按角色和学校限制可查看/维护的金额类型。
CREATE TABLE identity.role_amount_type_scope (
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

CREATE TABLE identity.role_amount_type_member (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  item_code varchar(20) NOT NULL,
  PRIMARY KEY (role_id,school_id,access_level,item_code),
  FOREIGN KEY (tenant_id,role_id,school_id,access_level)
    REFERENCES identity.role_amount_type_scope(tenant_id,role_id,school_id,access_level)
    ON DELETE CASCADE
);

CREATE INDEX role_amount_type_scope_lookup
  ON identity.role_amount_type_scope(tenant_id,school_id,role_id,access_level);
CREATE INDEX role_amount_type_member_lookup
  ON identity.role_amount_type_member(tenant_id,school_id,access_level,item_code,role_id);

ALTER TABLE identity.role_amount_type_scope ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_amount_type_scope FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_amount_type_scope
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE identity.role_amount_type_member ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_amount_type_member FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_amount_type_member
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,DELETE ON identity.role_amount_type_scope TO ts_app;
GRANT SELECT,INSERT,DELETE ON identity.role_amount_type_member TO ts_app;
GRANT SELECT ON identity.role_amount_type_scope,identity.role_amount_type_member TO ts_identity;
