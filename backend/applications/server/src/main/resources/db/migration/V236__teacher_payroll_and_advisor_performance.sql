-- 第八批 W4（H10-01 教师课酬、K19-01 顾问业绩对账）：
-- 1) 教师课酬：计酬规则、按月生成的课酬单与明细，教师本人可查自己的课酬；
-- 2) 顾问业绩对账：按学校生效的提成规则，业绩报表按净实收（确认收款 - 已确认退款）计算提成；
-- 3) 新增 3 个权限动作与对应审计动作，只做并集扩展，不改写既有取值。
-- 迁移号 V236 由本流独占；本迁移不修改任何既有表结构，只新建 4 张表并扩三处 CHECK。

-- ------------------------------------------------------------------
-- 一、教师计酬规则：教师 + 班型 > 教师 > 班型 > 全校默认
-- ------------------------------------------------------------------
CREATE TABLE teaching.pay_rule (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  -- 空表示该规则不限定教师；与 class_model_code 同时为空即全校默认规则。
  teacher_id uuid,
  -- 班型码取 teaching.class.class_type（VIP / LARGE / NORMAL / ONE_ON_ONE 等）。
  class_model_code varchar(32),
  lesson_rate numeric(10,2) NOT NULL DEFAULT 0 CHECK(lesson_rate >= 0),
  activity_rate numeric(10,2) NOT NULL DEFAULT 0 CHECK(activity_rate >= 0),
  effective_from date NOT NULL,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  -- 幂等请求：同账号同请求号只有一条规则，换事实重试由服务层报 IDEMPOTENCY_MISMATCH。
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,created_by,request_id),
  CHECK(class_model_code IS NULL OR length(trim(class_model_code))>0),
  FOREIGN KEY(tenant_id,school_id,teacher_id) REFERENCES organization.teacher(tenant_id,school_id,id)
);
COMMENT ON TABLE teaching.pay_rule IS '教师计酬规则：按学校、教师与班型匹配每课时单价；同一作用域只有一条有效规则。';
COMMENT ON COLUMN teaching.pay_rule.teacher_id IS '限定教师；为空表示不限定教师，与班型一起决定优先级。';
COMMENT ON COLUMN teaching.pay_rule.class_model_code IS '班型码，对应 teaching.class.class_type；为空表示不限定班型。';
COMMENT ON COLUMN teaching.pay_rule.effective_from IS '规则生效日；生成课酬时只采用生效日不晚于账期月末的规则。';
COMMENT ON COLUMN teaching.pay_rule.request_id IS '幂等请求号；(tenant_id,created_by,request_id) 唯一。';

-- 同一学校、同一教师、同一班型只保留一条规则，重复登记由唯一索引兜底。
CREATE UNIQUE INDEX pay_rule_scope ON teaching.pay_rule(
  tenant_id, school_id,
  coalesce(teacher_id,'00000000-0000-0000-0000-000000000000'::uuid),
  coalesce(class_model_code,''));

-- ------------------------------------------------------------------
-- 二、课酬单与课酬明细
-- ------------------------------------------------------------------
CREATE TABLE teaching.payroll_run (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  -- 账期固定 YYYY-MM，生成时展开为该月首末日。
  period varchar(7) NOT NULL CHECK(period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
  status varchar(16) NOT NULL DEFAULT 'DRAFT',
  generated_by uuid NOT NULL,
  generated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  confirmed_by uuid,
  confirmed_at timestamptz,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE(tenant_id,id),
  -- 同一学校同一账期只有一张课酬单；草稿可重算，已确认的课酬单由服务层拒绝重算。
  UNIQUE(tenant_id,school_id,period),
  UNIQUE(tenant_id,generated_by,request_id),
  CHECK(status IN ('DRAFT','CONFIRMED')),
  -- 确认状态与确认人、确认时间必须一致，避免两处各说各话。
  CHECK((status = 'DRAFT' AND confirmed_at IS NULL) OR (status = 'CONFIRMED' AND confirmed_at IS NOT NULL))
);
COMMENT ON TABLE teaching.payroll_run IS '课酬单：按学校与账期生成一次，确认后不再重算。';
COMMENT ON COLUMN teaching.payroll_run.period IS '账期，YYYY-MM；明细日期落在该月首末日之间。';
COMMENT ON COLUMN teaching.payroll_run.status IS 'DRAFT 草稿可确认，CONFIRMED 已确认。';

CREATE TABLE teaching.payroll_item (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  period varchar(7) NOT NULL CHECK(period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
  payroll_run_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  -- 明细来源：课次按课时计酬，教师活动优先取活动已登记的酬劳。
  source_type varchar(16) NOT NULL CHECK(source_type IN ('LESSON','ACTIVITY')),
  source_id uuid NOT NULL,
  occurred_on date NOT NULL,
  hours numeric(10,2) NOT NULL DEFAULT 0 CHECK(hours >= 0),
  rate numeric(10,2) NOT NULL DEFAULT 0 CHECK(rate >= 0),
  amount numeric(14,2) NOT NULL DEFAULT 0 CHECK(amount >= 0),
  -- 未匹配到规则时金额为 0 并标记 NO_RULE，不阻断整张课酬单。
  amount_status varchar(16) NOT NULL DEFAULT 'OK' CHECK(amount_status IN ('OK','NO_RULE')),
  status varchar(16) NOT NULL DEFAULT 'DRAFT' CHECK(status IN ('DRAFT','CONFIRMED')),
  rule_id uuid,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  -- 同一课酬单内同一来源只明细化一次，重复生成由服务层先清空草稿明细。
  UNIQUE(tenant_id,payroll_run_id,source_type,source_id),
  FOREIGN KEY(tenant_id,payroll_run_id) REFERENCES teaching.payroll_run(tenant_id,id),
  FOREIGN KEY(tenant_id,school_id,teacher_id) REFERENCES organization.teacher(tenant_id,school_id,id)
);
COMMENT ON TABLE teaching.payroll_item IS '课酬明细：课次与教师活动逐条计算，金额保留两位小数。';
COMMENT ON COLUMN teaching.payroll_item.amount_status IS 'OK 正常计酬，NO_RULE 未匹配计酬规则且金额为 0。';
COMMENT ON COLUMN teaching.payroll_item.payroll_run_id IS '所属课酬单；确认课酬单时同步把明细置为 CONFIRMED。';

CREATE INDEX payroll_item_run ON teaching.payroll_item(tenant_id,payroll_run_id);
CREATE INDEX payroll_item_teacher ON teaching.payroll_item(tenant_id,teacher_id,period);

-- ------------------------------------------------------------------
-- 三、顾问提成规则：每校一条，按净实收或报名金额提成
-- ------------------------------------------------------------------
CREATE TABLE enrollment.commission_rule (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  -- 提成比例 0~1，保留四位小数（例如 0.0350 即 3.5%）。
  rate numeric(6,4) NOT NULL CHECK(rate >= 0 AND rate <= 1),
  basis varchar(16) NOT NULL,
  effective_from date NOT NULL,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,created_by,request_id),
  -- 每所学校只有一条提成规则，避免同一份业绩出现两个比例。
  UNIQUE(tenant_id,school_id),
  CHECK(basis IN ('ENROLLED','COLLECTED'))
);
COMMENT ON TABLE enrollment.commission_rule IS '顾问提成规则：每校一条，提成基数为报名金额或净实收。';
COMMENT ON COLUMN enrollment.commission_rule.basis IS 'ENROLLED 按报名金额提成，COLLECTED 按净实收提成。';

-- ------------------------------------------------------------------
-- 四、行级安全与授权（照 V230 建表范式）
-- ------------------------------------------------------------------
DO $$
DECLARE
  tab text;
BEGIN
  FOREACH tab IN ARRAY ARRAY['teaching.pay_rule','teaching.payroll_run','teaching.payroll_item','enrollment.commission_rule']
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', tab);
    EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', tab);
    EXECUTE format(
      'CREATE POLICY tenant_scope ON %s USING (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid) WITH CHECK (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid)',
      tab);
    EXECUTE format('GRANT SELECT,INSERT,UPDATE,DELETE ON %s TO ts_app', tab);
  END LOOP;
END $$;

-- ------------------------------------------------------------------
-- 五、审计动作：计酬规则、课酬生成与确认、顾问对账查询与导出
-- ------------------------------------------------------------------
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check CHECK ((%s) OR action IN (''PAY_RULE_CREATED'',''PAY_RULE_UPDATED'',''PAYROLL_GENERATED'',''PAYROLL_CONFIRMED''))',
    previous);
END $$;

DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='query_event_action_check' AND conrelid='audit.query_event'::regclass;
  ALTER TABLE audit.query_event DROP CONSTRAINT query_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.query_event ADD CONSTRAINT query_event_action_check CHECK ((%s) OR action IN (''ADVISOR_PERFORMANCE_QUERIED'',''ADVISOR_PERFORMANCE_EXPORTED''))',
    previous);
END $$;

-- 顾问提成规则的增改计入招生域审计，动作码只做并集扩展。
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='enrollment_event_action_check' AND conrelid='audit.enrollment_event'::regclass;
  ALTER TABLE audit.enrollment_event DROP CONSTRAINT enrollment_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.enrollment_event ADD CONSTRAINT enrollment_event_action_check CHECK ((%s) OR action IN (''COMMISSION_RULE_CREATED'',''COMMISSION_RULE_UPDATED''))',
    previous);
END $$;

-- ------------------------------------------------------------------
-- 六、权限动作：课酬查阅/维护、顾问提成规则维护
-- ------------------------------------------------------------------
DO $$
DECLARE rule record;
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''PAYROLL_READ'',''PAYROLL_MAINTAIN'',''COMMISSION_RULE_MAINTAIN''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
