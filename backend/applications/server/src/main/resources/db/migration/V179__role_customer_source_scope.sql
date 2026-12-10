-- 客户来源分类范围与角色、学校和读写级别绑定；未配置时保持既有客户访问口径。
CREATE TABLE identity.role_customer_source_scope (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  scope_mode varchar(20) NOT NULL CHECK (scope_mode IN ('SELECTED','ALL_AVAILABLE')),
  include_uncategorized boolean NOT NULL DEFAULT false,
  PRIMARY KEY (role_id,school_id,access_level),
  UNIQUE (tenant_id,role_id,school_id,access_level),
  FOREIGN KEY (tenant_id,role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);

CREATE TABLE identity.role_customer_source_member (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  category_id uuid NOT NULL,
  PRIMARY KEY (role_id,school_id,access_level,category_id),
  FOREIGN KEY (tenant_id,role_id,school_id,access_level)
    REFERENCES identity.role_customer_source_scope(tenant_id,role_id,school_id,access_level)
    ON DELETE CASCADE
);

CREATE INDEX role_customer_source_scope_lookup
  ON identity.role_customer_source_scope(tenant_id,school_id,role_id,access_level);
CREATE INDEX role_customer_source_member_lookup
  ON identity.role_customer_source_member(tenant_id,school_id,access_level,category_id,role_id);

ALTER TABLE identity.role_customer_source_scope ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_customer_source_scope FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_customer_source_scope
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE identity.role_customer_source_member ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_customer_source_member FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_customer_source_member
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,DELETE ON identity.role_customer_source_scope TO ts_app;
GRANT SELECT,INSERT,DELETE ON identity.role_customer_source_member TO ts_app;
GRANT SELECT ON identity.role_customer_source_scope,identity.role_customer_source_member TO ts_identity;
