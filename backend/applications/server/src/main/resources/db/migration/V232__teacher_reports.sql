-- 第七批 J06-01/J09-01/J10-01 教师报表：教师业绩、工作量与每日安排。
-- 报表只读既有课次、考勤、消费、教师活动与休假数据，不新增业务表；
-- 本迁移只扩权限动作与审计动作的取值集合。

-- 一、权限动作：教师报表查看 TEACHER_REPORT_READ、教师报表导出 TEACHER_REPORT_EXPORT。
-- 约束一律“旧表达式并集”，不删已有取值，避免与同批其它流的新动作互相覆盖。
DO $$
DECLARE
  rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,
      c.conname,
      pg_get_expr(c.conbin, c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid, c.conname) IN (
      ('identity.role_action'::regclass, 'role_action_action_check'),
      ('identity.account_permission'::regclass, 'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rule.target, rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''TEACHER_REPORT_READ'',''TEACHER_REPORT_EXPORT''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;

-- 二、报表审计：查询与导出都写 audit.query_event，动作集合补两个取值。
-- 与 V222 一致：先取旧表达式再并集，迁移顺序变化时也不会丢掉先前的动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='query_event_action_check' AND conrelid='audit.query_event'::regclass;
  ALTER TABLE audit.query_event DROP CONSTRAINT query_event_action_check;
  EXECUTE format('ALTER TABLE audit.query_event ADD CONSTRAINT query_event_action_check CHECK ((%s) OR action IN (''TEACHER_REPORT_QUERIED'',''TEACHER_REPORT_EXPORTED''))', previous);
END $$;
