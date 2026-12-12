-- 第六批 G02-01 教师签到与员工考勤台账（含申诉更正）、F18-01 日课表定时推送。
-- 迁移号 V226 由本批独占；约束一律“旧表达式并集”，不删已有取值。

-- ------------------------------------------------------------------
-- 一、教师签到：一课次一教师一条，签到时间与来源即事实，状态按课次开始时间判定
-- ------------------------------------------------------------------
CREATE TABLE teaching.teacher_check_in (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  lesson_id uuid NOT NULL REFERENCES teaching.lesson(id) ON DELETE CASCADE,
  teacher_id uuid NOT NULL REFERENCES organization.teacher(id),
  check_in_at timestamptz NOT NULL,
  source varchar(16) NOT NULL DEFAULT 'TEACHER',
  status varchar(16) NOT NULL,
  recorded_by uuid NOT NULL,
  created_by uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT current_timestamp,
  CONSTRAINT teacher_check_in_source_check CHECK (source IN ('TEACHER','ADMIN')),
  CONSTRAINT teacher_check_in_status_check CHECK (status IN ('ON_TIME','LATE')),
  CONSTRAINT teacher_check_in_key UNIQUE (tenant_id,id)
);
COMMENT ON TABLE teaching.teacher_check_in IS '教师课次签到；同一课次同一教师只有一条，状态由签到时间与课次开始时间比较得出。';
COMMENT ON COLUMN teaching.teacher_check_in.source IS 'TEACHER 教师本人自助签到、ADMIN 后台补签。';
COMMENT ON COLUMN teaching.teacher_check_in.recorded_by IS '实际登记账号，与 created_by 一起用于补签留痕。';

CREATE UNIQUE INDEX teacher_check_in_lesson_teacher
  ON teaching.teacher_check_in(tenant_id,lesson_id,teacher_id);
CREATE UNIQUE INDEX teacher_check_in_command
  ON teaching.teacher_check_in(tenant_id,created_by,request_id);
CREATE INDEX teacher_check_in_teacher_day
  ON teaching.teacher_check_in(tenant_id,school_id,teacher_id,check_in_at DESC,id);

-- ------------------------------------------------------------------
-- 二、员工考勤台账：课次开始后自动生成，教务可手工更正并留痕
-- ------------------------------------------------------------------
CREATE TABLE teaching.teacher_attendance (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  lesson_id uuid NOT NULL REFERENCES teaching.lesson(id) ON DELETE CASCADE,
  teacher_id uuid NOT NULL REFERENCES organization.teacher(id),
  attendance_date date NOT NULL,
  result varchar(16) NOT NULL,
  source varchar(16) NOT NULL DEFAULT 'AUTO',
  check_in_id uuid REFERENCES teaching.teacher_check_in(id) ON DELETE SET NULL,
  check_in_at timestamptz,
  late_minutes integer NOT NULL DEFAULT 0,
  corrected_by uuid,
  corrected_at timestamptz,
  correction_reason varchar(200),
  correction_request_id uuid,
  correction_fingerprint varchar(64),
  created_at timestamptz NOT NULL DEFAULT current_timestamp,
  updated_at timestamptz NOT NULL DEFAULT current_timestamp,
  version bigint NOT NULL DEFAULT 0,
  CONSTRAINT teacher_attendance_result_check CHECK (result IN ('ON_TIME','LATE','ABSENT')),
  CONSTRAINT teacher_attendance_source_check CHECK (source IN ('AUTO','MANUAL','APPEAL')),
  CONSTRAINT teacher_attendance_late_minutes_check CHECK (late_minutes >= 0),
  CONSTRAINT teacher_attendance_key UNIQUE (tenant_id,id),
  CONSTRAINT teacher_attendance_lesson_teacher UNIQUE (tenant_id,lesson_id,teacher_id)
);
COMMENT ON TABLE teaching.teacher_attendance IS '教师员工考勤台账：一课次一教师一行，迟到分钟数按签到时间与课次开始时间计算。';
COMMENT ON COLUMN teaching.teacher_attendance.result IS 'ON_TIME 准时、LATE 迟到、ABSENT 未签到。';
COMMENT ON COLUMN teaching.teacher_attendance.source IS 'AUTO 课次开始后自动结算、MANUAL 教务更正、APPEAL 申诉通过后改写。';
COMMENT ON COLUMN teaching.teacher_attendance.correction_reason IS '最近一次更正或申诉通过的原因，必填且留痕。';

CREATE INDEX teacher_attendance_school_day
  ON teaching.teacher_attendance(tenant_id,school_id,attendance_date DESC,id);
CREATE INDEX teacher_attendance_teacher_day
  ON teaching.teacher_attendance(tenant_id,teacher_id,attendance_date DESC,id);

-- ------------------------------------------------------------------
-- 三、考勤申诉：教师提原因与证据，教务处理；待处理期间台账保留原值
-- ------------------------------------------------------------------
CREATE TABLE teaching.teacher_attendance_appeal (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  lesson_id uuid NOT NULL REFERENCES teaching.lesson(id) ON DELETE CASCADE,
  teacher_id uuid NOT NULL REFERENCES organization.teacher(id),
  attendance_id uuid REFERENCES teaching.teacher_attendance(id) ON DELETE SET NULL,
  reason varchar(500) NOT NULL,
  evidence varchar(500),
  requested_result varchar(16) NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'PENDING',
  decided_by uuid,
  decided_at timestamptz,
  decision_note varchar(200),
  decision_request_id uuid,
  decision_fingerprint varchar(64),
  created_by uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT current_timestamp,
  updated_at timestamptz NOT NULL DEFAULT current_timestamp,
  version bigint NOT NULL DEFAULT 0,
  CONSTRAINT teacher_attendance_appeal_requested_check CHECK (requested_result IN ('ON_TIME','LATE')),
  CONSTRAINT teacher_attendance_appeal_status_check CHECK (status IN ('PENDING','APPROVED','REJECTED')),
  CONSTRAINT teacher_attendance_appeal_key UNIQUE (tenant_id,id)
);
COMMENT ON TABLE teaching.teacher_attendance_appeal IS '教师对课次考勤结果的申诉；通过后改写台账并写审计，申诉期间台账保留原值。';
COMMENT ON COLUMN teaching.teacher_attendance_appeal.requested_result IS '教师主张的结果：准时或迟到；未签到不能通过申诉改成出勤以外的事实。';

CREATE UNIQUE INDEX teacher_attendance_appeal_pending
  ON teaching.teacher_attendance_appeal(tenant_id,teacher_id,lesson_id)
  WHERE status = 'PENDING';
CREATE UNIQUE INDEX teacher_attendance_appeal_command
  ON teaching.teacher_attendance_appeal(tenant_id,created_by,request_id);
CREATE INDEX teacher_attendance_appeal_school
  ON teaching.teacher_attendance_appeal(tenant_id,school_id,status,created_at DESC,id);

-- ------------------------------------------------------------------
-- 四、日课表推送配置：按校一行，缺行时按默认（每日 20:00、只推教师）处理
-- ------------------------------------------------------------------
CREATE TABLE teaching.daily_digest_setting (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  enabled boolean NOT NULL DEFAULT true,
  digest_time time NOT NULL DEFAULT '20:00',
  recipients varchar(16) NOT NULL DEFAULT 'TEACHER',
  last_digest_day date,
  updated_at timestamptz NOT NULL DEFAULT current_timestamp,
  version bigint NOT NULL DEFAULT 0,
  CONSTRAINT daily_digest_setting_recipients_check CHECK (recipients IN ('TEACHER','ADVISOR','BOTH')),
  CONSTRAINT daily_digest_setting_key UNIQUE (tenant_id,school_id)
);
COMMENT ON TABLE teaching.daily_digest_setting IS '日课表定时推送配置；last_digest_day 记录最近一次成功推送的业务日期，保证一天只跑一次。';
COMMENT ON COLUMN teaching.daily_digest_setting.recipients IS 'TEACHER 只推当日有课教师、ADVISOR 只推学习顾问、BOTH 两类都推。';

-- ------------------------------------------------------------------
-- 五、租户隔离与授权
-- ------------------------------------------------------------------
DO $policies$
DECLARE tab text;
BEGIN
  FOR tab IN
    SELECT unnest(ARRAY['teacher_check_in','teacher_attendance','teacher_attendance_appeal','daily_digest_setting'])
  LOOP
    EXECUTE format('ALTER TABLE teaching.%I ENABLE ROW LEVEL SECURITY', tab);
    EXECUTE format('ALTER TABLE teaching.%I FORCE ROW LEVEL SECURITY', tab);
    EXECUTE format(
      'CREATE POLICY tenant_scope ON teaching.%I USING (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid) WITH CHECK (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)',
      tab);
  END LOOP;
END $policies$;

GRANT SELECT,INSERT ON teaching.teacher_check_in TO ts_app;
GRANT SELECT,INSERT,UPDATE ON teaching.teacher_attendance TO ts_app;
GRANT SELECT,INSERT,UPDATE ON teaching.teacher_attendance_appeal TO ts_app;
GRANT SELECT,INSERT,UPDATE ON teaching.daily_digest_setting TO ts_app;

-- ------------------------------------------------------------------
-- 六、审计动作扩容：考勤更正、申诉与申诉处理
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
    EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''TEACHER_ATTENDANCE_CORRECT'',''TEACHER_ATTENDANCE_APPEAL'',''TEACHER_ATTENDANCE_APPEAL_DECIDE''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- ------------------------------------------------------------------
-- 七、权限动作扩容：教师自助签到、教务考勤读取与维护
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''TEACHING_CHECK_IN'',''TEACHING_ATTENDANCE_READ'',''TEACHING_ATTENDANCE_MAINTAIN''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
