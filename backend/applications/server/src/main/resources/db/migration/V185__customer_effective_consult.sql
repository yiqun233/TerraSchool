-- 招生①：有效咨询口径（DEC-042）的学校级阈值、跟进通话时长与客户首次有效咨询时间。
-- 有效咨询＝跟进结果为「已接通」且通话时长达到本校阈值；客户只记录首次达成时间，不回退。

CREATE TABLE admissions.customer_consult_policy (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind='SCHOOL'),
  effective_seconds integer NOT NULL DEFAULT 30 CHECK (effective_seconds BETWEEN 5 AND 3600),
  version bigint NOT NULL DEFAULT 0,
  updated_by uuid,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,school_id),
  FOREIGN KEY (tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind)
);
COMMENT ON TABLE admissions.customer_consult_policy IS
  '学校级有效咨询阈值（秒）；未配置时按 30 秒判定。';

-- 阈值修改的幂等凭证：同一请求重复提交返回同一结果，换内容提交报冲突。
CREATE TABLE admissions.customer_consult_policy_request (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,actor_id,request_id),
  FOREIGN KEY (tenant_id,school_id)
    REFERENCES admissions.customer_consult_policy(tenant_id,school_id)
);

ALTER TABLE admissions.customer_consult_policy ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.customer_consult_policy FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.customer_consult_policy
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE admissions.customer_consult_policy_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.customer_consult_policy_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.customer_consult_policy_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON admissions.customer_consult_policy TO ts_app;
GRANT SELECT,INSERT ON admissions.customer_consult_policy_request TO ts_app;

ALTER TABLE admissions.customer_followup
  ADD COLUMN duration_seconds integer CHECK (duration_seconds BETWEEN 0 AND 86399);
COMMENT ON COLUMN admissions.customer_followup.duration_seconds IS
  '通话时长（秒）；已接通时填写，未接通与仅备注为空。';

ALTER TABLE admissions.customer
  ADD COLUMN effective_consult_at timestamptz;
COMMENT ON COLUMN admissions.customer.effective_consult_at IS
  '首次达成有效咨询的时间；同一客户只写一次，不回退；旧库有效咨询标志迁移时落此列。';
CREATE INDEX customer_effective_consult
  ON admissions.customer(tenant_id,school_id,effective_consult_at DESC)
  WHERE effective_consult_at IS NOT NULL;
GRANT UPDATE (effective_consult_at) ON admissions.customer TO ts_app;

-- 成功修改阈值写入客户审计动作；沿用既有约束表达式追加，避免重抄整份动作清单。
DO $$
DECLARE constraint_row record;
BEGIN
  FOR constraint_row IN
    SELECT conname,pg_get_expr(conbin,conrelid) AS expression
    FROM pg_constraint
    WHERE conrelid='audit.customer_event'::regclass
      AND conname IN ('customer_event_action_check','customer_event_check')
  LOOP
    EXECUTE format('ALTER TABLE audit.customer_event DROP CONSTRAINT %I',constraint_row.conname);
    IF constraint_row.conname='customer_event_action_check' THEN
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR action=''CONSULT_POLICY_UPDATED'')',
        constraint_row.conname,constraint_row.expression);
    ELSE
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR (action=''CONSULT_POLICY_UPDATED'' AND request_id IS NOT NULL))',
        constraint_row.conname,constraint_row.expression);
    END IF;
  END LOOP;
END $$;

-- 拒绝与失败审计的动作码同步细化，失败清单同样用追加方式扩展。
DO $$
DECLARE constraint_row record;
BEGIN
  FOR constraint_row IN
    SELECT conname,pg_get_expr(conbin,conrelid) AS expression
    FROM pg_constraint
    WHERE conrelid='audit.operation_failure'::regclass
      AND conname='operation_failure_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.operation_failure DROP CONSTRAINT %I',constraint_row.conname);
    EXECUTE format(
      'ALTER TABLE audit.operation_failure ADD CONSTRAINT %I CHECK ((%s) OR action=''CUSTOMER_CONSULT_POLICY_UPDATE'')',
      constraint_row.conname,constraint_row.expression);
  END LOOP;
END $$;
