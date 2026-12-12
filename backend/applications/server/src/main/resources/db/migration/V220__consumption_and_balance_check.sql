-- 学员消费明细与资金课时对账：只补审计动作与一个只读报表用索引，不新建业务表。
-- 消费报表与对账报表都是只读聚合，写入口径不变，因此不引入新的业务状态。

-- 差额台账按报名聚合（对账报表按报名字段汇总已批准差额），既有索引只覆盖按校区+期间查询，
-- 这里补一条按报名的部分索引，避免对账时全表扫 finance.difference_ledger。
CREATE INDEX difference_ledger_enrollment ON finance.difference_ledger(tenant_id,enrollment_id)
  WHERE enrollment_id IS NOT NULL AND status = 'APPROVED';

-- 审计动作清单在既有 CHECK 上追加，避免重建整条清单漏掉历史动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.teaching_event'::regclass AND c.conname = 'teaching_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.teaching_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT %I CHECK ((%s) OR action=''CONSUMPTION_EXPORTED'' OR action=''CONSUMPTION_SUMMARY_EXPORTED'')', rule.conname, rule.expression);
  END LOOP;
END $$;

DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.funds_event'::regclass AND c.conname = 'funds_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.funds_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.funds_event ADD CONSTRAINT %I CHECK ((%s) OR action=''BALANCE_CHECK_EXPORTED'')', rule.conname, rule.expression);
  END LOOP;
END $$;
