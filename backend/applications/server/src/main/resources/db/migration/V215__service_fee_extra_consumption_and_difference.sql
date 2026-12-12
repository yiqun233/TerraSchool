-- 结算与财务 H03-01/H04-01/H05-01：服务费消费独立审核、额外消费单据、课次与服务费差额台账（DEC-036）。
-- 差额台账只承载课次更正与服务费两类来源；商品差额留下一批，六模式计算器不在本期范围。

CREATE TABLE enrollment.service_fee_consumption (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  enrollment_id uuid NOT NULL,
  service_fee_item_id uuid NOT NULL,
  amount numeric(14,2) NOT NULL CHECK (amount > 0),
  consumed_on date NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED')),
  memo varchar(200),
  review_reason varchar(200),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  reviewed_by uuid,
  reviewed_at timestamptz,
  -- 幂等键由客户端生成；指纹覆盖业务入参，重放同请求且指纹相同返回原单。
  request_id varchar(80) NOT NULL CHECK (length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  version integer NOT NULL DEFAULT 0 CHECK (version >= 0),
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,created_by,request_id),
  -- 未审核不得有审核人；审核后必须留下审核人与时间。
  CHECK ((status = 'PENDING') = (reviewed_by IS NULL)),
  CHECK ((status = 'PENDING') = (reviewed_at IS NULL)),
  FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
  FOREIGN KEY (tenant_id,enrollment_id,service_fee_item_id) REFERENCES enrollment.service_fee_item(tenant_id,enrollment_id,id)
);
COMMENT ON TABLE enrollment.service_fee_consumption IS '服务费消费登记：登记后待审核，独立审核通过才计入项目已消费金额。';
CREATE INDEX service_fee_consumption_item ON enrollment.service_fee_consumption(tenant_id,service_fee_item_id,status);
CREATE INDEX service_fee_consumption_enrollment ON enrollment.service_fee_consumption(tenant_id,enrollment_id,consumed_on DESC);

ALTER TABLE enrollment.service_fee_consumption ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.service_fee_consumption FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.service_fee_consumption USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.service_fee_consumption TO ts_app;

CREATE TABLE enrollment.extra_consumption (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  enrollment_id uuid NOT NULL,
  class_id uuid,
  lesson_id uuid,
  category varchar(16) NOT NULL CHECK (category IN ('MATERIAL','ACTIVITY','OTHER')),
  amount numeric(14,2) NOT NULL CHECK (amount > 0),
  occurred_on date NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED')),
  memo varchar(200),
  review_reason varchar(200),
  charge_id uuid,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  reviewed_by uuid,
  reviewed_at timestamptz,
  request_id varchar(80) NOT NULL CHECK (length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  version integer NOT NULL DEFAULT 0 CHECK (version >= 0),
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,created_by,request_id),
  CHECK ((status = 'PENDING') = (reviewed_by IS NULL)),
  CHECK ((status = 'PENDING') = (reviewed_at IS NULL)),
  -- 只有审核通过的单据挂应收调整；驳回或冲销后不再持有应收。
  CHECK ((status = 'APPROVED') = (charge_id IS NOT NULL)),
  -- 班级与课次只校验学校归属，不建跨域外键（教务域数据以公开契约核对）。
  FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
COMMENT ON TABLE enrollment.extra_consumption IS '额外消费单据：审核通过写应收调整，驳回或冲销不得保留应收。类别取最小集合 MATERIAL/ACTIVITY/OTHER。';
CREATE INDEX extra_consumption_enrollment ON enrollment.extra_consumption(tenant_id,enrollment_id,occurred_on DESC);
CREATE INDEX extra_consumption_status ON enrollment.extra_consumption(tenant_id,status,occurred_on);

ALTER TABLE enrollment.extra_consumption ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.extra_consumption FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.extra_consumption USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.extra_consumption TO ts_app;

CREATE TABLE finance.difference_ledger (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  source_type varchar(24) NOT NULL CHECK (source_type IN ('LESSON_CORRECTION','SERVICE_FEE')),
  source_id uuid NOT NULL,
  enrollment_id uuid,
  class_id uuid,
  period varchar(7) NOT NULL CHECK (period ~ '^\d{4}-(0[1-9]|1[0-2])$'),
  amount_delta numeric(14,2) NOT NULL,
  hours_delta numeric(14,2) NOT NULL DEFAULT 0,
  status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','WRITTEN_OFF')),
  reason varchar(200) NOT NULL CHECK (length(trim(reason)) > 0),
  review_reason varchar(200),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  reviewed_by uuid,
  reviewed_at timestamptz,
  request_id varchar(80) NOT NULL CHECK (length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  version integer NOT NULL DEFAULT 0 CHECK (version >= 0),
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,source_type,source_id),
  CHECK ((status = 'PENDING') = (reviewed_by IS NULL)),
  CHECK ((status = 'PENDING') = (reviewed_at IS NULL)),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);
COMMENT ON TABLE finance.difference_ledger IS '差额台账：课次更正与服务费差额回记原财务月，财务独立复核后追加或核销（DEC-036）。';
CREATE INDEX difference_ledger_period ON finance.difference_ledger(tenant_id,school_id,period,status);

ALTER TABLE finance.difference_ledger ENABLE ROW LEVEL SECURITY;
ALTER TABLE finance.difference_ledger FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON finance.difference_ledger USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE,DELETE ON finance.difference_ledger TO ts_app;

-- 审计动作清单在既有 CHECK 上追加，避免重建整条清单漏掉历史动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.enrollment_event'::regclass AND c.conname = 'enrollment_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.enrollment_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.enrollment_event ADD CONSTRAINT %I CHECK ((%s) OR action=''SERVICE_FEE_CONSUMPTION_REQUESTED'' OR action=''SERVICE_FEE_CONSUMED'' OR action=''SERVICE_FEE_CONSUMPTION_REJECTED'' OR action=''EXTRA_CONSUMPTION_REQUESTED'' OR action=''EXTRA_CONSUMPTION_APPROVED'' OR action=''EXTRA_CONSUMPTION_REJECTED'' OR action=''EXTRA_CONSUMPTION_REVERSED'')', rule.conname, rule.expression);
  END LOOP;
END $$;

DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.funds_event'::regclass AND c.conname = 'funds_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.funds_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.funds_event ADD CONSTRAINT %I CHECK ((%s) OR action=''DIFFERENCE_APPROVED'' OR action=''DIFFERENCE_WRITTEN_OFF'' OR action=''DIFFERENCES_EXPORTED'')', rule.conname, rule.expression);
  END LOOP;
END $$;