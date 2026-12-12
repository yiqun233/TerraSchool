-- V214 结算调整、团体培训付款分摊与收入下钻所需的事实表。
--
-- 1) 结算调整：模式 4/5 退课时把“退课后实际费用”重算前后的单价、金额与尾差留痕，
--    来源退款唯一，天然幂等；财务月固定为调整发生的自然月，锁月时拒绝写入。
-- 2) 团体付款单与分摊明细：一个班级的一笔团体付款按人数或课时分摊到成员报名，
--    分摊合计必须等于付款金额（尾差落最后一名成员）；成员变动后由人工触发重算。
-- 3) 收入下钻复用上述事实与既有收款/更正事实，不新建汇总表，避免第二套金额。
--
-- 班级归属只存 class_id 而不建到 teaching.class 的外键：本模块不拥有教务表，
-- 班级存在性与 group_training 标记由应用服务在班级读取范围内校验。

CREATE TABLE enrollment.settlement_adjustment (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  -- 只有模式 4/5 是“退课后实际费用”口径，模式 1/2/3 不产生结算调整。
  mode smallint NOT NULL CHECK (mode IN (4,5)),
  source_cancellation_id uuid NOT NULL,
  cancelled_hours numeric(10,2) NOT NULL CHECK (cancelled_hours > 0),
  refund_amount numeric(14,2) NOT NULL CHECK (refund_amount > 0),
  unit_price_before numeric(14,6) NOT NULL,
  unit_price_after numeric(14,6) NOT NULL,
  amount_before numeric(14,2) NOT NULL,
  amount_after numeric(14,2) NOT NULL,
  -- 尾差 = 按退课后单价折算剩余可消费课时 − 剩余应收；为零说明单价与应收一致。
  difference numeric(14,2) NOT NULL,
  finance_period varchar(7) NOT NULL CHECK (finance_period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT settlement_adjustment_refund_unique
    UNIQUE (tenant_id, enrollment_id, source_cancellation_id),
  CONSTRAINT settlement_adjustment_enrollment_fk
    FOREIGN KEY (tenant_id, enrollment_id) REFERENCES enrollment.enrollment(tenant_id, id)
);
CREATE INDEX settlement_adjustment_enrollment
  ON enrollment.settlement_adjustment(tenant_id, enrollment_id, created_at DESC);

CREATE TABLE enrollment.group_training_payment (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  class_id uuid NOT NULL,
  payer_name varchar(120) NOT NULL,
  amount numeric(14,2) NOT NULL CHECK (amount > 0),
  method varchar(8) NOT NULL CHECK (method IN ('CASH','BANK','OTHER')),
  occurred_on date NOT NULL,
  -- 可关联一张既有收款单；关联后该收款不再按个人收款重复计入收入。
  receipt_id uuid,
  status varchar(10) NOT NULL DEFAULT 'CONFIRMED' CHECK (status IN ('CONFIRMED','VOIDED')),
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0,
  CONSTRAINT group_training_payment_tenant_unique UNIQUE (tenant_id, id),
  CONSTRAINT group_training_payment_request_unique UNIQUE (tenant_id, request_id),
  CONSTRAINT group_training_payment_receipt_fk
    FOREIGN KEY (tenant_id, receipt_id) REFERENCES funds.receipt(tenant_id, id)
);
CREATE INDEX group_training_payment_class
  ON enrollment.group_training_payment(tenant_id, class_id, occurred_on DESC, id);

CREATE TABLE enrollment.group_training_allocation (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  payment_id uuid NOT NULL,
  class_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  student_id uuid NOT NULL,
  amount numeric(14,2) NOT NULL,
  method varchar(10) NOT NULL CHECK (method IN ('HEADCOUNT','HOURS')),
  allocated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0,
  CONSTRAINT group_training_allocation_member_unique
    UNIQUE (tenant_id, payment_id, enrollment_id),
  CONSTRAINT group_training_allocation_payment_fk
    FOREIGN KEY (tenant_id, payment_id)
    REFERENCES enrollment.group_training_payment(tenant_id, id),
  CONSTRAINT group_training_allocation_enrollment_fk
    FOREIGN KEY (tenant_id, enrollment_id) REFERENCES enrollment.enrollment(tenant_id, id)
);
CREATE INDEX group_training_allocation_payment
  ON enrollment.group_training_allocation(tenant_id, payment_id, enrollment_id);
CREATE INDEX group_training_allocation_enrollment
  ON enrollment.group_training_allocation(tenant_id, enrollment_id);

-- 租户隔离与运行账号授权：三张表都只在当前租户事务里可见可写。
ALTER TABLE enrollment.settlement_adjustment ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.settlement_adjustment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.settlement_adjustment
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.settlement_adjustment TO ts_app;

ALTER TABLE enrollment.group_training_payment ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.group_training_payment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.group_training_payment
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.group_training_payment TO ts_app;

ALTER TABLE enrollment.group_training_allocation ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.group_training_allocation FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.group_training_allocation
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
-- 重算会整体替换分摊快照，因此除增改外还需要删除旧明细。
GRANT SELECT,INSERT,UPDATE,DELETE ON enrollment.group_training_allocation TO ts_app;

-- 报名幂等请求新增团体付款与重算两种业务种类；沿用读旧表达式再 OR 的写法。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'enrollment.creation_request'::regclass
      AND c.conname = 'creation_request_kind_check'
  LOOP
    EXECUTE format('ALTER TABLE enrollment.creation_request DROP CONSTRAINT %I', rule.conname);
    EXECUTE format(
      'ALTER TABLE enrollment.creation_request ADD CONSTRAINT %I CHECK ((%s) OR kind IN (''GROUP_PAYMENT'',''GROUP_REALLOCATE''))',
      rule.conname, rule.expression);
  END LOOP;
END $$;

-- 报名审计新增结算调整与团体付款动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.enrollment_event'::regclass
      AND c.conname = 'enrollment_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.enrollment_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format(
      'ALTER TABLE audit.enrollment_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''SETTLEMENT_ADJUSTED'',''GROUP_PAYMENT_RECORDED'',''GROUP_PAYMENT_REALLOCATED''))',
      rule.conname, rule.expression);
  END LOOP;
END $$;

-- 期间审计新增收入报表导出动作：导出是财务期后动作，与锁月/解锁共用同一审计流。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.period_event'::regclass
      AND c.conname = 'period_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.period_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format(
      'ALTER TABLE audit.period_event ADD CONSTRAINT %I CHECK ((%s) OR action=''REVENUE_EXPORTED'')',
      rule.conname, rule.expression);
  END LOOP;
END $$;
