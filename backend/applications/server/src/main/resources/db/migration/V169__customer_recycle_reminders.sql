ALTER TABLE admissions.customer_recycle_policy
  ADD COLUMN reminder_days integer NOT NULL DEFAULT 2
    CHECK (reminder_days BETWEEN 0 AND 30);

COMMENT ON COLUMN admissions.customer_recycle_policy.reminder_days IS
  '回收条件满足前发送站内提醒的提前天数；0 表示关闭提醒。';

-- 自动任务发出的提醒没有自然人发起者，审计中保留 NULL，避免借用某个员工身份。
ALTER TABLE audit.business_notification_event
  ALTER COLUMN actor_id DROP NOT NULL;

-- 本轮前置的学员转化策略已有审计动作；在扩展认领审计约束时一并纳入。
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
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR action=''CONVERSION_POLICY_UPDATED'')',
        constraint_row.conname,constraint_row.expression);
    ELSE
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR (action=''CONVERSION_POLICY_UPDATED'' AND request_id IS NOT NULL))',
        constraint_row.conname,constraint_row.expression);
    END IF;
  END LOOP;
END $$;
