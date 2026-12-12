-- 第八批 W3 月结成本（H08-01 月结与预结算 / H13-01 成本与支出）。
-- 月结把某校某个自然月的应收、实收、退费、余额与课时三项固化成快照：确认后只读，重开需要独立权限；
-- 支出按发生日记账，可按校区与类别归集，锁月后不可录入、不可作废（作废只改状态不物理删除）。
-- 本迁移新增 finance.month_settlement、finance.expense 与状态迁移幂等登记表 finance.creation_request，
-- 并按旧表达式并集的方式扩权限动作与审计动作的取值集合。

CREATE TABLE finance.month_settlement (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK(school_kind='SCHOOL'),
  -- 自然月 YYYY-MM；同一学校同一月只有一张月结单。
  period varchar(7) NOT NULL CHECK(period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
  status varchar(16) NOT NULL DEFAULT 'DRAFT' CHECK(status IN ('DRAFT','CONFIRMED')),
  -- 快照：固化当次预结算的明细口径（原始应收/调整、收款与退款笔数、课时拆项），供确认与复盘追溯。
  snapshot jsonb NOT NULL,
  -- 应收 = 原始应收（含服务费）+ 调整；两者累加可因冲销为负，因此不设非负约束。
  receivable numeric(14,2) NOT NULL,
  collected numeric(14,2) NOT NULL CHECK(collected >= 0),
  refunded numeric(14,2) NOT NULL CHECK(refunded >= 0),
  -- 余额 = 实收 − 退费，跨月退费时可短暂为负，因此不设非负约束。
  balance numeric(14,2) NOT NULL,
  lessons_purchased numeric(10,2) NOT NULL CHECK(lessons_purchased >= 0),
  lessons_consumed numeric(10,2) NOT NULL CHECK(lessons_consumed >= 0),
  -- 剩余课时 = 购买 − 消费 − 退课时，退课时大于当期购买时为负，保留原值暴露口径问题。
  lessons_remaining numeric(10,2) NOT NULL,
  confirmed_by uuid,
  confirmed_at timestamptz,
  reopened_by uuid,
  reopened_at timestamptz,
  reopen_reason varchar(200),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  -- 固化请求编号：POST 重放时用唯一键识别，指纹不一致按 IDEMPOTENCY_MISMATCH 拒绝。
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id))>0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint)=64),
  version bigint NOT NULL DEFAULT 0,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,school_id,period),
  UNIQUE(tenant_id,request_id),
  CHECK(status<>'CONFIRMED' OR confirmed_at IS NOT NULL),
  FOREIGN KEY(tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind)
);
COMMENT ON TABLE finance.month_settlement IS
  '月结与预结算快照：按学校自然月固化应收、实收、退费、余额与课时三项，确认后只读，重开需独立权限。';
CREATE INDEX month_settlement_school ON finance.month_settlement(tenant_id,school_id,period DESC);

CREATE TABLE finance.expense (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK(school_kind='SCHOOL'),
  -- 可选校区：为空表示学校统一支出，不分摊到校区。
  campus_id uuid,
  category varchar(16) NOT NULL CHECK(category IN ('RENT','UTILITIES','MATERIAL','PROMOTION','OTHER')),
  amount numeric(14,2) NOT NULL CHECK(amount > 0),
  occurred_on date NOT NULL,
  supplier varchar(100),
  memo varchar(200),
  voucher_no varchar(60),
  status varchar(16) NOT NULL DEFAULT 'RECORDED' CHECK(status IN ('RECORDED','VOID')),
  void_reason varchar(200),
  voided_by uuid,
  voided_at timestamptz,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id))>0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint)=64),
  version bigint NOT NULL DEFAULT 0,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id),
  CHECK(status<>'VOID' OR (void_reason IS NOT NULL AND voided_at IS NOT NULL)),
  FOREIGN KEY(tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind),
  FOREIGN KEY(tenant_id,campus_id) REFERENCES organization.unit(tenant_id,id)
);
COMMENT ON TABLE finance.expense IS
  '成本与支出：按发生日记账，可按校区与类别归集；锁月后不可录入或作废，作废保留原单。';
CREATE INDEX expense_school_date ON finance.expense(tenant_id,school_id,occurred_on DESC,id);
CREATE INDEX expense_campus_date ON finance.expense(tenant_id,campus_id,occurred_on DESC)
  WHERE campus_id IS NOT NULL;

-- 状态迁移请求登记：确认、重开、作废三类 POST 都带 request_id，重放直接返回当前状态。
CREATE TABLE finance.creation_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  kind varchar(40) NOT NULL
    CHECK(kind IN ('MONTH_SETTLEMENT_CONFIRM','MONTH_SETTLEMENT_REOPEN','EXPENSE_VOID')),
  resource_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint)=64),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,actor_id,request_id)
);
COMMENT ON TABLE finance.creation_request IS
  '财务状态迁移请求登记：确认、重开与作废的请求编号与指纹，保证重复提交幂等。';

ALTER TABLE finance.month_settlement ENABLE ROW LEVEL SECURITY;
ALTER TABLE finance.month_settlement FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON finance.month_settlement
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE finance.expense ENABLE ROW LEVEL SECURITY;
ALTER TABLE finance.expense FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON finance.expense
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE finance.creation_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE finance.creation_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON finance.creation_request
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE ON finance.month_settlement TO ts_app;
GRANT SELECT,INSERT,UPDATE ON finance.expense TO ts_app;
GRANT SELECT,INSERT,UPDATE ON finance.creation_request TO ts_app;

-- 一、权限动作：月结查看/维护/重开与支出查看/维护；一律“旧表达式并集”，不删已有取值。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (%L,%L,%L,%L,%L))',
      rule.target, rule.conname, rule.expression,
      'FINANCE_SETTLEMENT_READ', 'FINANCE_SETTLEMENT_MAINTAIN', 'FINANCE_SETTLEMENT_REOPEN',
      'EXPENSE_READ', 'EXPENSE_MAINTAIN');
  END LOOP;
END $$;

-- 二、月结审计写 audit.period_event：预览、固化、确认、重开各留一条。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='period_event_action_check' AND conrelid='audit.period_event'::regclass;
  ALTER TABLE audit.period_event DROP CONSTRAINT period_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.period_event ADD CONSTRAINT period_event_action_check CHECK ((%s) OR action IN (''MONTH_SETTLEMENT_PREVIEWED'',''MONTH_SETTLEMENT_CREATED'',''MONTH_SETTLEMENT_CONFIRMED'',''MONTH_SETTLEMENT_REOPENED''))',
    previous);
END $$;

-- 三、支出审计沿用 audit.funds_event（有金额与明细列）：登记、作废与导出各留一条。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='funds_event_action_check' AND conrelid='audit.funds_event'::regclass;
  ALTER TABLE audit.funds_event DROP CONSTRAINT funds_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.funds_event ADD CONSTRAINT funds_event_action_check CHECK ((%s) OR action IN (''EXPENSE_RECORDED'',''EXPENSE_VOIDED'',''EXPENSE_EXPORTED''))',
    previous);
END $$;
