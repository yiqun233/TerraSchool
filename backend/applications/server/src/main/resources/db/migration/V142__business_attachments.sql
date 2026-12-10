CREATE TABLE infra.business_attachment (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  owner_kind varchar(24) NOT NULL CHECK (owner_kind IN ('CONTRACT','RECEIPT','CASH_REFUND','SERVICE_FEE_REFUND')),
  owner_id uuid NOT NULL,
  slot_id uuid NOT NULL,
  version integer NOT NULL CHECK (version > 0),
  expected_version integer CHECK (expected_version IS NULL OR expected_version > 0),
  status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','SUPERSEDED','REMOVED')),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  file_id uuid NOT NULL,
  object_key text NOT NULL,
  original_name varchar(200) NOT NULL,
  content_type varchar(120) NOT NULL,
  content_size bigint NOT NULL CHECK (content_size BETWEEN 1 AND 5242880),
  sha256 varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id, actor_id, request_id),
  UNIQUE (tenant_id, owner_kind, owner_id, slot_id, version),
  CHECK ((version = 1 AND expected_version IS NULL) OR (version > 1 AND expected_version = version - 1)),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);
CREATE UNIQUE INDEX business_attachment_current_slot
  ON infra.business_attachment(tenant_id, owner_kind, owner_id, slot_id) WHERE status='ACTIVE';
CREATE INDEX business_attachment_owner
  ON infra.business_attachment(tenant_id, owner_kind, owner_id, created_at, id);
CREATE INDEX business_attachment_file
  ON infra.business_attachment(tenant_id, file_id);
ALTER TABLE infra.business_attachment ENABLE ROW LEVEL SECURITY;
ALTER TABLE infra.business_attachment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON infra.business_attachment
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT ON infra.business_attachment TO ts_app;
GRANT UPDATE(status) ON infra.business_attachment TO ts_app;

CREATE TABLE infra.business_attachment_pending (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  owner_kind varchar(24) NOT NULL CHECK (owner_kind IN ('CONTRACT','RECEIPT','CASH_REFUND','SERVICE_FEE_REFUND')),
  owner_id uuid NOT NULL,
  slot_id uuid NOT NULL,
  expected_version integer CHECK (expected_version IS NULL OR expected_version > 0),
  file_id uuid NOT NULL,
  object_key text NOT NULL,
  original_name varchar(200) NOT NULL,
  content_type varchar(120) NOT NULL,
  content_size bigint NOT NULL CHECK (content_size BETWEEN 1 AND 5242880),
  sha256 varchar(64) NOT NULL,
  touched_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);
CREATE INDEX business_attachment_pending_cleanup
  ON infra.business_attachment_pending(tenant_id, touched_at);
ALTER TABLE infra.business_attachment_pending ENABLE ROW LEVEL SECURITY;
ALTER TABLE infra.business_attachment_pending FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON infra.business_attachment_pending
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT, DELETE ON infra.business_attachment_pending TO ts_app;
GRANT UPDATE(touched_at) ON infra.business_attachment_pending TO ts_app;

CREATE TABLE audit.business_attachment_event (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  owner_kind varchar(24) NOT NULL,
  owner_id uuid NOT NULL,
  attachment_id uuid NOT NULL,
  action varchar(40) NOT NULL CHECK (action IN (
    'BUSINESS_ATTACHMENT_UPLOAD','BUSINESS_ATTACHMENT_READ','BUSINESS_ATTACHMENT_REMOVE')),
  occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
ALTER TABLE audit.business_attachment_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.business_attachment_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON audit.business_attachment_event
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT ON audit.business_attachment_event TO ts_app;

-- 附件接口拒绝也按稳定动作追加失败事实，沿用既有检查约束并保留原动作集。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='operation_failure_action_check' AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format('ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check
      CHECK ((%s) OR action IN (''BUSINESS_ATTACHMENT_UPLOAD'',''BUSINESS_ATTACHMENT_READ'',''BUSINESS_ATTACHMENT_REMOVE''))', previous);
END $$;
