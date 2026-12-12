-- 第五批统计报表（K01-01/K02-01/K14-01/K15-01/K17-01/K22-01）：
-- 报表导出复用 infra.export_task，只扩导出类型；新增的 report.column_template 存各校列模板；
-- 审计沿用 audit.query_event 扩动作，权限沿用 V219 范式扩两个动作 CHECK。

-- 1) 报表导出类型。REPORT_ATTENDANCE 长 17，原列宽 16，因此同时加宽列。
ALTER TABLE infra.export_task ALTER COLUMN export_type TYPE varchar(24);
ALTER TABLE infra.export_task DROP CONSTRAINT student_export_task_export_type_check;
ALTER TABLE infra.export_task ADD CONSTRAINT student_export_task_export_type_check CHECK (export_type IN (
  'STUDENT','ENROLLMENT','RECEIPTS','LESSONS',
  'REPORT_DAILY','REPORT_SUMMARY','REPORT_ACADEMIC','REPORT_ATTENDANCE','REPORT_ROOM'));

-- 报表导出条件（校区、分组维度、模块、统计截止点、教室范围）随任务快照，供重试与审计复盘。
ALTER TABLE infra.export_task ADD COLUMN report_params text NOT NULL DEFAULT '';

-- 2) 各校报表列模板：列选择、别名与顺序存表，报表导出与前端列配置共用。
CREATE SCHEMA report;
GRANT USAGE ON SCHEMA report TO ts_app;

CREATE TABLE report.column_template (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  report_key varchar(24) NOT NULL
    CHECK (report_key IN ('DAILY','SUMMARY','ACADEMIC','ATTENDANCE','ROOM')),
  -- [{key,label,visible,order}]：key 对应导出列目录，label 为该校别名，顺序即导出顺序。
  columns jsonb NOT NULL,
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version integer NOT NULL DEFAULT 1 CHECK (version >= 1),
  UNIQUE (tenant_id, school_id, report_key)
);
COMMENT ON TABLE report.column_template IS
  '各校报表列模板：列选择、别名与顺序，供报表页与持久导出复用。';
ALTER TABLE report.column_template ENABLE ROW LEVEL SECURITY;
ALTER TABLE report.column_template FORCE ROW LEVEL SECURITY;
CREATE POLICY column_template_tenant ON report.column_template
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE,DELETE ON report.column_template TO ts_app;
CREATE INDEX column_template_school ON report.column_template (tenant_id, school_id);

-- 3) 审计动作：报表查询与报表导出各留一条，仍写 audit.query_event。
ALTER TABLE audit.query_event DROP CONSTRAINT query_event_action_check;
ALTER TABLE audit.query_event ADD CONSTRAINT query_event_action_check
  CHECK (action IN ('AUDIT_EXPORTED','REPORT_QUERIED','REPORT_EXPORTED'));

-- 4) 权限动作 CHECK 扩容：只对旧表达式做并集，不改动已有动作（与 V219 同范式）。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''REPORT_READ'',''REPORT_EXPORT'',''REPORT_TEMPLATE_MAINTAIN''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
