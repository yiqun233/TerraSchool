-- 第八批 W5 报表（K03-01 月度运营报告、K05-01 销售额与业务构成）：
-- 月报定稿快照存 report.monthly_report，销售额报表只读既有资金与报名事实，不新增业务表；
-- 本迁移同时扩定稿权限动作与报表审计动作的取值集合，全部按“旧表达式并集”追加，不改已有取值。

-- 一、月度运营报告定稿快照：每个学校每个月最多一份定稿，request_id 保障 POST 重放幂等。
-- content 存六个内容块与环比值，学校名随内容冻结，避免学校改名后历史报告换名。
CREATE TABLE report.monthly_report (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  period varchar(7) NOT NULL CHECK (period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
  content jsonb NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'FINALIZED' CHECK (status IN ('DRAFT','FINALIZED')),
  finalized_by uuid,
  finalized_at timestamptz,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version integer NOT NULL DEFAULT 1 CHECK (version >= 1),
  UNIQUE (tenant_id, request_id),
  UNIQUE (tenant_id, school_id, period)
);
COMMENT ON TABLE report.monthly_report IS
  '月度运营报告定稿快照：每校每月一份，content 为六个内容块与环比，未定稿月份由服务实时计算。';
ALTER TABLE report.monthly_report ENABLE ROW LEVEL SECURITY;
ALTER TABLE report.monthly_report FORCE ROW LEVEL SECURITY;
CREATE POLICY monthly_report_tenant ON report.monthly_report
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON report.monthly_report TO ts_app;
CREATE INDEX monthly_report_school ON report.monthly_report (tenant_id, school_id, period);

-- 二、报表审计：月度报告定稿与既有报表查询/导出共用 audit.query_event。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='query_event_action_check' AND conrelid='audit.query_event'::regclass;
  ALTER TABLE audit.query_event DROP CONSTRAINT query_event_action_check;
  EXECUTE format('ALTER TABLE audit.query_event ADD CONSTRAINT query_event_action_check CHECK ((%s) OR action IN (''REPORT_MONTHLY_FINALIZED''))', previous);
END $$;

-- 三、权限动作：月度报告定稿 REPORT_MONTHLY_FINALIZE（统计报表组，学校级敏感动作）。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''REPORT_MONTHLY_FINALIZE''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
