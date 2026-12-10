-- 招生①：客户类型、签约与在读状态（旧系统「标记客户类型」「更新签约&在读状态」）。
-- 客户类型与未签约原因复用学校级可配置字典；签约状态 0..5 为固定业务口径：
-- 0 未签约、1 已签约、2 在读（未续费）、3 已结课、4 预约/定金、5 在读（已续费）。

ALTER TABLE admissions.customer
  ADD COLUMN customer_type_code varchar(40),
  ADD COLUMN student_status smallint NOT NULL DEFAULT 0
    CHECK (student_status BETWEEN 0 AND 5),
  ADD COLUMN no_sign_reason_code varchar(40),
  ADD COLUMN student_status_changed_at timestamptz,
  ADD COLUMN student_status_changed_by uuid;
COMMENT ON COLUMN admissions.customer.customer_type_code IS
  '客户类型字典项代码（CUSTOMER_TYPE）；空表示未标记。';
COMMENT ON COLUMN admissions.customer.student_status IS
  '签约与在读状态：0 未签约、1 已签约、2 在读（未续费）、3 已结课、4 预约/定金、5 在读（已续费）。';
COMMENT ON COLUMN admissions.customer.no_sign_reason_code IS
  '未签约原因字典项代码（CUSTOMER_NO_SIGN_REASON）；仅未签约状态填写。';
COMMENT ON COLUMN admissions.customer.student_status_changed_at IS
  '最近一次签约与在读状态变更时间；新建客户为空。';
COMMENT ON COLUMN admissions.customer.student_status_changed_by IS
  '最近一次签约与在读状态变更人；新建客户为空。';
CREATE INDEX customer_profile_status
  ON admissions.customer(tenant_id,school_id,student_status,customer_type_code);
GRANT UPDATE (customer_type_code,student_status,no_sign_reason_code,student_status_changed_at,student_status_changed_by,version)
  ON admissions.customer TO ts_app;

-- 成功修改客户资料写入客户审计动作；动态追加现有约束表达式，避免重抄整份动作清单。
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
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR action=''PROFILE_UPDATED'')',
        constraint_row.conname,constraint_row.expression);
    ELSE
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR (action=''PROFILE_UPDATED'' AND customer_id IS NOT NULL))',
        constraint_row.conname,constraint_row.expression);
    END IF;
  END LOOP;
END $$;
