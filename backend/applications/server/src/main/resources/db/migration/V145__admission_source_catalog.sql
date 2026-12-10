-- A16-01：客户来源分类是租户级树，独立于学校招生渠道实体。
CREATE TABLE admissions.source_category (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  parent_id uuid,
  level smallint NOT NULL CHECK (level BETWEEN 1 AND 3),
  code varchar(40) NOT NULL CHECK (length(trim(code)) > 0),
  name varchar(50) NOT NULL CHECK (length(trim(name)) > 0),
  display_order integer NOT NULL DEFAULT 0,
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, code),
  FOREIGN KEY (tenant_id, parent_id) REFERENCES admissions.source_category(tenant_id, id),
  CHECK ((level = 1 AND parent_id IS NULL) OR (level > 1 AND parent_id IS NOT NULL))
);
CREATE UNIQUE INDEX source_category_sibling_name
  ON admissions.source_category (
    tenant_id,
    coalesce(parent_id, '00000000-0000-0000-0000-000000000000'::uuid),
    lower(name)
  );
CREATE INDEX source_category_tree
  ON admissions.source_category(tenant_id, level, display_order, id);

CREATE TABLE admissions.source_category_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  category_id uuid NOT NULL,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id),
  FOREIGN KEY (tenant_id, category_id) REFERENCES admissions.source_category(tenant_id, id)
);

CREATE TABLE admissions.school_source_configuration (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  version bigint NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, school_id),
  FOREIGN KEY (tenant_id, school_id, school_kind)
    REFERENCES organization.unit(tenant_id, id, kind)
);
CREATE TABLE admissions.school_source_option (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  category_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, school_id, category_id),
  FOREIGN KEY (tenant_id, school_id)
    REFERENCES admissions.school_source_configuration(tenant_id, school_id) ON DELETE CASCADE,
  FOREIGN KEY (tenant_id, category_id)
    REFERENCES admissions.source_category(tenant_id, id)
);

CREATE TABLE audit.admission_source_event (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  school_id uuid,
  category_id uuid,
  action varchar(32) NOT NULL
    CHECK (action IN ('CATEGORY_CREATED', 'CATEGORY_UPDATED', 'SCHOOL_OPTIONS_REPLACED')),
  changed_fields varchar(120) NOT NULL,
  trace_id uuid NOT NULL,
  happened_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

DO $$
DECLARE tab text;
BEGIN
  FOREACH tab IN ARRAY ARRAY[
    'source_category', 'source_category_request',
    'school_source_configuration', 'school_source_option'
  ] LOOP
    EXECUTE format('ALTER TABLE admissions.%I ENABLE ROW LEVEL SECURITY', tab);
    EXECUTE format('ALTER TABLE admissions.%I FORCE ROW LEVEL SECURITY', tab);
    EXECUTE format(
      'CREATE POLICY tenant_scope ON admissions.%I USING (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid) WITH CHECK (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid)',
      tab
    );
  END LOOP;
END $$;
ALTER TABLE audit.admission_source_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.admission_source_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON audit.admission_source_event
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT USAGE ON SCHEMA admissions TO ts_app;
GRANT SELECT, INSERT, UPDATE ON admissions.source_category TO ts_app;
GRANT SELECT, INSERT ON admissions.source_category_request TO ts_app;
GRANT SELECT, INSERT, UPDATE ON admissions.school_source_configuration TO ts_app;
GRANT SELECT, INSERT, DELETE ON admissions.school_source_option TO ts_app;
GRANT INSERT ON audit.admission_source_event TO ts_app;

-- 仅记录失败动作类型，不保存来源名称、客户数据或请求正文。
DO $$
DECLARE rule record;
BEGIN
  SELECT c.conname, pg_get_expr(c.conbin, c.conrelid) AS expression
  INTO rule
  FROM pg_constraint c
  WHERE c.conrelid = 'audit.operation_failure'::regclass
    AND c.conname = 'operation_failure_action_check';
  IF FOUND THEN
    EXECUTE format('ALTER TABLE audit.operation_failure DROP CONSTRAINT %I', rule.conname);
    EXECUTE format(
      'ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check CHECK ((%s) OR action=%L)',
      rule.expression, 'ADMISSION_SOURCE_MAINTAIN'
    );
  END IF;
END $$;
