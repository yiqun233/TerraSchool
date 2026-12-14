-- 第八批 W1 报名变更：报名更正、退班、延期与自选课一次性报价。
-- 只新增本批需要的列、表、幂等种类、审计动作与权限动作；既有迁移不改。

-- 一、报名主表：补业务报名日期、备注与自选课报价关联；自选课报价路径允许价格版本为空。
ALTER TABLE enrollment.enrollment ADD COLUMN enrolled_on date;
ALTER TABLE enrollment.enrollment ADD COLUMN remark varchar(500);
ALTER TABLE enrollment.enrollment ADD COLUMN custom_quote_id uuid;
ALTER TABLE enrollment.enrollment ALTER COLUMN price_version_id DROP NOT NULL;
-- 历史报名回填：以建单时间换算业务时区日期，作为当时的报名日期。
-- enrollment 是 ENABLE + FORCE ROW LEVEL SECURITY，迁移连接没有 app.tenant_id 时
-- 策略对 owner 同样过滤，回填会命中 0 行并让下面的 SET NOT NULL 报 23502。
-- 与 V113/V114/V115 一致：回填期间临时关掉 FORCE，立即恢复。
ALTER TABLE enrollment.enrollment NO FORCE ROW LEVEL SECURITY;
UPDATE enrollment.enrollment
   SET enrolled_on=(created_at AT TIME ZONE 'Asia/Shanghai')::date
 WHERE enrolled_on IS NULL;
ALTER TABLE enrollment.enrollment FORCE ROW LEVEL SECURITY;
ALTER TABLE enrollment.enrollment ALTER COLUMN enrolled_on SET NOT NULL;
-- 报表与历史导入等未显式给报名日期的写入按业务时区当天兜底，正式报名路径始终显式传入。
ALTER TABLE enrollment.enrollment
  ALTER COLUMN enrolled_on SET DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Shanghai')::date;
ALTER TABLE enrollment.enrollment ADD CONSTRAINT enrollment_remark_check
  CHECK(remark IS NULL OR length(trim(remark)) > 0);
COMMENT ON COLUMN enrollment.enrollment.enrolled_on IS '报名业务日期（Asia/Shanghai），更正时仅在无资金与教务事实时允许改。';
COMMENT ON COLUMN enrollment.enrollment.remark IS '报名备注，报名更正允许修改。';
COMMENT ON COLUMN enrollment.enrollment.custom_quote_id IS '自选课一次性报价来源；该路径下 price_version_id 为空。';

-- 二、报名更正：留原因、操作人、前后版本与变更项，金额与优惠不在更正范围。
CREATE TABLE enrollment.enrollment_change (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  previous_version bigint NOT NULL CHECK(previous_version >= 0),
  reason varchar(200) NOT NULL CHECK(length(trim(reason)) > 0),
  changes jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
COMMENT ON TABLE enrollment.enrollment_change IS '报名更正记录：白名单字段更正留操作人、原因与变更项，金额与优惠一律不改。';
COMMENT ON COLUMN enrollment.enrollment_change.changes IS '本次更正的白名单字段与前后值（jsonb）。';
CREATE INDEX enrollment_change_enrollment ON enrollment.enrollment_change(tenant_id,enrollment_id,created_at DESC);
ALTER TABLE enrollment.enrollment_change ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.enrollment_change FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.enrollment_change USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON enrollment.enrollment_change TO ts_app;

-- 三、退班申请与执行：结束在班关系，建议退费按既有退课时单价口径，不自动退款。
-- 与 teaching.class_withdrawal 分工：本表按整条报名退班（含建议退费与审批），teaching 表按单个班级退出。
CREATE TABLE enrollment.class_withdrawal (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  class_id uuid NOT NULL,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  reason varchar(200) NOT NULL CHECK(length(trim(reason)) > 0),
  effective_on date NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'PENDING'
    CHECK(status IN ('PENDING','APPROVED','EXECUTED','REJECTED','CANCELED')),
  approval_id uuid,
  remaining_hours numeric(10,2) NOT NULL CHECK(remaining_hours >= 0),
  suggested_refund numeric(14,2) NOT NULL CHECK(suggested_refund >= 0),
  requested_by uuid NOT NULL,
  executed_by uuid,
  executed_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0 CHECK(version >= 0),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id),
  CHECK(status <> 'EXECUTED' OR executed_at IS NOT NULL),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
  FOREIGN KEY(tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY(tenant_id,approval_id) REFERENCES approval.request(tenant_id,id)
);
COMMENT ON TABLE enrollment.class_withdrawal IS '退班申请与执行：有资金事实必须带审批；执行只结束在班关系并按既有退费链提示，不自动退款。';
COMMENT ON COLUMN enrollment.class_withdrawal.remaining_hours IS '申请时的剩余课时 = 总课时 − 已退课时。';
COMMENT ON COLUMN enrollment.class_withdrawal.suggested_refund IS '建议退费金额（净应收单价 × 剩余课时），仅提示，不自动退款。';
CREATE UNIQUE INDEX class_withdrawal_open ON enrollment.class_withdrawal(tenant_id,enrollment_id,class_id) WHERE status IN ('PENDING','APPROVED');
CREATE INDEX class_withdrawal_enrollment ON enrollment.class_withdrawal(tenant_id,enrollment_id,created_at DESC);
ALTER TABLE enrollment.class_withdrawal ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.class_withdrawal FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.class_withdrawal USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.class_withdrawal TO ts_app;

-- 四、延期申请：同一报名同时只允许一条在途，应用时校验审批并只改有效期。
CREATE TABLE enrollment.deferral_request (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  reason varchar(200),
  current_valid_until date NOT NULL,
  requested_valid_until date NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'PENDING'
    CHECK(status IN ('PENDING','APPROVED','APPLIED','REJECTED','CANCELED')),
  approval_id uuid,
  requested_by uuid NOT NULL,
  applied_by uuid,
  applied_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0 CHECK(version >= 0),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id),
  CHECK(requested_valid_until > current_valid_until),
  CHECK(status <> 'APPLIED' OR applied_at IS NOT NULL),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
  FOREIGN KEY(tenant_id,approval_id) REFERENCES approval.request(tenant_id,id)
);
COMMENT ON TABLE enrollment.deferral_request IS '报名延期申请：按当前有效期顺延，同报名只允许一条在途，应用时消费审批且不改金额。';
CREATE UNIQUE INDEX deferral_request_open ON enrollment.deferral_request(tenant_id,enrollment_id) WHERE status IN ('PENDING','APPROVED');
CREATE INDEX deferral_request_enrollment ON enrollment.deferral_request(tenant_id,enrollment_id,created_at DESC);
ALTER TABLE enrollment.deferral_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.deferral_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.deferral_request USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.deferral_request TO ts_app;

-- 五、自选课一次性报价：先报价后报名，金额必须等于课时 × 单价，只允许本校课程。
CREATE TABLE enrollment.custom_quote (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  student_id uuid NOT NULL,
  curriculum_id uuid NOT NULL,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  hours numeric(10,2) NOT NULL CHECK(hours > 0 AND hours <= 2000),
  unit_price numeric(14,2) NOT NULL CHECK(unit_price > 0),
  amount numeric(14,2) NOT NULL CHECK(amount > 0),
  reason varchar(200) NOT NULL CHECK(length(trim(reason)) > 0),
  status varchar(16) NOT NULL DEFAULT 'DRAFT'
    CHECK(status IN ('DRAFT','CONFIRMED','ENROLLED','CANCELED')),
  approved_by uuid,
  confirmed_at timestamptz,
  enrollment_id uuid,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0 CHECK(version >= 0),
  CHECK(amount = round(hours * unit_price, 2)),
  CHECK(status IN ('DRAFT','CANCELED') OR confirmed_at IS NOT NULL),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id),
  FOREIGN KEY(tenant_id,curriculum_id) REFERENCES product.curriculum(tenant_id,id),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
COMMENT ON TABLE enrollment.custom_quote IS '自选课一次性报价：课时 1–2000、单价大于零、金额=课时×单价；确认后才可用于报名。';
COMMENT ON COLUMN enrollment.custom_quote.amount IS '一次性报价金额，等于课时 × 单价（两位小数），不接受调用方另传。';
CREATE UNIQUE INDEX custom_quote_enrollment ON enrollment.custom_quote(enrollment_id) WHERE enrollment_id IS NOT NULL;
CREATE INDEX custom_quote_student ON enrollment.custom_quote(tenant_id,school_id,student_id,created_at DESC);
ALTER TABLE enrollment.custom_quote ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.custom_quote FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.custom_quote USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.custom_quote TO ts_app;

-- 六、报名与自选课报价的双向关联：价格版本与自选课报价二选一。
ALTER TABLE enrollment.enrollment ADD CONSTRAINT enrollment_custom_quote_fk
  FOREIGN KEY(tenant_id,custom_quote_id) REFERENCES enrollment.custom_quote(tenant_id,id);
ALTER TABLE enrollment.enrollment ADD CONSTRAINT enrollment_price_source_check
  CHECK(price_version_id IS NOT NULL OR custom_quote_id IS NOT NULL);
CREATE UNIQUE INDEX enrollment_custom_quote ON enrollment.enrollment(custom_quote_id) WHERE custom_quote_id IS NOT NULL;

-- 七、幂等请求种类：原列宽 20 不满足本批种类，扩到 40 并并集新增取值。
ALTER TABLE enrollment.creation_request ALTER COLUMN kind TYPE varchar(40);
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
    EXECUTE format('ALTER TABLE enrollment.creation_request ADD CONSTRAINT %I CHECK ((%s) OR kind IN (''ENROLLMENT_CORRECTION'',''CLASS_WITHDRAWAL'',''CLASS_WITHDRAWAL_EXECUTE'',''DEFERRAL_REQUEST'',''DEFERRAL_APPLY'',''CUSTOM_QUOTE'',''CUSTOM_QUOTE_CONFIRM''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 八、报名审计：更正、退班、延期与自选课报价动作。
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
    EXECUTE format('ALTER TABLE audit.enrollment_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''ENROLLMENT_CORRECTED'',''WITHDRAWAL_REQUESTED'',''WITHDRAWAL_APPROVED'',''WITHDRAWAL_EXECUTED'',''DEFERRAL_REQUESTED'',''DEFERRAL_APPLIED'',''CUSTOM_QUOTE_CREATED'',''CUSTOM_QUOTE_CONFIRMED'',''CUSTOM_QUOTE_ENROLLED''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 九、权限动作：报名更正、退班、延期与自选课报价。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target, c.conname,
      pg_get_expr(c.conbin, c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid, c.conname) IN (
      ('identity.role_action'::regclass, 'role_action_action_check'),
      ('identity.account_permission'::regclass, 'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rule.target, rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''ENROLLMENT_CORRECT'',''ENROLLMENT_WITHDRAW'',''ENROLLMENT_DEFER'',''ENROLLMENT_CUSTOM_QUOTE''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
