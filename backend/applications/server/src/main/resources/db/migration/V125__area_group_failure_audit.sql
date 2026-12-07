-- 校区大区分组维护的失败审计动作。
-- 沿用 V117/V118 的做法：从库里读出当前动作约束表达式再 OR 新取值，
-- 避免手抄上百个动作时漏项，也避免今后每加一个动作都要重建全量清单。
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous FROM pg_constraint
    WHERE conname = 'operation_failure_action_check' AND conrelid = 'audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format('ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check CHECK ((%s) OR action IN (''ORGANIZATION_AREA_GROUP_CREATE'', ''ORGANIZATION_AREA_GROUP_UPDATE''))', previous);
END $$;