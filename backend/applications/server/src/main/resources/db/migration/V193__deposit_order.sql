-- 招生 B09-01：独立定金单。定金先挂客户，抵扣时关联正式报名；只做到期提醒，不自动作废。
CREATE TABLE admissions.deposit_order (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  amount numeric(14,2) NOT NULL CHECK (amount > 0),
  method varchar(30) NOT NULL CHECK (length(trim(method)) > 0),
  receipt_no varchar(60),
  paid_at timestamptz NOT NULL,
  expires_at timestamptz,
  status varchar(16) NOT NULL DEFAULT 'HOLD' CHECK (status IN ('HOLD','APPLIED','REFUNDED')),
  enrollment_id uuid,
  note varchar(500),
  -- 幂等键由客户端生成；指纹覆盖业务入参，重放同 request_id 且指纹相同返回原单。
  request_id varchar(80) NOT NULL CHECK (length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  version integer NOT NULL DEFAULT 0 CHECK (version >= 0),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,request_id),
  -- 抵扣后必须有报名，退回定金不关联报名。
  CHECK ((status = 'APPLIED') = (enrollment_id IS NOT NULL)),
  FOREIGN KEY (tenant_id,school_id,customer_id) REFERENCES admissions.customer(tenant_id,school_id,id),
  FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);
COMMENT ON TABLE admissions.deposit_order IS '独立定金单：HOLD 持有、APPLIED 已抵扣报名、REFUNDED 已退回；到期只提醒不自动作废。';
CREATE INDEX deposit_order_expiry ON admissions.deposit_order(tenant_id,school_id,status,expires_at);
CREATE INDEX deposit_order_customer ON admissions.deposit_order(tenant_id,school_id,customer_id,created_at DESC);
CREATE INDEX deposit_order_enrollment ON admissions.deposit_order(tenant_id,school_id,enrollment_id);

ALTER TABLE admissions.deposit_order ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.deposit_order FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.deposit_order USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON admissions.deposit_order TO ts_app;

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
    EXECUTE format('ALTER TABLE audit.enrollment_event ADD CONSTRAINT %I CHECK ((%s) OR action=''DEPOSIT_CREATED'' OR action=''DEPOSIT_APPLIED'' OR action=''DEPOSIT_REFUNDED'')', rule.conname, rule.expression);
  END LOOP;
END $$;
