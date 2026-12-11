-- D11-02 报名反审核与 E07-01 现金收款冲正。
--
-- 反审核不删除任何事实：只把状态退回待审核，历史审核时间与审核人清空。
-- 现金收款冲正按 DEC-036 生成独立冲正记录与负向流水，原收款保持 CONFIRMED 且金额不变；
-- 冲正期间固定为原收款月份，锁月时由期间闸门拒绝，必须先解锁再冲正。
CREATE TABLE funds.receipt_reversal (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  student_id uuid NOT NULL,
  receipt_id uuid NOT NULL,
  amount numeric(14,2) NOT NULL CHECK (amount > 0),
  reason varchar(500) NOT NULL CHECK (length(trim(reason)) > 0),
  -- 原收款所属财务月份（YYYY-MM），冲正按此月做锁月判断。
  period varchar(7) NOT NULL CHECK (period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
  reversed_by uuid NOT NULL,
  reversed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,receipt_id),
  FOREIGN KEY (tenant_id,receipt_id) REFERENCES funds.receipt(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind)
);
COMMENT ON TABLE funds.receipt_reversal IS '现金收款冲正：一条收款最多一条，原收款不变，靠负向账户流水把余额净额归零。';
CREATE INDEX receipt_reversal_student ON funds.receipt_reversal(tenant_id,student_id,reversed_at DESC);

ALTER TABLE funds.receipt_reversal ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.receipt_reversal FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.receipt_reversal USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.receipt_reversal TO ts_app;

-- 账户分录新增冲正种类；保留既有表达式，避免重建清单漏掉历史动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'funds.account_entry'::regclass AND c.conname = 'account_entry_kind_check'
  LOOP
    EXECUTE format('ALTER TABLE funds.account_entry DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE funds.account_entry ADD CONSTRAINT %I CHECK ((%s) OR kind=''RECEIPT_REVERSAL'')', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 资金幂等请求新增冲正种类。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'funds.creation_request'::regclass AND c.conname = 'creation_request_kind_check'
  LOOP
    EXECUTE format('ALTER TABLE funds.creation_request DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE funds.creation_request ADD CONSTRAINT %I CHECK ((%s) OR kind=''RECEIPT_REVERSAL'')', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 报名幂等请求新增反审核种类。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'enrollment.creation_request'::regclass AND c.conname = 'creation_request_kind_check'
  LOOP
    EXECUTE format('ALTER TABLE enrollment.creation_request DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE enrollment.creation_request ADD CONSTRAINT %I CHECK ((%s) OR kind=''ENROLLMENT_UNAPPROVE'')', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 资金审计新增收款冲正动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.funds_event'::regclass AND c.conname = 'funds_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.funds_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.funds_event ADD CONSTRAINT %I CHECK ((%s) OR action=''RECEIPT_REVERSED'')', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 报名审计新增反审核动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.enrollment_event'::regclass AND c.conname = 'enrollment_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.enrollment_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.enrollment_event ADD CONSTRAINT %I CHECK ((%s) OR action=''ENROLLMENT_UNAPPROVED'')', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 新增动作码同时进入角色授权与账号授权两处 CHECK。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''ENROLLMENT_UNAPPROVE'',''RECEIPT_REVERSE''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
