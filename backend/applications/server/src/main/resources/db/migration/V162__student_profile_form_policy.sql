CREATE TABLE archive.student_profile_form_policy (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid,
  visible_fields text[] NOT NULL,
  required_fields text[] NOT NULL,
  version bigint NOT NULL DEFAULT 1 CHECK(version > 0),
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE NULLS NOT DISTINCT(tenant_id,school_id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY(tenant_id,updated_by) REFERENCES identity.account(tenant_id,id),
  CHECK(required_fields <@ visible_fields)
);

ALTER TABLE archive.student_profile_form_policy ENABLE ROW LEVEL SECURITY;
ALTER TABLE archive.student_profile_form_policy FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON archive.student_profile_form_policy
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE,DELETE ON archive.student_profile_form_policy TO ts_app;
