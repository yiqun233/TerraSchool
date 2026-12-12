-- 教学 V204：班级设置、名册统计、课程计划与重新开班。
-- 责任人/备注落在班级主表；在班关系结束时补齐退出证据（退出日/类型/原因）；
-- 课程计划补计划课次（课时仍用 hours）；教师候选与课程计划变更各自留表追溯。

-- 责任人必须是同租户账号；备注是教务书面说明，最多 500 字。
ALTER TABLE teaching.class
  ADD COLUMN owner_account_id uuid,
  ADD COLUMN note varchar(500),
  ADD CONSTRAINT class_owner_account_fk
    FOREIGN KEY (tenant_id,owner_account_id) REFERENCES identity.account(tenant_id,id);
COMMENT ON COLUMN teaching.class.owner_account_id IS
  '班级责任人账号；设置时校验账号在同校启用且具备 TEACHING_READ。';
COMMENT ON COLUMN teaching.class.note IS '班级备注，写入校验最多 500 字。';

-- 退出证据：退班/转班/结班/取消/合并分别记录退出类型（left_kind）与退出日（left_on）。
-- 历史 inactive 行没有退出证据，不回填，因此三列都允许为空。
ALTER TABLE teaching.enrollment_class
  ADD COLUMN left_on date,
  ADD COLUMN left_kind varchar(24),
  ADD COLUMN left_reason varchar(200),
  ADD CONSTRAINT enrollment_class_left_kind_check
    CHECK (left_kind IS NULL OR left_kind IN
      ('WITHDRAWN','TRANSFERRED','CLASS_CLOSED','CLASS_CANCELED','MERGED')),
  ADD CONSTRAINT enrollment_class_left_pair_check
    CHECK ((left_kind IS NULL)=(left_on IS NULL)),
  ADD CONSTRAINT enrollment_class_left_reason_check
    CHECK (left_reason IS NULL OR left_kind IS NOT NULL);
COMMENT ON COLUMN teaching.enrollment_class.left_on IS
  '退出在班关系的业务日期（Asia/Shanghai）；历史行可为空。';
COMMENT ON COLUMN teaching.enrollment_class.left_kind IS
  '退出类型：WITHDRAWN 退班、TRANSFERRED 转班、CLASS_CLOSED 结班、CLASS_CANCELED 取消班、MERGED 合并。';
COMMENT ON COLUMN teaching.enrollment_class.left_reason IS '退出原因，最多 200 字。';
CREATE INDEX enrollment_class_class ON teaching.enrollment_class(tenant_id,class_id,joined_on,enrollment_id);

-- 课程计划补“计划课次”：课时（hours）与课次（planned_lessons）是两个口径，课时不改。
ALTER TABLE teaching.class_curriculum
  ADD COLUMN planned_lessons integer NOT NULL DEFAULT 0
    CONSTRAINT class_curriculum_planned_lessons_check CHECK (planned_lessons BETWEEN 0 AND 10000);
COMMENT ON COLUMN teaching.class_curriculum.planned_lessons IS
  '该课程在本班的计划课次；排课进度按已排课次与它对比。';

-- 教师候选要按 (tenant_id,teacher_id) 建立复合外键，teacher 主表还缺这条唯一键。
ALTER TABLE organization.teacher
  ADD CONSTRAINT teacher_tenant_id_unique UNIQUE (tenant_id,id);

-- 教师候选：只影响自动排课的教师选择范围；候选为空表示不作限制。
-- 共享教师不复制教师记录，因此只存 teacher_id，学校归属由 teacher 主表与共享表判定。
CREATE TABLE teaching.class_teacher_candidate (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  class_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (class_id,teacher_id),
  UNIQUE (tenant_id,id),
  FOREIGN KEY (tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY (tenant_id,teacher_id) REFERENCES organization.teacher(tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE teaching.class_teacher_candidate IS
  '班级教师候选：集合替换写入；该班候选非空时自动排课与教师下拉只从候选中选。';
CREATE INDEX class_teacher_candidate_class ON teaching.class_teacher_candidate(tenant_id,class_id,teacher_id);

ALTER TABLE teaching.class_teacher_candidate ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.class_teacher_candidate FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.class_teacher_candidate
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,DELETE ON teaching.class_teacher_candidate TO ts_app;

-- 课程计划变更：每次集合替换按增删改逐行留痕，previous_*/new_* 保留变更前后的课时与计划课次。
CREATE TABLE teaching.class_curriculum_change (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  class_id uuid NOT NULL,
  change_kind varchar(16) NOT NULL CHECK (change_kind IN ('ADD','UPDATE','REMOVE')),
  curriculum_id uuid NOT NULL,
  previous_hours numeric(10,2),
  new_hours numeric(10,2),
  previous_planned integer,
  new_planned integer,
  request_id uuid NOT NULL,
  changed_by uuid NOT NULL,
  changed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CHECK (previous_hours IS NULL OR previous_hours>=0),
  CHECK (new_hours IS NULL OR new_hours>=0),
  CHECK (previous_planned IS NULL OR previous_planned BETWEEN 0 AND 10000),
  CHECK (new_planned IS NULL OR new_planned BETWEEN 0 AND 10000),
  CHECK ((change_kind='ADD')=(previous_hours IS NULL)),
  CHECK ((change_kind='REMOVE')=(new_hours IS NULL)),
  UNIQUE (tenant_id,id),
  FOREIGN KEY (tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY (tenant_id,curriculum_id) REFERENCES product.curriculum(tenant_id,id),
  FOREIGN KEY (tenant_id,changed_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE teaching.class_curriculum_change IS
  '班级课程计划变更流水：按课程记录增删改与课时/计划课次变化，附幂等请求号。';
CREATE INDEX class_curriculum_change_class
  ON teaching.class_curriculum_change(tenant_id,class_id,changed_at DESC,id);

ALTER TABLE teaching.class_curriculum_change ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.class_curriculum_change FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.class_curriculum_change
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.class_curriculum_change TO ts_app;

-- 班级设置类命令的请求号幂等表：设置、续期、课程计划、教师候选、重新开班共用。
CREATE TABLE teaching.class_settings_request (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  class_id uuid NOT NULL,
  action varchar(32) NOT NULL CHECK (action IN
    ('SETTINGS','EXTEND_PLAN','CURRICULUM_PLAN','TEACHER_CANDIDATES','REOPEN')),
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  actor_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,actor_id,request_id),
  UNIQUE (tenant_id,id),
  FOREIGN KEY (tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY (tenant_id,actor_id) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE teaching.class_settings_request IS
  '班级设置类命令的幂等记录：同一账号同一请求号只应用一次，指纹不同报冲突。';
CREATE INDEX class_settings_request_class
  ON teaching.class_settings_request(tenant_id,class_id,created_at DESC,id);

ALTER TABLE teaching.class_settings_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.class_settings_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.class_settings_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.class_settings_request TO ts_app;

-- 成功审计动作：保留既有全部取值，只追加班级设置相关动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
      CHECK ((%s) OR action IN (''CLASS_SETTINGS_UPDATED'',''CLASS_PLAN_EXTENDED'',
      ''CLASS_CURRICULUM_UPDATED'',''CLASS_TEACHER_CANDIDATES_UPDATED'',''CLASS_REOPENED''))',
      previous);
END $$;
