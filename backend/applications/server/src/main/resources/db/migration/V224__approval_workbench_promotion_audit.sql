-- 审批与办公 P0（L02-01/L07-01/L12-01）：
-- 1) 审批类型 PROMOTION_REDEMPTION：优惠活动/券核销可走通用审批流；
-- 2) 优惠审批规则表：阈值与「指定类型」（券核销、活动核销）触发审批；
-- 3) 审批单读取状态：工作台的未读角标与已读上报；
-- 4) 审计动作扩展：优惠规则维护与导出；
-- 5) 权限动作 APPROVAL_AUDIT：全量审批单与审批审计查询/导出。

-- 优惠核销审批：动作目录和规则表都允许新的固定审批类型。
ALTER TABLE approval.policy DROP CONSTRAINT policy_action_check;
ALTER TABLE approval.policy ADD CHECK(action IN (
  'REFUND_HOURS','CASH_REFUND','ENROLLMENT_DISCOUNT','SERVICE_FEE_REFUND','SERVICE_FEE_REVERSAL',
  'ENROLLMENT_TRANSFER','ENROLLMENT_WITHDRAWAL','ENROLLMENT_DEFER','ENROLLMENT_REDUCTION',
  'SERVICE_FEE_REDUCTION','PROMOTION_REDEMPTION'
));
ALTER TABLE approval.request DROP CONSTRAINT request_action_check;
ALTER TABLE approval.request ADD CHECK(action IN (
  'REFUND_HOURS','CASH_REFUND','ENROLLMENT_DISCOUNT','SERVICE_FEE_REFUND','SERVICE_FEE_REVERSAL',
  'ENROLLMENT_TRANSFER','ENROLLMENT_WITHDRAWAL','ENROLLMENT_DEFER','ENROLLMENT_REDUCTION',
  'SERVICE_FEE_REDUCTION','PROMOTION_REDEMPTION'
));

-- 审批单携带优惠上下文：活动与券码，核销时按绑定关系校验，避免张冠李戴。
ALTER TABLE approval.request ADD COLUMN promotion_id uuid;
ALTER TABLE approval.request ADD COLUMN coupon_code varchar(40);
CREATE INDEX approval_request_promotion ON approval.request(tenant_id,promotion_id)
  WHERE promotion_id IS NOT NULL;

-- 每个学校一条优惠审批规则；阈值 0 表示全部核销都要审批。
CREATE TABLE approval.promotion_rule (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK(school_kind='SCHOOL'),
  min_discount_amount numeric(14,2) NOT NULL DEFAULT 0 CHECK(min_discount_amount >= 0),
  require_coupon boolean NOT NULL DEFAULT false,
  require_campaign boolean NOT NULL DEFAULT false,
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 1,
  updated_at timestamptz NOT NULL DEFAULT current_timestamp,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,school_id),
  FOREIGN KEY(tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind)
);

-- 审批单已读：仅记录「谁在何时读过哪张单」，不改变审批状态。
CREATE TABLE approval.request_read (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  request_id uuid NOT NULL,
  account_id uuid NOT NULL,
  read_at timestamptz NOT NULL DEFAULT current_timestamp,
  PRIMARY KEY(tenant_id,request_id,account_id),
  FOREIGN KEY(tenant_id,request_id) REFERENCES approval.request(tenant_id,id) ON DELETE CASCADE,
  FOREIGN KEY(tenant_id,account_id) REFERENCES identity.account(tenant_id,id)
);
CREATE INDEX approval_request_read_account ON approval.request_read(tenant_id,account_id,read_at);

-- 审计动作：优惠审批规则维护与审批查询导出。
ALTER TABLE audit.approval_event DROP CONSTRAINT approval_event_action_check;
ALTER TABLE audit.approval_event ADD CHECK(action IN (
  'POLICY_UPDATED','REQUESTED','APPROVED','REJECTED','CONSUMED','WITHDRAWN','EXPIRED',
  'APPROVER_REASSIGNED','PROMOTION_RULE_UPDATED','EXPORTED'
));

ALTER TABLE approval.promotion_rule ENABLE ROW LEVEL SECURITY;
ALTER TABLE approval.promotion_rule FORCE ROW LEVEL SECURITY;
CREATE POLICY promotion_rule_tenant_scope ON approval.promotion_rule
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE approval.request_read ENABLE ROW LEVEL SECURITY;
ALTER TABLE approval.request_read FORCE ROW LEVEL SECURITY;
CREATE POLICY request_read_tenant_scope ON approval.request_read
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE ON approval.promotion_rule TO ts_app;
GRANT SELECT,INSERT,UPDATE ON approval.request_read TO ts_app;
-- 全量审批单与审计查询需要读审批审计表；此前只有 INSERT 授权。
GRANT SELECT ON audit.approval_event TO ts_app;

-- 新增审批审计查询/导出动作；只对旧表达式做并集，不改动已有动作。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''APPROVAL_AUDIT''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
