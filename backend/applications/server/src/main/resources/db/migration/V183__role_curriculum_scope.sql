-- A11-03：教学项目（课程）在学校权限内按角色细分。
ALTER TABLE audit.role_template_event
  DROP CONSTRAINT role_template_event_action_check;
ALTER TABLE audit.role_template_event
  ADD CONSTRAINT role_template_event_action_check
  CHECK (action IN ('ROLE_TEMPLATE_CREATE','ROLE_TEMPLATE_REPLACE','ROLE_CURRICULUM_SCOPE_REPLACE'));

CREATE TABLE identity.role_curriculum_scope (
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

CREATE TABLE identity.role_curriculum_member (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  school_id uuid NOT NULL,
  access_level varchar(10) NOT NULL CHECK (access_level IN ('READ','MAINTAIN')),
  curriculum_id uuid NOT NULL,
  PRIMARY KEY (role_id,school_id,access_level,curriculum_id),
  FOREIGN KEY (tenant_id,role_id,school_id,access_level)
    REFERENCES identity.role_curriculum_scope(tenant_id,role_id,school_id,access_level)
    ON DELETE CASCADE,
  FOREIGN KEY (tenant_id,school_id,curriculum_id)
    REFERENCES product.curriculum(tenant_id,school_id,id)
);

CREATE INDEX role_curriculum_scope_lookup
  ON identity.role_curriculum_scope(tenant_id,school_id,role_id,access_level);
CREATE INDEX role_curriculum_member_lookup
  ON identity.role_curriculum_member(tenant_id,school_id,access_level,curriculum_id,role_id);

ALTER TABLE identity.role_curriculum_scope ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_curriculum_scope FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_curriculum_scope
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE identity.role_curriculum_member ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_curriculum_member FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_curriculum_member
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,DELETE ON identity.role_curriculum_scope TO ts_app;
GRANT SELECT,INSERT,DELETE ON identity.role_curriculum_member TO ts_app;
GRANT SELECT ON identity.role_curriculum_scope,identity.role_curriculum_member TO ts_identity;
