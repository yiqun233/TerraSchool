-- A17-01 共享文档资源库：学校内文档分类、文档档案、文件版本、下载审计与权限动作。
-- 二进制沿用 platform 对象存储，本迁移只保存对象键、校验和与业务元数据；旧分类停用不删除历史文档。

CREATE TABLE organization.document_category (
  id uuid NOT NULL DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  name varchar(100) NOT NULL CHECK (length(trim(name)) > 0 AND length(name) <= 100),
  sort_order integer NOT NULL DEFAULT 0 CHECK (sort_order >= 0 AND sort_order <= 10000),
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, id),
  UNIQUE (tenant_id, school_id, id),
  UNIQUE (tenant_id, school_id, name),
  FOREIGN KEY (tenant_id, school_id, school_kind) REFERENCES organization.unit (tenant_id, id, kind)
);
CREATE INDEX document_category_school ON organization.document_category
  (tenant_id, school_id, active, sort_order, name, id);

CREATE TABLE organization.document (
  id uuid NOT NULL DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  category_id uuid NOT NULL,
  title varchar(200) NOT NULL CHECK (length(trim(title)) > 0 AND length(title) <= 200),
  description varchar(2000) NOT NULL DEFAULT '' CHECK (length(description) <= 2000),
  visibility varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (visibility IN ('SCHOOL', 'CAMPUS')),
  campus_id uuid,
  campus_kind varchar(20) DEFAULT 'CAMPUS' CHECK (campus_kind = 'CAMPUS'),
  status varchar(20) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
  current_version_id uuid,
  version bigint NOT NULL DEFAULT 0,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, id),
  UNIQUE (tenant_id, school_id, id),
  FOREIGN KEY (tenant_id, school_id, school_kind) REFERENCES organization.unit (tenant_id, id, kind),
  FOREIGN KEY (tenant_id, school_id, category_id)
    REFERENCES organization.document_category (tenant_id, school_id, id),
  FOREIGN KEY (tenant_id, campus_id, campus_kind) REFERENCES organization.unit (tenant_id, id, kind),
  CONSTRAINT document_scope_check CHECK (
    (visibility = 'SCHOOL' AND campus_id IS NULL AND campus_kind IS NULL)
    OR (visibility = 'CAMPUS' AND campus_id IS NOT NULL AND campus_kind = 'CAMPUS'))
);
CREATE INDEX document_school ON organization.document
  (tenant_id, school_id, status, category_id, updated_at DESC, id);

CREATE TABLE organization.document_version (
  id uuid NOT NULL DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  document_id uuid NOT NULL,
  version_no integer NOT NULL CHECK (version_no >= 1),
  object_key varchar(500) NOT NULL CHECK (length(object_key) > 0 AND length(object_key) <= 500),
  original_name varchar(200) NOT NULL CHECK (length(trim(original_name)) > 0 AND length(original_name) <= 200),
  content_type varchar(120) NOT NULL CHECK (length(content_type) > 0 AND length(content_type) <= 120),
  content_size bigint NOT NULL CHECK (content_size > 0 AND content_size <= 5242880),
  sha256 varchar(64) NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, id),
  UNIQUE (tenant_id, document_id, version_no),
  UNIQUE (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, school_id, document_id)
    REFERENCES organization.document (tenant_id, school_id, id)
);
CREATE INDEX document_version_document ON organization.document_version
  (tenant_id, document_id, version_no DESC);

-- 上传预留：对象写入前先提交，崩溃或业务回滚后仍能定位并清理孤儿对象。
CREATE TABLE organization.document_upload_pending (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  document_id uuid NOT NULL,
  object_key varchar(500) NOT NULL,
  original_name varchar(200) NOT NULL,
  sha256 varchar(64) NOT NULL,
  touched_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id)
);

-- 写命令幂等：同一请求号重放只在指纹一致时返回最初结果。
CREATE TABLE organization.document_category_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(200) NOT NULL,
  category_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id)
);
CREATE TABLE organization.document_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  action varchar(20) NOT NULL CHECK (action IN ('CREATE', 'PUBLISH', 'ARCHIVE')),
  fingerprint varchar(200) NOT NULL,
  document_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id)
);

-- 分类与文档启用租户行级安全；所有业务表统一走 app.tenant_id 会话变量。
ALTER TABLE organization.document_category ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.document_category FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.document_category
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT ON organization.document_category TO ts_app;
GRANT UPDATE(name, sort_order, active, version) ON organization.document_category TO ts_app;

ALTER TABLE organization.document ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.document FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.document
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT ON organization.document TO ts_app;
GRANT UPDATE(title, description, category_id, visibility, campus_id, campus_kind, status,
  current_version_id, version, updated_at) ON organization.document TO ts_app;

ALTER TABLE organization.document_version ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.document_version FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.document_version
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT ON organization.document_version TO ts_app;

ALTER TABLE organization.document_upload_pending ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.document_upload_pending FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.document_upload_pending
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT, DELETE ON organization.document_upload_pending TO ts_app;
GRANT UPDATE(touched_at) ON organization.document_upload_pending TO ts_app;

ALTER TABLE organization.document_category_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.document_category_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.document_category_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT, DELETE ON organization.document_category_request TO ts_app;

ALTER TABLE organization.document_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.document_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.document_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT, DELETE ON organization.document_request TO ts_app;

-- 文档库成功审计：不复用 teaching_event，独立动作白名单。
CREATE TABLE audit.document_event (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  document_id uuid,
  version_id uuid,
  action varchar(40) NOT NULL CHECK (action IN (
    'CATEGORY_CREATED','CATEGORY_UPDATED','DOCUMENT_CREATED','DOCUMENT_UPDATED',
    'DOCUMENT_VERSION_UPLOADED','DOCUMENT_PUBLISHED','DOCUMENT_ARCHIVED','DOCUMENT_DOWNLOADED')),
  occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX document_event_document ON audit.document_event
  (tenant_id, school_id, document_id, occurred_at DESC);
ALTER TABLE audit.document_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.document_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON audit.document_event
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT, INSERT ON audit.document_event TO ts_app;

-- 新增动作码同时进入角色授权与账号授权两处 CHECK，否则授权接口无法保存文档库动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid,c.conname) IN (
      ('identity.role_action'::regclass,'role_action_action_check'),
      ('identity.account_permission'::regclass,'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''DOCUMENT_READ'',''DOCUMENT_MAINTAIN''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
