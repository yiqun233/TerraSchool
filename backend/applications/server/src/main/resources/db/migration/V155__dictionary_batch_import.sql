CREATE TABLE organization.dictionary_item_import_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  request_hash varchar(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
  imported_count integer NOT NULL CHECK (imported_count BETWEEN 1 AND 500),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id)
);

ALTER TABLE organization.dictionary_item_import_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.dictionary_item_import_request FORCE ROW LEVEL SECURITY;
CREATE POLICY dictionary_item_import_request_tenant ON organization.dictionary_item_import_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON organization.dictionary_item_import_request TO ts_app;
