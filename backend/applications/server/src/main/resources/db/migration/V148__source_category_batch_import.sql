CREATE TABLE admissions.source_category_import_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  imported_count integer NOT NULL CHECK (imported_count BETWEEN 1 AND 500),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id)
);
ALTER TABLE admissions.source_category_import_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.source_category_import_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.source_category_import_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT ON admissions.source_category_import_request TO ts_app;
