-- 招生 B01-01 市场活动与成本核算 + EX16-01 主管团队工作跟踪看板。
-- 活动只记预算与实际两列，不做费用分摊；客户可选归属一个活动，用于算转化与单客成本。

CREATE TABLE admissions.marketing_campaign (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  name varchar(120) NOT NULL,
  channel_id uuid,
  start_date date NOT NULL,
  end_date date NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'PLANNED'
    CHECK (status IN ('PLANNED','ACTIVE','CLOSED')),
  budget_amount numeric(14,2) NOT NULL CHECK (budget_amount >= 0),
  actual_amount numeric(14,2) NOT NULL DEFAULT 0 CHECK (actual_amount >= 0),
  participant_count integer NOT NULL DEFAULT 0 CHECK (participant_count >= 0),
  owner_id uuid NOT NULL,
  note varchar(500),
  version integer NOT NULL DEFAULT 0 CHECK (version >= 0),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,school_id,name),
  CHECK (end_date >= start_date),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,channel_id) REFERENCES admissions.channel(tenant_id,id),
  FOREIGN KEY (tenant_id,owner_id) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE admissions.marketing_campaign IS
  '市场活动：只记预算与实付两列，参与人数用于线下到访口径，转化与单客成本从客户归属实时统计。';
COMMENT ON COLUMN admissions.marketing_campaign.actual_amount IS '已发生的实际成本，由活动负责人按发票或结算单手工维护。';
COMMENT ON COLUMN admissions.marketing_campaign.participant_count IS '活动参与人数，用于线下活动回看，不参与转化率计算。';

CREATE INDEX marketing_campaign_school
  ON admissions.marketing_campaign(tenant_id,school_id,status,start_date DESC);

-- 客户可选归属一个市场活动；解除归属即置空，不改动其他客户字段。
ALTER TABLE admissions.customer ADD COLUMN campaign_id uuid;
ALTER TABLE admissions.customer ADD CONSTRAINT customer_campaign
  FOREIGN KEY (tenant_id,campaign_id) REFERENCES admissions.marketing_campaign(tenant_id,id);
COMMENT ON COLUMN admissions.customer.campaign_id IS
  '客户来源的市场活动；为空表示不属于任何活动，只能归属本校 PLANNED/ACTIVE 的活动。';
CREATE INDEX customer_campaign
  ON admissions.customer(tenant_id,school_id,campaign_id) WHERE campaign_id IS NOT NULL;

-- 活动写入的请求幂等表：同账号同请求号重放返回同一活动，换内容重放报冲突。
CREATE TABLE admissions.campaign_request (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  campaign_id uuid NOT NULL,
  kind varchar(8) NOT NULL CHECK (kind IN ('CREATE','UPDATE')),
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,actor_id,request_id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,actor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,campaign_id) REFERENCES admissions.marketing_campaign(tenant_id,id)
);
COMMENT ON TABLE admissions.campaign_request IS
  '市场活动创建/更新的请求幂等键；重放前先比指纹，指纹不同即拒绝。';

-- 客户改归属活动的请求幂等表；campaign_id 为空表示本次是把客户移出活动。
CREATE TABLE admissions.customer_campaign_request (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  campaign_id uuid,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,actor_id,request_id),
  FOREIGN KEY (tenant_id,actor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,customer_id) REFERENCES admissions.customer(tenant_id,id),
  FOREIGN KEY (tenant_id,campaign_id) REFERENCES admissions.marketing_campaign(tenant_id,id)
);
COMMENT ON TABLE admissions.customer_campaign_request IS
  '客户归属市场活动的请求幂等键；campaign_id 为空表示解除归属。';

ALTER TABLE admissions.marketing_campaign ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.marketing_campaign FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.marketing_campaign
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE admissions.campaign_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.campaign_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.campaign_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE admissions.customer_campaign_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.customer_campaign_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.customer_campaign_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE ON admissions.marketing_campaign TO ts_app;
GRANT SELECT,INSERT ON admissions.campaign_request TO ts_app;
GRANT SELECT,INSERT ON admissions.customer_campaign_request TO ts_app;
GRANT UPDATE (campaign_id, version) ON admissions.customer TO ts_app;

-- 三个新动作码要同时进入角色授权与账号授权两处 CHECK，否则授权接口无法保存。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''CAMPAIGN_READ'',''CAMPAIGN_MAINTAIN'',''TEAM_SUMMARY_READ''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;

-- 客户审计动作：活动创建/更新（无单个客户，带请求号）、客户归属活动、团队看板导出（无客户无请求号）。
DO $$
DECLARE constraint_row record;
BEGIN
  FOR constraint_row IN
    SELECT conname,pg_get_expr(conbin,conrelid) AS expression
    FROM pg_constraint
    WHERE conrelid='audit.customer_event'::regclass
      AND conname IN ('customer_event_action_check','customer_event_check')
  LOOP
    EXECUTE format('ALTER TABLE audit.customer_event DROP CONSTRAINT %I',constraint_row.conname);
    IF constraint_row.conname='customer_event_action_check' THEN
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''CAMPAIGN_CREATED'',''CAMPAIGN_UPDATED'',''CAMPAIGN_ASSIGNED'',''TEAM_SUMMARY_EXPORTED''))',
        constraint_row.conname,constraint_row.expression);
    ELSE
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR (action IN (''CAMPAIGN_CREATED'',''CAMPAIGN_UPDATED'') AND customer_id IS NULL AND request_id IS NOT NULL) OR (action=''CAMPAIGN_ASSIGNED'' AND customer_id IS NOT NULL AND request_id IS NOT NULL) OR (action=''TEAM_SUMMARY_EXPORTED'' AND customer_id IS NULL AND request_id IS NULL))',
        constraint_row.conname,constraint_row.expression);
    END IF;
  END LOOP;
END $$;
