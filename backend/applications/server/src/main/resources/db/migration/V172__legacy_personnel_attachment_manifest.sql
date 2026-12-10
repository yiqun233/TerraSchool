CREATE TABLE migration.legacy_personnel_file (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  legacy_file_code varchar(20) NOT NULL,
  extension varchar(10),
  file_size bigint CHECK (file_size IS NULL OR file_size >= 0),
  upload_finished boolean NOT NULL,
  content_available boolean NOT NULL,
  content_sha256 varchar(64) CHECK (content_sha256 IS NULL OR content_sha256 ~ '^[0-9A-Fa-f]{64}$'),
  loaded_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, school_id, legacy_file_code),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);

CREATE UNIQUE INDEX legacy_personnel_file_code_ci
  ON migration.legacy_personnel_file(tenant_id, school_id, lower(btrim(legacy_file_code)));
CREATE INDEX legacy_personnel_file_school
  ON migration.legacy_personnel_file(tenant_id, school_id, legacy_file_code);

CREATE TABLE migration.legacy_personnel_attachment (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  legacy_code varchar(20) NOT NULL,
  legacy_employee_code varchar(20) NOT NULL,
  legacy_type integer NOT NULL,
  original_name varchar(200) NOT NULL,
  legacy_file_code varchar(20) NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'STAGED' CHECK (status IN ('STAGED','IMPORTING','IMPORTED')),
  target_employee_id uuid,
  target_attachment_id uuid,
  imported_at timestamptz,
  loaded_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, school_id, legacy_code),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id),
  FOREIGN KEY (tenant_id, school_id, target_employee_id)
    REFERENCES organization.employee(tenant_id, school_id, id),
  FOREIGN KEY (target_attachment_id) REFERENCES infra.business_attachment(id),
  CHECK ((status IN ('STAGED','IMPORTING') AND target_employee_id IS NULL AND target_attachment_id IS NULL AND imported_at IS NULL)
      OR (status = 'IMPORTED' AND target_employee_id IS NOT NULL AND target_attachment_id IS NOT NULL AND imported_at IS NOT NULL))
);

CREATE INDEX legacy_personnel_attachment_school
  ON migration.legacy_personnel_attachment(tenant_id, school_id, legacy_code);
CREATE UNIQUE INDEX legacy_personnel_attachment_code_ci
  ON migration.legacy_personnel_attachment(tenant_id, school_id, lower(btrim(legacy_code)));
CREATE INDEX legacy_personnel_attachment_employee
  ON migration.legacy_personnel_attachment(tenant_id, school_id, lower(btrim(legacy_employee_code)));
CREATE INDEX legacy_personnel_attachment_file
  ON migration.legacy_personnel_attachment(tenant_id, school_id, lower(btrim(legacy_file_code)));

ALTER TABLE migration.legacy_personnel_file ENABLE ROW LEVEL SECURITY;
ALTER TABLE migration.legacy_personnel_file FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON migration.legacy_personnel_file
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE migration.legacy_personnel_attachment ENABLE ROW LEVEL SECURITY;
ALTER TABLE migration.legacy_personnel_attachment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON migration.legacy_personnel_attachment
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT, INSERT, UPDATE, DELETE ON migration.legacy_personnel_file TO ts_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON migration.legacy_personnel_attachment TO ts_app;

ALTER TABLE audit.business_attachment_event
  DROP CONSTRAINT business_attachment_event_action_check,
  ADD CONSTRAINT business_attachment_event_action_check
    CHECK (action IN ('BUSINESS_ATTACHMENT_UPLOAD','BUSINESS_ATTACHMENT_READ','BUSINESS_ATTACHMENT_REMOVE','BUSINESS_ATTACHMENT_IMPORT'));
