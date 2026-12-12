-- 第五批 C02-01/C03-01/C06-01/C10-01：班型目录、价格版本校区差异价、商品目录与报名商品、原售价纠错差额。
-- 班型目录承载旧 H_Class_Model 的可用班型、默认容量与结算模式映射；班级与报名引用后不可删。
CREATE TABLE product.class_model (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK(school_kind='SCHOOL'),
  code varchar(20) NOT NULL CHECK(length(trim(code))>0),
  name varchar(50) NOT NULL CHECK(length(trim(name))>0),
  -- 0 表示尚未配置默认容量：进班必须显式填写，不能用目录默认值兜底。
  default_capacity integer NOT NULL DEFAULT 0 CHECK(default_capacity BETWEEN 0 AND 1000),
  settlement_mode smallint NOT NULL CHECK(settlement_mode BETWEEN 0 AND 5),
  active boolean NOT NULL DEFAULT true,
  memo varchar(200) NOT NULL DEFAULT '',
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,school_id,code),
  FOREIGN KEY(tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind)
);
COMMENT ON TABLE product.class_model IS '班型目录：按学校维护班型名称、默认容量与结算模式映射（旧 H_Class_Model）。';
CREATE INDEX class_model_school ON product.class_model(tenant_id,school_id,active,code);
ALTER TABLE product.class_model ENABLE ROW LEVEL SECURITY;
ALTER TABLE product.class_model FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON product.class_model USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE,DELETE ON product.class_model TO ts_app;

-- 旧值导入：为既有学校铺六级班型。容量 0 表示旧库没有可确认的默认人数；一对一/一对四/一对八沿用系统既定容量。
INSERT INTO product.class_model(tenant_id,school_id,code,name,default_capacity,settlement_mode,memo)
SELECT u.tenant_id,u.id,v.code,v.name,v.capacity,v.mode,v.memo
FROM organization.unit u
CROSS JOIN (VALUES
  ('VIP','VIP 班',0,1,'旧系统班型，默认映射结算模式 1'),
  ('LARGE','大班',0,2,'旧系统班型，默认映射结算模式 2'),
  ('NORMAL','普通班',0,2,'旧系统班型，默认映射结算模式 2'),
  ('ONE_ON_ONE','一对一',1,1,'系统班型，默认容量 1'),
  ('ONE_TO_FOUR','一对四',4,2,'系统班型，默认容量 4'),
  ('ONE_TO_EIGHT','一对八',8,2,'系统班型，默认容量 8')
) AS v(code,name,capacity,mode,memo)
WHERE u.kind='SCHOOL'
  AND NOT EXISTS (SELECT 1 FROM product.class_model m WHERE m.tenant_id=u.tenant_id AND m.school_id=u.id AND m.code=v.code);

-- 价格版本校区差异价：旧 H_Curricula_Price_School 的“价格适用学校”语义落到同一价格版本按校区覆盖课程/课时/金额。
CREATE TABLE product.price_campus (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  price_version_id uuid NOT NULL,
  campus_id uuid NOT NULL,
  -- 差异价整体覆盖：金额与课时必须同时给出，服务费省略时继承版本基准值。
  price numeric(14,2) NOT NULL CHECK(price > 0),
  hours numeric(10,2) NOT NULL CHECK(hours > 0),
  service_fee numeric(14,2) CHECK(service_fee IS NULL OR service_fee >= 0),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,price_version_id,campus_id),
  CHECK(price >= coalesce(service_fee,0)),
  FOREIGN KEY(tenant_id,price_version_id) REFERENCES product.price_version(tenant_id,id) ON DELETE CASCADE,
  FOREIGN KEY(tenant_id,campus_id) REFERENCES organization.unit(tenant_id,id)
);
COMMENT ON TABLE product.price_campus IS '价格版本校区差异价：草稿可改，发布时冻结为快照；报名按本校快照取价。';
CREATE INDEX price_campus_version ON product.price_campus(tenant_id,price_version_id,campus_id);
ALTER TABLE product.price_campus ENABLE ROW LEVEL SECURITY;
ALTER TABLE product.price_campus FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON product.price_campus USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE,DELETE ON product.price_campus TO ts_app;

CREATE TABLE product.price_campus_course (
  tenant_id uuid NOT NULL,
  price_campus_id uuid NOT NULL,
  position integer NOT NULL CHECK(position > 0),
  curriculum_id uuid NOT NULL,
  curriculum_name varchar(100) NOT NULL,
  hours numeric(10,2) NOT NULL CHECK(hours > 0),
  amount numeric(14,2) NOT NULL CHECK(amount >= 0),
  PRIMARY KEY(price_campus_id,position),
  UNIQUE(price_campus_id,curriculum_id),
  FOREIGN KEY(tenant_id,price_campus_id) REFERENCES product.price_campus(tenant_id,id) ON DELETE CASCADE
);
CREATE INDEX price_campus_course_curriculum ON product.price_campus_course(tenant_id,price_campus_id,position);
ALTER TABLE product.price_campus_course ENABLE ROW LEVEL SECURITY;
ALTER TABLE product.price_campus_course FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON product.price_campus_course USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE,DELETE ON product.price_campus_course TO ts_app;

-- 发布冻结：报名只读快照表，草稿变更不回写已发布版本。
CREATE TABLE product.price_campus_snapshot (
  tenant_id uuid NOT NULL,
  price_version_id uuid NOT NULL,
  school_id uuid NOT NULL,
  campus_id uuid NOT NULL,
  price numeric(14,2) NOT NULL CHECK(price > 0),
  hours numeric(10,2) NOT NULL CHECK(hours > 0),
  service_fee numeric(14,2) NOT NULL DEFAULT 0 CHECK(service_fee >= 0),
  published_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(price_version_id,campus_id),
  CHECK(price >= service_fee),
  FOREIGN KEY(tenant_id,price_version_id) REFERENCES product.price_version(tenant_id,id) ON DELETE CASCADE
);
CREATE TABLE product.price_campus_course_snapshot (
  tenant_id uuid NOT NULL,
  price_version_id uuid NOT NULL,
  campus_id uuid NOT NULL,
  position integer NOT NULL CHECK(position > 0),
  curriculum_id uuid NOT NULL,
  curriculum_name varchar(100) NOT NULL,
  hours numeric(10,2) NOT NULL CHECK(hours > 0),
  amount numeric(14,2) NOT NULL CHECK(amount >= 0),
  PRIMARY KEY(price_version_id,campus_id,position),
  FOREIGN KEY(price_version_id,campus_id) REFERENCES product.price_campus_snapshot(price_version_id,campus_id) ON DELETE CASCADE
);
ALTER TABLE product.price_campus_snapshot ENABLE ROW LEVEL SECURITY;
ALTER TABLE product.price_campus_snapshot FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON product.price_campus_snapshot USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE,DELETE ON product.price_campus_snapshot TO ts_app;
ALTER TABLE product.price_campus_course_snapshot ENABLE ROW LEVEL SECURITY;
ALTER TABLE product.price_campus_course_snapshot FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON product.price_campus_course_snapshot USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE,DELETE ON product.price_campus_course_snapshot TO ts_app;

-- 独立商品目录：教材等实物与服务类商品，收费不并入服务费总额。
CREATE TABLE product.goods (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK(school_kind='SCHOOL'),
  code varchar(20) NOT NULL CHECK(length(trim(code))>0),
  name varchar(100) NOT NULL CHECK(length(trim(name))>0),
  kind varchar(16) NOT NULL CHECK(kind IN ('MATERIAL','SERVICE')),
  unit_price numeric(14,2) NOT NULL CHECK(unit_price >= 0),
  refundable boolean NOT NULL DEFAULT true,
  refund_note varchar(200) NOT NULL DEFAULT '',
  active boolean NOT NULL DEFAULT true,
  memo varchar(200) NOT NULL DEFAULT '',
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,school_id,code),
  FOREIGN KEY(tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind)
);
COMMENT ON TABLE product.goods IS '商品目录：教材等实物与服务类商品，含单价、可退规则与状态。';
CREATE INDEX goods_school ON product.goods(tenant_id,school_id,active);
ALTER TABLE product.goods ENABLE ROW LEVEL SECURITY;
ALTER TABLE product.goods FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON product.goods USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE,DELETE ON product.goods TO ts_app;

-- 报名商品明细：名称与单价在加购时冻结；按项目收款、退款与消费分别留痕，不并入服务费总额。
CREATE TABLE enrollment.goods_item (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  enrollment_id uuid NOT NULL,
  goods_id uuid NOT NULL,
  goods_code varchar(20) NOT NULL,
  name varchar(100) NOT NULL CHECK(length(trim(name))>0),
  kind varchar(16) NOT NULL CHECK(kind IN ('MATERIAL','SERVICE')),
  unit_price numeric(14,2) NOT NULL CHECK(unit_price >= 0),
  quantity integer NOT NULL CHECK(quantity BETWEEN 1 AND 999),
  amount numeric(14,2) NOT NULL CHECK(amount >= 0),
  refundable boolean NOT NULL DEFAULT true,
  refund_note varchar(200) NOT NULL DEFAULT '',
  paid_amount numeric(14,2) NOT NULL DEFAULT 0 CHECK(paid_amount >= 0),
  refunded_amount numeric(14,2) NOT NULL DEFAULT 0 CHECK(refunded_amount >= 0),
  consumed_amount numeric(14,2) NOT NULL DEFAULT 0 CHECK(consumed_amount >= 0),
  status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE','CLOSED')),
  memo varchar(200) NOT NULL DEFAULT '',
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version integer NOT NULL DEFAULT 0 CHECK(version >= 0),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,enrollment_id,id),
  UNIQUE(tenant_id,created_by,request_id),
  CHECK(refunded_amount <= amount),
  CHECK(refunded_amount <= paid_amount),
  CHECK(consumed_amount + refunded_amount <= amount),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
COMMENT ON TABLE enrollment.goods_item IS '报名商品明细：加购冻结名称与单价，收款、退款、消费分别受限且只追加。';
CREATE INDEX goods_item_enrollment ON enrollment.goods_item(tenant_id,enrollment_id,created_at);
ALTER TABLE enrollment.goods_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.goods_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.goods_item USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.goods_item TO ts_app;

CREATE TABLE enrollment.goods_payment (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  enrollment_id uuid NOT NULL,
  goods_item_id uuid NOT NULL,
  amount numeric(14,2) NOT NULL CHECK(amount > 0),
  paid_on date NOT NULL,
  memo varchar(200) NOT NULL DEFAULT '',
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,created_by,request_id),
  FOREIGN KEY(tenant_id,enrollment_id,goods_item_id) REFERENCES enrollment.goods_item(tenant_id,enrollment_id,id)
);
COMMENT ON TABLE enrollment.goods_payment IS '商品按项目收款：只记录该项目已收金额，不改变报名净应收。';
CREATE INDEX goods_payment_item ON enrollment.goods_payment(tenant_id,goods_item_id,paid_on);
ALTER TABLE enrollment.goods_payment ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.goods_payment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.goods_payment USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON enrollment.goods_payment TO ts_app;

-- 商品退款：只退已收金额，单独留痕；退费受财务锁月约束。
CREATE TABLE enrollment.goods_refund (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  enrollment_id uuid NOT NULL,
  goods_item_id uuid NOT NULL,
  amount numeric(14,2) NOT NULL CHECK(amount > 0),
  refunded_on date NOT NULL,
  reason varchar(200) NOT NULL CHECK(length(trim(reason)) > 0),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,created_by,request_id),
  FOREIGN KEY(tenant_id,enrollment_id,goods_item_id) REFERENCES enrollment.goods_item(tenant_id,enrollment_id,id)
);
COMMENT ON TABLE enrollment.goods_refund IS '商品按项目退款：只退项目已收金额，不动报名净应收。';
CREATE INDEX goods_refund_item ON enrollment.goods_refund(tenant_id,goods_item_id,refunded_on);
ALTER TABLE enrollment.goods_refund ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.goods_refund FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.goods_refund USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON enrollment.goods_refund TO ts_app;

-- 商品消费沿用 V215 服务费消费口径：登记待审、独立审核通过才计入项目已消费金额。
CREATE TABLE enrollment.goods_consumption (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  enrollment_id uuid NOT NULL,
  goods_item_id uuid NOT NULL,
  amount numeric(14,2) NOT NULL CHECK(amount > 0),
  consumed_on date NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','APPROVED','REJECTED')),
  memo varchar(200),
  review_reason varchar(200),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  reviewed_by uuid,
  reviewed_at timestamptz,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  version integer NOT NULL DEFAULT 0 CHECK(version >= 0),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,created_by,request_id),
  CHECK ((status = 'PENDING') = (reviewed_by IS NULL)),
  CHECK ((status = 'PENDING') = (reviewed_at IS NULL)),
  FOREIGN KEY(tenant_id,enrollment_id,goods_item_id) REFERENCES enrollment.goods_item(tenant_id,enrollment_id,id)
);
COMMENT ON TABLE enrollment.goods_consumption IS '商品消费登记：与服务费消费同一审核口径，审核通过才计入已消费。';
CREATE INDEX goods_consumption_item ON enrollment.goods_consumption(tenant_id,goods_item_id,status);
ALTER TABLE enrollment.goods_consumption ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.goods_consumption FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.goods_consumption USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.goods_consumption TO ts_app;

-- 原售价纠错：记录课程行原价与优惠的前后值与差额，差额回记原报名月的差额台账。
CREATE TABLE enrollment.price_correction (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  course_id uuid NOT NULL,
  previous_amount numeric(14,2) NOT NULL CHECK(previous_amount >= 0),
  corrected_amount numeric(14,2) NOT NULL CHECK(corrected_amount >= 0),
  previous_discount numeric(14,2) NOT NULL DEFAULT 0 CHECK(previous_discount >= 0),
  corrected_discount numeric(14,2) NOT NULL DEFAULT 0 CHECK(corrected_discount >= 0),
  difference_amount numeric(14,2) NOT NULL,
  difference_period varchar(7) NOT NULL,
  reason varchar(200) NOT NULL CHECK(length(trim(reason)) > 0),
  corrected_by uuid NOT NULL,
  corrected_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  version integer NOT NULL DEFAULT 0 CHECK(version >= 0),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,corrected_by,request_id),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
COMMENT ON TABLE enrollment.price_correction IS '报名原售价纠错：留操作人、原因与前后值，差额进差额台账并按原财务月锁月拦截。';
CREATE INDEX price_correction_enrollment ON enrollment.price_correction(tenant_id,enrollment_id,corrected_at DESC);
ALTER TABLE enrollment.price_correction ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.price_correction FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.price_correction USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON enrollment.price_correction TO ts_app;

ALTER TABLE enrollment.enrollment ADD COLUMN campus_price_applied boolean NOT NULL DEFAULT false;
COMMENT ON COLUMN enrollment.enrollment.campus_price_applied IS '报名是否按校区差异价快照取价。';

-- 差额台账新增原售价纠错来源。
ALTER TABLE finance.difference_ledger DROP CONSTRAINT difference_ledger_source_type_check;
ALTER TABLE finance.difference_ledger ADD CONSTRAINT difference_ledger_source_type_check CHECK (source_type IN ('LESSON_CORRECTION','SERVICE_FEE','PRICE_CORRECTION','CLASS_TRANSFER'));

-- 课程与产品审计新增班型、校区差异价与商品动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.product_event'::regclass AND c.conname = 'product_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.product_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.product_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''CLASS_MODEL_CREATED'',''CLASS_MODEL_UPDATED'',''CLASS_MODELS_IMPORTED'',''CLASS_MODEL_DELETED'',''PRICE_CAMPUS_UPDATED'',''GOODS_CREATED'',''GOODS_UPDATED''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 报名审计新增商品与改价动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.enrollment_event'::regclass AND c.conname = 'enrollment_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.enrollment_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.enrollment_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''GOODS_ITEM_ADDED'',''GOODS_PAYMENT_RECORDED'',''GOODS_REFUNDED'',''GOODS_CONSUMPTION_REQUESTED'',''GOODS_CONSUMED'',''GOODS_CONSUMPTION_REJECTED'',''PRICE_CORRECTED''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 课程产品幂等请求新增班型、校区差异价与商品种类。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'product.creation_request'::regclass AND c.conname = 'creation_request_kind_check'
  LOOP
    EXECUTE format('ALTER TABLE product.creation_request DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE product.creation_request ADD CONSTRAINT %I CHECK ((%s) OR kind IN (''CLASS_MODEL'',''CLASS_MODEL_IMPORT'',''PRICE_CAMPUS'',''GOODS''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 报名幂等请求新增商品与改价种类。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'enrollment.creation_request'::regclass AND c.conname = 'creation_request_kind_check'
  LOOP
    EXECUTE format('ALTER TABLE enrollment.creation_request DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE enrollment.creation_request ADD CONSTRAINT %I CHECK ((%s) OR kind IN (''GOODS_ITEM'',''GOODS_PAYMENT'',''GOODS_REFUND'',''GOODS_CONSUMPTION'',''GOODS_CONSUMPTION_REVIEW'',''PRICE_CORRECTION''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 权限动作扩容：商品目录维护与原售价纠错。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''GOODS_MAINTAIN'',''ENROLLMENT_PRICE_CORRECT''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;

-- 班型改由班型目录维护：放开旧的六码硬约束，校验改在服务层按目录判定（目录缺项时回退内置六码）。
ALTER TABLE teaching.class DROP CONSTRAINT IF EXISTS class_class_type_check;
COMMENT ON COLUMN teaching.class.class_type IS '班型编码：取自 product.class_model，旧六码仍可用；校验在服务层按班型目录执行。';
