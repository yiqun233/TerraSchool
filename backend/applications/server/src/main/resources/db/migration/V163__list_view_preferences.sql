CREATE TABLE identity.list_view_user_preference (
  tenant_id uuid NOT NULL,
  account_id uuid NOT NULL,
  view_key varchar(80) NOT NULL,
  selected_role_id uuid,
  preference jsonb,
  version bigint NOT NULL DEFAULT 1 CHECK(version > 0),
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,account_id,view_key),
  FOREIGN KEY(tenant_id,account_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,selected_role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY(tenant_id,updated_by) REFERENCES identity.account(tenant_id,id)
);

CREATE TABLE identity.list_view_role_default (
  tenant_id uuid NOT NULL,
  role_id uuid NOT NULL,
  view_key varchar(80) NOT NULL,
  preference jsonb NOT NULL,
  version bigint NOT NULL DEFAULT 1 CHECK(version > 0),
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,role_id,view_key),
  FOREIGN KEY(tenant_id,role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY(tenant_id,updated_by) REFERENCES identity.account(tenant_id,id)
);

ALTER TABLE identity.list_view_user_preference ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.list_view_user_preference FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.list_view_user_preference
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE identity.list_view_role_default ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.list_view_role_default FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.list_view_role_default
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE,DELETE ON identity.list_view_user_preference,identity.list_view_role_default TO ts_app;
