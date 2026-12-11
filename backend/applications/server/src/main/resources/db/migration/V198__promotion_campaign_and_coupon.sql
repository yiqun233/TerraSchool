-- C07-01 优惠活动与优惠券：活动、券、核销记录与请求幂等账本。
-- 优惠金额仍然落在 enrollment.discount + enrollment.charge 的既有应收事实上，
-- 本迁移只新增规则与核销留痕，不另建一套应收口径。

CREATE TABLE enrollment.promotion_campaign (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  name varchar(120) NOT NULL,
  kind varchar(16) NOT NULL CHECK(kind IN ('PERCENTAGE','FIXED')),
  percent_off numeric(5,2) CHECK(percent_off > 0 AND percent_off <= 100),
  amount_off numeric(14,2) CHECK(amount_off > 0),
  applies_to varchar(16) NOT NULL CHECK(applies_to IN ('TUITION','SERVICE_FEE','ALL')),
  min_receivable numeric(14,2) NOT NULL DEFAULT 0 CHECK(min_receivable >= 0),
  valid_from date NOT NULL,
  valid_to date NOT NULL,
  total_limit integer NOT NULL CHECK(total_limit >= 1),
  used_count integer NOT NULL DEFAULT 0 CHECK(used_count >= 0),
  status varchar(16) NOT NULL DEFAULT 'DRAFT' CHECK(status IN ('DRAFT','ACTIVE','DISABLED')),
  version integer NOT NULL DEFAULT 0,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  -- 名称同校唯一：同一学校内不允许同名活动，跨校可复用。
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,school_id,name),
  UNIQUE(tenant_id,school_id,id),
  CHECK(valid_to >= valid_from),
  CHECK(used_count <= total_limit),
  -- 折扣类型与参数一一对应：百分比只填比例，固定额只填金额。
  CHECK((kind='PERCENTAGE' AND percent_off IS NOT NULL AND amount_off IS NULL)
     OR (kind='FIXED' AND amount_off IS NOT NULL AND percent_off IS NULL)),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);
CREATE INDEX promotion_campaign_school ON enrollment.promotion_campaign(tenant_id,school_id,status);

CREATE TABLE enrollment.promotion_coupon (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  campaign_id uuid NOT NULL,
  school_id uuid NOT NULL,
  -- 兑换码全局唯一：不存在两张券共用一个码，跨机构也不能重复。
  code varchar(32) NOT NULL,
  customer_id uuid,
  status varchar(16) NOT NULL DEFAULT 'ISSUED' CHECK(status IN ('ISSUED','REDEEMED','VOID','EXPIRED')),
  -- 生成券的请求号：同一请求重放时按它回放已发出的码，不重复发券。
  request_id uuid NOT NULL,
  issued_by uuid NOT NULL,
  issued_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  redeemed_at timestamptz,
  redeemed_enrollment_id uuid,
  redeemed_by uuid,
  UNIQUE(code),
  UNIQUE(tenant_id,id),
  CHECK((status='REDEEMED' AND redeemed_at IS NOT NULL AND redeemed_enrollment_id IS NOT NULL)
     OR (status<>'REDEEMED' AND redeemed_at IS NULL AND redeemed_enrollment_id IS NULL)),
  FOREIGN KEY(tenant_id,campaign_id) REFERENCES enrollment.promotion_campaign(tenant_id,id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);
CREATE INDEX promotion_coupon_campaign ON enrollment.promotion_coupon(tenant_id,campaign_id,status);
CREATE INDEX promotion_coupon_request ON enrollment.promotion_coupon(tenant_id,request_id);

CREATE TABLE enrollment.promotion_redemption (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  campaign_id uuid NOT NULL,
  coupon_id uuid,
  enrollment_id uuid NOT NULL,
  discount_id uuid NOT NULL,
  base_amount numeric(14,2) NOT NULL CHECK(base_amount >= 0),
  discount_amount numeric(14,2) NOT NULL CHECK(discount_amount > 0),
  -- 优惠快照：核销当时的规则与计算基数，活动后续修改不影响历史核销。
  rule_snapshot varchar(300) NOT NULL,
  reason varchar(200),
  request_id uuid NOT NULL,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  -- 同一报名同一活动只核销一次；券本身由下面的部分唯一索引保证一次性。
  UNIQUE(tenant_id,enrollment_id,campaign_id),
  FOREIGN KEY(tenant_id,campaign_id) REFERENCES enrollment.promotion_campaign(tenant_id,id),
  FOREIGN KEY(tenant_id,coupon_id) REFERENCES enrollment.promotion_coupon(tenant_id,id),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
  FOREIGN KEY(tenant_id,discount_id) REFERENCES enrollment.discount(tenant_id,id)
);
CREATE UNIQUE INDEX promotion_redemption_coupon ON enrollment.promotion_redemption(tenant_id,coupon_id)
 WHERE coupon_id IS NOT NULL;
CREATE INDEX promotion_redemption_enrollment ON enrollment.promotion_redemption(tenant_id,enrollment_id);

CREATE TABLE enrollment.promotion_request (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  kind varchar(16) NOT NULL CHECK(kind IN ('CREATE','UPDATE','COUPON_ISSUE','REDEEM')),
  resource_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint)=64),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,actor_id,request_id)
);

ALTER TABLE enrollment.promotion_campaign ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.promotion_campaign FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.promotion_campaign
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE enrollment.promotion_coupon ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.promotion_coupon FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.promotion_coupon
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE enrollment.promotion_redemption ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.promotion_redemption FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.promotion_redemption
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE enrollment.promotion_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.promotion_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.promotion_request
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE ON enrollment.promotion_campaign TO ts_app;
GRANT SELECT,INSERT,UPDATE ON enrollment.promotion_coupon TO ts_app;
GRANT SELECT,INSERT ON enrollment.promotion_redemption TO ts_app;
GRANT SELECT,INSERT ON enrollment.promotion_request TO ts_app;

-- 优惠核销也要落一条 enrollment.discount 事实，动作码在既有 CHECK 上追加。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
      FROM pg_constraint c
     WHERE c.conrelid='enrollment.discount'::regclass
       AND c.contype='c'
       AND pg_get_expr(c.conbin,c.conrelid) LIKE '%SERVICE_FEE_REDUCTION%'
  LOOP
    EXECUTE format('ALTER TABLE enrollment.discount DROP CONSTRAINT %I',rule.conname);
    EXECUTE format(
      'ALTER TABLE enrollment.discount ADD CONSTRAINT %I CHECK ((%s) OR action=''PROMOTION'')',
      rule.conname, rule.expression);
  END LOOP;
END $$;

-- 审计动作：活动维护、券发放与核销。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
      FROM pg_constraint c
     WHERE c.conrelid='audit.enrollment_event'::regclass
       AND c.conname='enrollment_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.enrollment_event DROP CONSTRAINT %I',rule.conname);
    EXECUTE format(
      'ALTER TABLE audit.enrollment_event ADD CONSTRAINT %I CHECK ((%s) OR action IN
       (''PROMOTION_CREATED'',''PROMOTION_UPDATED'',''COUPON_ISSUED'',''PROMOTION_REDEEMED''))',
      rule.conname, rule.expression);
  END LOOP;
END $$;

-- 权限动作：优惠活动查看/维护进角色与账号授权的动作 CHECK。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target, c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
      FROM pg_constraint c
     WHERE (c.conrelid,c.conname) IN
       (('identity.role_action'::regclass,'role_action_action_check'),
        ('identity.account_permission'::regclass,'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''PROMOTION_READ'',''PROMOTION_MAINTAIN''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
