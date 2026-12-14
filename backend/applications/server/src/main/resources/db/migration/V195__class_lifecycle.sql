-- 班级生命周期 V195：待定班(DRAFT) → 新班(ACTIVE) → 已开班(STARTED) → 已结班(CLOSED)，
-- 待定班/新班可取消(CANCELED)。开班同时锁定排课，解锁后才允许改动课次。
-- 存量语义不变：ACTIVE 视为已审核的新班、CLOSED 视为已结班，历史时间戳不回填。

-- 旧空班取消写入的是双写 'CANCELLED'，本次统一成 'CANCELED' 后再改约束。
-- teaching.class 是 FORCE ROW LEVEL SECURITY：迁移连接没有 app.tenant_id，策略对表 owner
-- 同样过滤，回填写入会命中 0 行。回填期间临时关闭 FORCE，结束后立即恢复（同 V113/V114/V115）。
ALTER TABLE teaching.class NO FORCE ROW LEVEL SECURITY;

UPDATE teaching.class SET status = 'CANCELED' WHERE status = 'CANCELLED';

ALTER TABLE teaching.class FORCE ROW LEVEL SECURITY;

ALTER TABLE teaching.class DROP CONSTRAINT class_status_check;
ALTER TABLE teaching.class ALTER COLUMN status SET DEFAULT 'DRAFT';
ALTER TABLE teaching.class ADD CONSTRAINT class_status_check
  CHECK (status IN ('DRAFT','ACTIVE','STARTED','CLOSED','CANCELED'));

-- 生命周期证据字段：审核人/时间、开班时间、结班时间、取消时间；
-- schedule_locked 只表示排课门禁，关闭它不改变班级状态。
ALTER TABLE teaching.class
  ADD COLUMN reviewed_at timestamptz,
  ADD COLUMN reviewed_by uuid,
  ADD COLUMN opened_at timestamptz,
  ADD COLUMN closed_at timestamptz,
  ADD COLUMN canceled_at timestamptz,
  ADD COLUMN schedule_locked boolean NOT NULL DEFAULT false,
  ADD CONSTRAINT class_reviewed_by_fk
    FOREIGN KEY (tenant_id, reviewed_by) REFERENCES identity.account(tenant_id, id);

COMMENT ON COLUMN teaching.class.status IS
  '班级状态：DRAFT 待定班、ACTIVE 新班、STARTED 已开班、CLOSED 已结班、CANCELED 取消班。';
COMMENT ON COLUMN teaching.class.schedule_locked IS
  '开班后锁定排课；为 true 时拒绝一切改动课次的写操作，可由解锁命令关闭。';

-- 生命周期命令沿用请求号幂等：每种命令独立 kind，指纹相同才允许重放同一结果。
ALTER TABLE teaching.creation_request DROP CONSTRAINT creation_request_kind_check;
ALTER TABLE teaching.creation_request ADD CONSTRAINT creation_request_kind_check
  CHECK (kind IN ('CLASS','LESSON','CLASS_TRANSFER','CLASS_WITHDRAWAL','CLASS_CAPACITY',
    'CLASS_PLAN_DATES','CLASS_REVIEW','CLASS_OPEN','CLASS_UNLOCK','CLASS_CLOSE','CLASS_CANCEL',
    'CLASS_COPY'));

-- 成功审计动作：保留既有全部取值，只追加班级生命周期动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
      CHECK ((%s) OR action IN (''CLASS_REVIEWED'',''CLASS_OPENED'',
      ''CLASS_SCHEDULE_UNLOCKED'',''CLASS_CLOSED'',''CLASS_CANCELED'',''CLASS_COPIED''))',
      previous);
END $$;

-- 新增动作码同时进入角色授权与账号授权两处 CHECK，否则授权接口无法保存班级生命周期动作。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''CLASS_REVIEW'',''CLASS_LIFECYCLE'',''CLASS_COPY''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
