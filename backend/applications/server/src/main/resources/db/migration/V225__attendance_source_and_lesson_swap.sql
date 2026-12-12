-- 第五批 G01-01 考勤登记（迟到、来源、代签留痕）与 G05-01 换课（容量例外、差价差额、原课关系）。
-- 迁移号 V225 由本批独占；约束一律“旧表达式并集”，不删已有取值。

-- ------------------------------------------------------------------
-- 一、考勤：迟到状态、登记来源、代签操作人
-- ------------------------------------------------------------------
ALTER TABLE teaching.attendance DROP CONSTRAINT attendance_status_check;
ALTER TABLE teaching.attendance
  ADD CONSTRAINT attendance_status_check CHECK (status IN ('PRESENT','LATE','ABSENT','LEAVE','PARTIAL'));

-- source：ADMIN=后台登记（含批量全勤），MANUAL=代签手工登记，DEVICE=设备打卡（本批只留枚举，接口拒绝写入）。
-- recorded_by：本次登记的操作账号，和审计一致；历史行没有这个信息，保持 NULL。
ALTER TABLE teaching.attendance
  ADD COLUMN source varchar(16) NOT NULL DEFAULT 'ADMIN',
  ADD COLUMN recorded_by uuid;
ALTER TABLE teaching.attendance
  ADD CONSTRAINT attendance_source_check CHECK (source IN ('ADMIN','MANUAL','DEVICE'));

COMMENT ON COLUMN teaching.attendance.source IS '考勤来源：ADMIN 后台登记、MANUAL 代签、DEVICE 设备打卡（本批只留枚举）。';
COMMENT ON COLUMN teaching.attendance.recorded_by IS '本次登记的操作账号，用于代签留痕。';

-- 课次更正可把出勤改成迟到，状态集合同步扩容。
ALTER TABLE teaching.lesson_correction DROP CONSTRAINT lesson_correction_before_status_check;
ALTER TABLE teaching.lesson_correction DROP CONSTRAINT lesson_correction_after_status_check;
ALTER TABLE teaching.lesson_correction
  ADD CONSTRAINT lesson_correction_before_status_check
    CHECK (before_status IN ('PRESENT','LATE','PARTIAL','ABSENT','LEAVE','CANCELLED')),
  ADD CONSTRAINT lesson_correction_after_status_check
    CHECK (after_status IN ('PRESENT','LATE','PARTIAL','ABSENT','LEAVE','CANCELLED'));

-- 有效考勤视图补来源与操作人：更正只覆盖状态与分钟，来源仍是原登记事实。
CREATE OR REPLACE VIEW teaching.effective_attendance WITH (security_invoker=true) AS
  SELECT a.tenant_id,
    a.lesson_id,
    a.enrollment_id,
    coalesce(latest.after_status, a.status) AS status,
    CASE WHEN latest.id IS NULL THEN a.attended_minutes ELSE latest.after_minutes END AS attended_minutes,
    coalesce(latest.reviewed_at, a.recorded_at) AS recorded_at,
    CASE
      WHEN latest.id IS NULL OR latest.after_status = a.status THEN a.reason_code
      ELSE NULL
    END AS reason_code,
    CASE
      WHEN latest.id IS NULL OR latest.after_status = a.status THEN a.reason_label_snapshot
      ELSE NULL
    END AS reason_label_snapshot,
    a.source,
    a.recorded_by
  FROM teaching.attendance a
  LEFT JOIN LATERAL (
    SELECT c.id, c.after_status, c.after_minutes, c.reviewed_at
    FROM teaching.lesson_correction c
    WHERE c.tenant_id = a.tenant_id
      AND c.lesson_id = a.lesson_id
      AND c.enrollment_id = a.enrollment_id
      AND c.status = 'APPLIED'
    ORDER BY c.reviewed_at DESC, c.id DESC
    LIMIT 1
  ) latest ON true;

-- ------------------------------------------------------------------
-- 二、换课：单条换课记录要有主键（差额台账按来源单据回指），并留存容量与差额快照
-- ------------------------------------------------------------------
ALTER TABLE teaching.lesson_makeup_guest ADD COLUMN id uuid NOT NULL DEFAULT uuidv7();
ALTER TABLE teaching.lesson_makeup_guest DROP CONSTRAINT lesson_makeup_guest_pkey;
ALTER TABLE teaching.lesson_makeup_guest
  ADD PRIMARY KEY (id),
  ADD CONSTRAINT lesson_makeup_guest_target_member_key UNIQUE (target_lesson_id,enrollment_id);

-- over_capacity：本次换课是在目标课次已满的情况下经专用动作放行的，必须留原因（reason 已有）。
ALTER TABLE teaching.lesson_makeup_guest
  ADD COLUMN over_capacity boolean NOT NULL DEFAULT false,
  ADD COLUMN capacity_snapshot integer CHECK (capacity_snapshot IS NULL OR capacity_snapshot >= 0),
  ADD COLUMN roster_snapshot integer CHECK (roster_snapshot IS NULL OR roster_snapshot >= 0),
  ADD COLUMN hours_delta numeric(10,2) NOT NULL DEFAULT 0,
  ADD COLUMN amount_delta numeric(14,2) NOT NULL DEFAULT 0,
  ADD COLUMN difference_id uuid;
ALTER TABLE teaching.lesson_makeup_guest
  ADD CONSTRAINT lesson_makeup_guest_over_capacity_reason
    CHECK (NOT over_capacity OR length(trim(reason)) > 0);

COMMENT ON COLUMN teaching.lesson_makeup_guest.over_capacity IS '目标课次已满仍换入（容量例外）。';
COMMENT ON COLUMN teaching.lesson_makeup_guest.hours_delta IS '换入与换出课次时长差，正数补收、负数退差。';
COMMENT ON COLUMN teaching.lesson_makeup_guest.amount_delta IS '按报名单价折算的换课差额，正数补收、负数退差。';

CREATE INDEX lesson_makeup_guest_school ON teaching.lesson_makeup_guest(tenant_id,created_at DESC,id);

-- 学校级开关：换课是否校验目标课次满员；关掉后仍记录容量快照，超员只提示。
ALTER TABLE teaching.schedule_policy
  ADD COLUMN swap_capacity_check boolean NOT NULL DEFAULT true;
COMMENT ON COLUMN teaching.schedule_policy.swap_capacity_check IS '换课时是否校验目标课次满员；false 表示只记录不阻断。';

GRANT SELECT,INSERT ON teaching.lesson_makeup_guest TO ts_app;

-- ------------------------------------------------------------------
-- 三、差额台账来源扩容：换课差额（LESSON_SWAP）
-- ------------------------------------------------------------------
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'finance.difference_ledger'::regclass
      AND c.conname = 'difference_ledger_source_type_check'
  LOOP
    EXECUTE format('ALTER TABLE finance.difference_ledger DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE finance.difference_ledger ADD CONSTRAINT %I CHECK ((%s) OR source_type=''LESSON_SWAP'')', rule.conname, rule.expression);
  END LOOP;
END $$;

-- ------------------------------------------------------------------
-- 四、审计动作扩容：换课登记与导出
-- ------------------------------------------------------------------
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.teaching_event'::regclass
      AND c.conname = 'teaching_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.teaching_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''LESSON_SWAP_CREATED'',''LESSON_SWAP_EXPORTED''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- ------------------------------------------------------------------
-- 五、权限动作扩容：超额换课的专用动作
-- ------------------------------------------------------------------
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''TEACHING_SWAP_OVERCAPACITY''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
