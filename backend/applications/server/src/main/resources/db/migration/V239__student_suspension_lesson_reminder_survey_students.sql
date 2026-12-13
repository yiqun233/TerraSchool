-- 第九批 W2：学员阶段停课（EX09-01）、逐人上课提醒（EX10-01）、问卷按学员名单下发（I06-02）。
-- 只新增本批需要的列、表、审计动作与权限动作；既有迁移不改。

-- ==================================================================
-- 一、审批单支持停课窗口：起止日期（requested_from/requested_until）
-- ==================================================================
ALTER TABLE approval.request ADD COLUMN requested_from date;
COMMENT ON COLUMN approval.request.requested_from IS '停课审批的停课开始日；只有 ENROLLMENT_SUSPEND 允许携带，与 requested_until 组成停课窗口。';

ALTER TABLE approval.request DROP CONSTRAINT request_action_check;
ALTER TABLE approval.request ADD CONSTRAINT request_action_check CHECK(action IN (
  'REFUND_HOURS','CASH_REFUND','ENROLLMENT_DISCOUNT','SERVICE_FEE_REFUND','SERVICE_FEE_REVERSAL',
  'ENROLLMENT_TRANSFER','ENROLLMENT_WITHDRAWAL','ENROLLMENT_DEFER','ENROLLMENT_REDUCTION',
  'SERVICE_FEE_REDUCTION','PROMOTION_REDEMPTION','TRIAL_REQUEST','ENROLLMENT_SUSPEND'
));
ALTER TABLE approval.policy DROP CONSTRAINT policy_action_check;
ALTER TABLE approval.policy ADD CONSTRAINT policy_action_check CHECK(action IN (
  'REFUND_HOURS','CASH_REFUND','ENROLLMENT_DISCOUNT','SERVICE_FEE_REFUND','SERVICE_FEE_REVERSAL',
  'ENROLLMENT_TRANSFER','ENROLLMENT_WITHDRAWAL','ENROLLMENT_DEFER','ENROLLMENT_REDUCTION',
  'SERVICE_FEE_REDUCTION','PROMOTION_REDEMPTION','TRIAL_REQUEST','ENROLLMENT_SUSPEND'
));
-- 停课不涉及金额，允许零金额；其它动作仍按原口径校验。
ALTER TABLE approval.request DROP CONSTRAINT request_amount_action_check;
ALTER TABLE approval.request ADD CONSTRAINT request_amount_action_check CHECK(
  (action='TRIAL_REQUEST' AND amount IS NULL)
  OR (action<>'TRIAL_REQUEST'
      AND (amount > 0
           OR action IN ('ENROLLMENT_TRANSFER','ENROLLMENT_WITHDRAWAL','ENROLLMENT_DEFER','ENROLLMENT_SUSPEND')))
);
-- 停课必须给出起止日且开始早于结束；其它审批动作不得携带停课开始日。
ALTER TABLE approval.request ADD CONSTRAINT request_suspend_window_check CHECK(
  (action='ENROLLMENT_SUSPEND'
     AND requested_from IS NOT NULL AND requested_until IS NOT NULL
     AND requested_from < requested_until)
  OR (action<>'ENROLLMENT_SUSPEND' AND requested_from IS NULL)
);
CREATE INDEX approval_request_suspend_window
  ON approval.request(tenant_id,enrollment_id,requested_from)
  WHERE action='ENROLLMENT_SUSPEND';

-- ==================================================================
-- 二、报名停课登记：审批通过才生效，复课可提前，有效期顺延留前/后值
-- ==================================================================
CREATE TABLE enrollment.enrollment_suspension (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  reason_kind varchar(16) NOT NULL CHECK(reason_kind IN ('ILLNESS','ABROAD','OTHER')),
  reason varchar(200) NOT NULL CHECK(length(trim(reason)) > 0),
  suspend_from date NOT NULL,
  planned_resume_on date NOT NULL,
  resumed_on date,
  status varchar(16) NOT NULL DEFAULT 'PENDING'
    CHECK(status IN ('PENDING','ACTIVE','RESUMED','REJECTED','CANCELED')),
  approval_id uuid,
  valid_until_before date,
  valid_until_after date,
  extension_days integer NOT NULL DEFAULT 0 CHECK(extension_days >= 0),
  requested_by uuid NOT NULL,
  applied_by uuid,
  applied_at timestamptz,
  resumed_by uuid,
  resumed_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0 CHECK(version >= 0),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id),
  CHECK(planned_resume_on > suspend_from),
  CHECK(resumed_on IS NULL OR resumed_on >= suspend_from),
  CHECK(extension_days = coalesce(resumed_on, planned_resume_on) - suspend_from),
  CHECK(valid_until_after IS NULL OR valid_until_before IS NULL OR valid_until_after >= valid_until_before),
  CHECK(status <> 'ACTIVE' OR applied_at IS NOT NULL),
  CHECK(status <> 'RESUMED' OR resumed_at IS NOT NULL),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
  FOREIGN KEY(tenant_id,approval_id) REFERENCES approval.request(tenant_id,id)
);
COMMENT ON TABLE enrollment.enrollment_suspension IS
  '报名停课登记：以报名为维度记录停课窗口与原因，审批通过才生效；生效期间冻结出勤与课消，复课可提前。';
COMMENT ON COLUMN enrollment.enrollment_suspension.suspend_from IS '停课开始日（含当天），出勤与课消从当天起冻结。';
COMMENT ON COLUMN enrollment.enrollment_suspension.planned_resume_on IS '计划复课日（不含当天），停课区间为 [suspend_from, planned_resume_on)。';
COMMENT ON COLUMN enrollment.enrollment_suspension.resumed_on IS '实际复课日，可早于计划复课日；当天起恢复出勤与课消。';
COMMENT ON COLUMN enrollment.enrollment_suspension.extension_days IS '实际顺延天数 = coalesce(实际复课日, 计划复课日) − 停课开始日；提前复课时按实际天数收缩。';
COMMENT ON COLUMN enrollment.enrollment_suspension.valid_until_before IS '生效前的报名有效期，用于顺延留痕。';
COMMENT ON COLUMN enrollment.enrollment_suspension.valid_until_after IS '顺延后的报名有效期，等于顺延前 + extension_days。';
CREATE UNIQUE INDEX enrollment_suspension_open
  ON enrollment.enrollment_suspension(tenant_id,enrollment_id) WHERE status IN ('PENDING','ACTIVE');
CREATE INDEX enrollment_suspension_enrollment
  ON enrollment.enrollment_suspension(tenant_id,enrollment_id,suspend_from DESC);
ALTER TABLE enrollment.enrollment_suspension ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.enrollment_suspension FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.enrollment_suspension
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON enrollment.enrollment_suspension TO ts_app;

-- 报名审计：停课申请、生效与复课。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.enrollment_event'::regclass
      AND c.conname = 'enrollment_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.enrollment_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.enrollment_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''SUSPENSION_REQUESTED'',''SUSPENSION_APPLIED'',''SUSPENSION_RESUMED'',''SUSPENSION_CANCELED''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 停课四个动作的请求号台账：enrollment.creation_request 扩四个 kind。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'enrollment.creation_request'::regclass
      AND c.conname = 'creation_request_kind_check'
  LOOP
    EXECUTE format('ALTER TABLE enrollment.creation_request DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE enrollment.creation_request ADD CONSTRAINT %I CHECK ((%s) OR kind IN (''SUSPENSION_REQUEST'',''SUSPENSION_APPLY'',''SUSPENSION_RESUME'',''SUSPENSION_CANCEL''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- ==================================================================
-- 三、逐人上课提醒：学员/家庭维度配置 + 发送去重记录
-- ==================================================================
CREATE TABLE teaching.lesson_reminder_setting (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK(school_kind='SCHOOL'),
  target_kind varchar(16) NOT NULL CHECK(target_kind IN ('STUDENT','GUARDIAN')),
  student_id uuid NOT NULL,
  guardian_id uuid,
  lead_minutes integer NOT NULL DEFAULT 60 CHECK(lead_minutes BETWEEN 5 AND 10080),
  enabled boolean NOT NULL DEFAULT true,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  updated_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0 CHECK(version >= 0),
  UNIQUE(tenant_id,id),
  CHECK((target_kind='STUDENT' AND guardian_id IS NULL)
     OR (target_kind='GUARDIAN' AND guardian_id IS NOT NULL)),
  FOREIGN KEY(tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind),
  FOREIGN KEY(tenant_id,student_id) REFERENCES archive.student(tenant_id,id)
);
COMMENT ON TABLE teaching.lesson_reminder_setting IS
  '逐人上课提醒配置：按学员或指定家长设置提前量与开关，渠道仅校内消息。';
COMMENT ON COLUMN teaching.lesson_reminder_setting.lead_minutes IS '提前量（分钟），5–10080 分钟；小时口径由前端换算后提交。';
COMMENT ON COLUMN teaching.lesson_reminder_setting.target_kind IS 'STUDENT 发学员本人账号，GUARDIAN 发指定家长账号。';
CREATE UNIQUE INDEX lesson_reminder_setting_target
  ON teaching.lesson_reminder_setting(
    tenant_id,school_id,target_kind,student_id,
    coalesce(guardian_id,'00000000-0000-0000-0000-000000000000'::uuid));
CREATE INDEX lesson_reminder_setting_student
  ON teaching.lesson_reminder_setting(tenant_id,student_id);
ALTER TABLE teaching.lesson_reminder_setting ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.lesson_reminder_setting FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.lesson_reminder_setting
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON teaching.lesson_reminder_setting TO ts_app;

CREATE TABLE teaching.lesson_reminder (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  lesson_id uuid NOT NULL,
  setting_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  student_id uuid NOT NULL,
  guardian_id uuid,
  target_kind varchar(16) NOT NULL CHECK(target_kind IN ('STUDENT','GUARDIAN')),
  recipient_account_id uuid NOT NULL,
  remind_at timestamptz NOT NULL,
  event_key varchar(200) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,lesson_id,setting_id),
  FOREIGN KEY(tenant_id,lesson_id) REFERENCES teaching.lesson(tenant_id,id),
  FOREIGN KEY(tenant_id,setting_id) REFERENCES teaching.lesson_reminder_setting(tenant_id,id),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
  FOREIGN KEY(tenant_id,recipient_account_id) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE teaching.lesson_reminder IS
  '逐人上课提醒发送记录：同一课次同一配置只允许一条，重复扫描不会重复生成。';
CREATE INDEX lesson_reminder_lesson ON teaching.lesson_reminder(tenant_id,lesson_id);
CREATE INDEX lesson_reminder_account
  ON teaching.lesson_reminder(tenant_id,recipient_account_id,created_at DESC);
ALTER TABLE teaching.lesson_reminder ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.lesson_reminder FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.lesson_reminder
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.lesson_reminder TO ts_app;

-- 提醒配置写操作的请求号台账：同一请求号重放返回同一结果，换参数则拒绝。
CREATE TABLE teaching.lesson_reminder_command (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  kind varchar(20) NOT NULL CHECK(kind IN ('SAVE','UPDATE')),
  setting_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,actor_id,request_id),
  FOREIGN KEY(tenant_id,setting_id) REFERENCES teaching.lesson_reminder_setting(tenant_id,id)
);
COMMENT ON TABLE teaching.lesson_reminder_command IS '上课提醒配置写操作的请求号台账，保证 POST/PUT 重放幂等。';
ALTER TABLE teaching.lesson_reminder_command ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.lesson_reminder_command FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.lesson_reminder_command
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.lesson_reminder_command TO ts_app;

-- 手工扫描的请求号台账：同一请求号重放返回同一份统计，不会重复生成提醒。
CREATE TABLE teaching.lesson_reminder_run (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id varchar(80) NOT NULL CHECK(length(trim(request_id)) > 0),
  school_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint) = 64),
  lessons integer NOT NULL CHECK(lessons >= 0),
  reminders integer NOT NULL CHECK(reminders >= 0),
  notifications integer NOT NULL CHECK(notifications >= 0),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,actor_id,request_id)
);
COMMENT ON TABLE teaching.lesson_reminder_run IS
  '上课提醒手工扫描的请求号台账：重放同一请求号返回首次扫描结果。';
ALTER TABLE teaching.lesson_reminder_run ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.lesson_reminder_run FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.lesson_reminder_run
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.lesson_reminder_run TO ts_app;

-- ==================================================================
-- 四、问卷按学员名单下发：新目标类型 + 名单表
-- ==================================================================
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname FROM pg_constraint c
    WHERE c.conrelid='organization.survey_publish'::regclass
      AND c.contype='c'
      AND pg_get_constraintdef(c.oid) LIKE '%target_type%'
  LOOP
    EXECUTE format('ALTER TABLE organization.survey_publish DROP CONSTRAINT %I', rule.conname);
  END LOOP;
END $$;
ALTER TABLE organization.survey_publish ADD CONSTRAINT survey_publish_target_type_check
  CHECK(target_type IN ('SCHOOL','CLASS','STUDENTS'));
ALTER TABLE organization.survey_publish ADD CONSTRAINT survey_publish_target_scope_check
  CHECK((target_type='SCHOOL' AND class_id IS NULL)
      OR (target_type='CLASS' AND class_id IS NOT NULL)
      OR (target_type='STUDENTS' AND class_id IS NULL));
COMMENT ON COLUMN organization.survey_publish.target_type IS '下发目标：SCHOOL 全校、CLASS 指定班级、STUDENTS 指定学员名单。';

CREATE TABLE organization.survey_publish_student (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  publish_id uuid NOT NULL,
  student_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,publish_id,student_id),
  FOREIGN KEY(tenant_id,publish_id) REFERENCES organization.survey_publish(tenant_id,id),
  FOREIGN KEY(tenant_id,student_id) REFERENCES archive.student(tenant_id,id)
);
COMMENT ON TABLE organization.survey_publish_student IS
  '问卷按名单下发时的学员范围：显式指定谁能填写，用于回收时列出已答/未答。';
CREATE INDEX survey_publish_student_student
  ON organization.survey_publish_student(tenant_id,student_id);
ALTER TABLE organization.survey_publish_student ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.survey_publish_student FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.survey_publish_student
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,DELETE ON organization.survey_publish_student TO ts_app;

-- ==================================================================
-- 五、权限动作：停课申请/复课、上课提醒配置、问卷按学员下发
-- ==================================================================
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target, c.conname,
      pg_get_expr(c.conbin, c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid, c.conname) IN (
      ('identity.role_action'::regclass, 'role_action_action_check'),
      ('identity.account_permission'::regclass, 'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rule.target, rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''ENROLLMENT_SUSPEND'',''LESSON_REMINDER_MAINTAIN'',''SURVEY_STUDENT_TARGET''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
