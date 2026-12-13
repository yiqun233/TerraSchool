-- 第九批 W5 配置中心（A25-01 管理员级界面与业务选项、A25-02 导出列与可用数据）：
-- 学校级选项与角色级覆盖各一张表，按学校保存、按角色优先；导出列配置按「导出类型 × 角色」独立成表；
-- 设置与导出列配置的变更、以及导出裁剪行一律写入 audit.setting_event，保留可追溯的动作与列清单。
-- 本迁移同时扩权限动作取值集合（role_action 与 account_permission 两处 CHECK），不改已有取值。

-- 一、学校级界面与业务选项：每校一行，request_id 保障 POST 重放幂等，version 支撑 409 冲突。
CREATE TABLE identity.display_option (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  student_no_auto boolean NOT NULL DEFAULT true,
  cross_campus_enrollment boolean NOT NULL DEFAULT true,
  guardian_phone_visible boolean NOT NULL DEFAULT true,
  workbench_modules text[] NOT NULL
    DEFAULT ARRAY['TO_AUDIT','TO_COLLECT','TO_ASSIGN','TO_FOLLOW_UP','BATCH_ENTRIES'],
  mobile_entry_enabled boolean NOT NULL DEFAULT true,
  request_id uuid NOT NULL,
  request_hash varchar(64) NOT NULL CHECK (length(request_hash) = 64),
  version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, school_id),
  FOREIGN KEY (tenant_id, updated_by) REFERENCES identity.account(tenant_id, id),
  -- 工作台模块键与后端 section kind 一一对应；批量办理整体作为一个可隐藏模块。
  CHECK (workbench_modules <@ ARRAY['TO_AUDIT','TO_COLLECT','TO_ASSIGN','TO_FOLLOW_UP','BATCH_ENTRIES']::text[])
);
COMMENT ON TABLE identity.display_option IS
  '管理员级界面显示与业务选项：每校一行，角色级覆盖见 identity.display_option_role。';

-- 二、角色级覆盖：同一学校同一角色一行，角色级优先于学校级；一个账号多角色时按最严格合并。
CREATE TABLE identity.display_option_role (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  role_id uuid NOT NULL,
  student_no_auto boolean NOT NULL DEFAULT true,
  cross_campus_enrollment boolean NOT NULL DEFAULT true,
  guardian_phone_visible boolean NOT NULL DEFAULT true,
  workbench_modules text[] NOT NULL
    DEFAULT ARRAY['TO_AUDIT','TO_COLLECT','TO_ASSIGN','TO_FOLLOW_UP','BATCH_ENTRIES'],
  mobile_entry_enabled boolean NOT NULL DEFAULT true,
  request_id uuid NOT NULL,
  request_hash varchar(64) NOT NULL CHECK (length(request_hash) = 64),
  version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, school_id, role_id),
  FOREIGN KEY (tenant_id, role_id) REFERENCES identity.permission_role(tenant_id, id),
  FOREIGN KEY (tenant_id, updated_by) REFERENCES identity.account(tenant_id, id),
  CHECK (workbench_modules <@ ARRAY['TO_AUDIT','TO_COLLECT','TO_ASSIGN','TO_FOLLOW_UP','BATCH_ENTRIES']::text[])
);
COMMENT ON TABLE identity.display_option_role IS
  '角色级界面与业务选项覆盖：同校同角色一行，存在时优先于学校级设置。';

-- 三、导出列配置：按「导出类型 × 角色」保存可用列；没有配置的角色按全列处理。
-- 导出类型取值与 ExportColumnCatalog 的九类一致，新增类型必须同时扩本 CHECK。
CREATE TABLE identity.export_column_role_config (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  export_type varchar(24) NOT NULL
    CHECK (export_type IN ('STUDENT','ENROLLMENT','RECEIPTS','LESSONS','REPORT_DAILY',
      'REPORT_SUMMARY','REPORT_ACADEMIC','REPORT_ATTENDANCE','REPORT_ROOM')),
  role_id uuid NOT NULL,
  columns text[] NOT NULL CHECK (cardinality(columns) > 0),
  request_id uuid NOT NULL,
  request_hash varchar(64) NOT NULL CHECK (length(request_hash) = 64),
  version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, school_id, export_type, role_id),
  FOREIGN KEY (tenant_id, role_id) REFERENCES identity.permission_role(tenant_id, id),
  FOREIGN KEY (tenant_id, updated_by) REFERENCES identity.account(tenant_id, id)
);
COMMENT ON TABLE identity.export_column_role_config IS
  '导出列按导出类型与角色配置的可用列；未配置的角色视为全列可用。';

-- 四、配置审计：设置项变更与导出裁剪共用一张事件表，裁剪行必须带导出任务与列清单。
CREATE TABLE audit.setting_event (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid,
  actor_id uuid NOT NULL,
  action varchar(40) NOT NULL CHECK (action IN (
    'DISPLAY_OPTION_UPDATED','DISPLAY_OPTION_ROLE_UPDATED','DISPLAY_OPTION_ROLE_RESET',
    'EXPORT_COLUMN_RULE_UPDATED','EXPORT_COLUMN_RULE_RESET','EXPORT_COLUMNS_TRIMMED')),
  export_type varchar(24),
  export_task_id uuid,
  role_ids uuid[],
  role_names text[],
  requested_columns text[],
  exported_columns text[],
  removed_columns text[],
  detail jsonb NOT NULL DEFAULT '{}'::jsonb,
  request_id uuid,
  happened_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CHECK (action <> 'EXPORT_COLUMNS_TRIMMED'
    OR (export_task_id IS NOT NULL AND export_type IS NOT NULL
      AND coalesce(array_length(removed_columns, 1), 0) > 0))
);
COMMENT ON TABLE audit.setting_event IS
  '配置中心审计：管理员界面与业务选项、导出列配置的变更，以及导出按角色裁剪的列清单。';

ALTER TABLE identity.display_option ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.display_option FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.display_option
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE identity.display_option_role ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.display_option_role FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.display_option_role
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE identity.export_column_role_config ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.export_column_role_config FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.export_column_role_config
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE audit.setting_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.setting_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON audit.setting_event
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE,DELETE ON identity.display_option,identity.display_option_role,
  identity.export_column_role_config TO ts_app;
GRANT SELECT,INSERT ON audit.setting_event TO ts_app;

CREATE INDEX setting_event_school ON audit.setting_event (tenant_id, school_id, happened_at DESC);

-- 五、权限动作：SETTING_READ/SETTING_MAINTAIN（设置组）与 EXPORT_COLUMN_MAINTAIN（导出列配置），均学校级。
DO $$
DECLARE
  rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,
      c.conname,
      pg_get_expr(c.conbin, c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid, c.conname) IN (
      ('identity.role_action'::regclass, 'role_action_action_check'),
      ('identity.account_permission'::regclass, 'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rule.target, rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''SETTING_READ'',''SETTING_MAINTAIN'',''EXPORT_COLUMN_MAINTAIN''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
