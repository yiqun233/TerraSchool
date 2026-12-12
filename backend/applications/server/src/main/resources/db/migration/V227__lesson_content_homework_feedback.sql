-- 第六批 G06-01 课堂内容版本与发布、G07-01 作业布置/提交/批改、G08-01 授课与结课反馈。
-- 迁移号 V227 由本批独占；约束只做旧表达式并集，不删除已有取值。

-- ------------------------------------------------------------------
-- 一、课堂内容：一课次一条草稿 + 每次发布一条不可变版本
-- ------------------------------------------------------------------
CREATE TABLE teaching.lesson_content (
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    tenant_id uuid NOT NULL,
    lesson_id uuid NOT NULL,
    -- 0 表示草稿；每次发布占用该课次的下一个版本号。
    version_no integer NOT NULL DEFAULT 0 CHECK (version_no>=0),
    title varchar(200) NOT NULL CHECK (length(trim(title))>0),
    body text NOT NULL DEFAULT '',
    status varchar(16) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','PUBLISHED')),
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_by uuid,
    published_at timestamptz,
    request_id uuid,
    version bigint NOT NULL DEFAULT 0,
    UNIQUE (tenant_id,id),
    UNIQUE (tenant_id,lesson_id,version_no),
    -- 草稿未发布；已发布行必须有版本号与发布人/时间，两者不能混。
    CHECK ((status='DRAFT' AND version_no=0 AND published_by IS NULL AND published_at IS NULL)
        OR (status='PUBLISHED' AND version_no>0 AND published_by IS NOT NULL AND published_at IS NOT NULL)),
    FOREIGN KEY (tenant_id,lesson_id) REFERENCES teaching.lesson(tenant_id,id)
);
-- 同一课次最多一条草稿；发布后该版本行不可再改。
CREATE UNIQUE INDEX lesson_content_single_draft ON teaching.lesson_content(tenant_id,lesson_id) WHERE status='DRAFT';
CREATE INDEX lesson_content_history ON teaching.lesson_content(tenant_id,lesson_id,version_no DESC);
ALTER TABLE teaching.lesson_content ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.lesson_content FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.lesson_content
    USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
    WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON teaching.lesson_content TO ts_app;

COMMENT ON TABLE teaching.lesson_content IS '课堂内容：草稿可改，发布生成版本记录，发布后学员/家长可见。';
COMMENT ON COLUMN teaching.lesson_content.version_no IS '版本号：0=草稿，发布时取该课次已发布最大版本+1。';

-- ------------------------------------------------------------------
-- 二、作业：班级/课次布置 -> 学员提交 -> 教师批改或退回
-- ------------------------------------------------------------------
CREATE TABLE teaching.homework (
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    tenant_id uuid NOT NULL,
    class_id uuid NOT NULL,
    lesson_id uuid,
    title varchar(100) NOT NULL CHECK (length(trim(title))>0),
    requirement text NOT NULL DEFAULT '',
    due_at timestamptz,
    status varchar(16) NOT NULL DEFAULT 'PUBLISHED' CHECK (status IN ('PUBLISHED','CLOSED')),
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    request_id uuid NOT NULL,
    version bigint NOT NULL DEFAULT 0,
    UNIQUE (tenant_id,id),
    UNIQUE (tenant_id,request_id),
    FOREIGN KEY (tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
    FOREIGN KEY (tenant_id,lesson_id) REFERENCES teaching.lesson(tenant_id,id)
);
CREATE INDEX homework_class ON teaching.homework(tenant_id,class_id,due_at DESC,id);
ALTER TABLE teaching.homework ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.homework FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.homework
    USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
    WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON teaching.homework TO ts_app;

CREATE TABLE teaching.homework_submission (
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    tenant_id uuid NOT NULL,
    homework_id uuid NOT NULL,
    enrollment_id uuid NOT NULL,
    content text NOT NULL DEFAULT '',
    status varchar(16) NOT NULL DEFAULT 'SUBMITTED' CHECK (status IN ('SUBMITTED','GRADED','RETURNED')),
    -- 逾期只做标记，不阻断提交。
    late boolean NOT NULL DEFAULT false,
    score numeric(5,2) CHECK (score IS NULL OR (score>=0 AND score<=100)),
    comment varchar(500),
    submitted_by uuid NOT NULL,
    submitted_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    graded_by uuid,
    graded_at timestamptz,
    version bigint NOT NULL DEFAULT 0,
    request_id uuid NOT NULL,
    UNIQUE (tenant_id,id),
    -- 同一作业每名学员只有一条提交；退回重交在原行上覆盖。
    UNIQUE (tenant_id,homework_id,enrollment_id),
    -- 未批改不得带评分；批改/退回必须留批改人与时间。
    CHECK ((status='SUBMITTED' AND score IS NULL AND graded_by IS NULL AND graded_at IS NULL)
        OR (status IN ('GRADED','RETURNED') AND graded_by IS NOT NULL AND graded_at IS NOT NULL)),
    CHECK (status<>'GRADED' OR score IS NOT NULL),
    CHECK (status<>'RETURNED' OR (comment IS NOT NULL AND length(trim(comment))>0)),
    FOREIGN KEY (tenant_id,homework_id) REFERENCES teaching.homework(tenant_id,id),
    FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
CREATE INDEX homework_submission_homework ON teaching.homework_submission(tenant_id,homework_id,submitted_at,id);
ALTER TABLE teaching.homework_submission ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.homework_submission FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.homework_submission
    USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
    WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON teaching.homework_submission TO ts_app;

COMMENT ON TABLE teaching.homework IS '作业布置：按班级或具体课次下发，逾期提交只标记。';
COMMENT ON COLUMN teaching.homework_submission.late IS '提交时间晚于截止时间，仅标记，不阻断提交。';

-- ------------------------------------------------------------------
-- 三、反馈：授课按课次、结课按课次或班级；模板内置，不做多级审核
-- ------------------------------------------------------------------
CREATE TABLE teaching.lesson_feedback (
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    tenant_id uuid NOT NULL,
    class_id uuid NOT NULL,
    lesson_id uuid,
    teacher_id uuid,
    kind varchar(16) NOT NULL CHECK (kind IN ('LESSON','CLOSING')),
    template varchar(40),
    content text NOT NULL CHECK (length(trim(content))>0 AND length(content)<=4000),
    -- CLASS=分班范围（学员/顾问）；SCHOOL=全校教务。
    visibility varchar(16) NOT NULL DEFAULT 'CLASS' CHECK (visibility IN ('CLASS','SCHOOL')),
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    request_id uuid NOT NULL,
    UNIQUE (tenant_id,id),
    UNIQUE (tenant_id,request_id),
    -- 授课反馈必须落到具体课次；结课反馈可以只到班级。
    CHECK (kind<>'LESSON' OR lesson_id IS NOT NULL),
    FOREIGN KEY (tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
    FOREIGN KEY (tenant_id,lesson_id) REFERENCES teaching.lesson(tenant_id,id),
    FOREIGN KEY (tenant_id,teacher_id) REFERENCES organization.teacher(tenant_id,id)
);
CREATE UNIQUE INDEX lesson_feedback_lesson_once ON teaching.lesson_feedback(tenant_id,kind,lesson_id,created_by) WHERE lesson_id IS NOT NULL;
CREATE UNIQUE INDEX lesson_feedback_class_once ON teaching.lesson_feedback(tenant_id,kind,class_id,created_by) WHERE lesson_id IS NULL;
CREATE INDEX lesson_feedback_class ON teaching.lesson_feedback(tenant_id,class_id,created_at DESC,id);
ALTER TABLE teaching.lesson_feedback ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.lesson_feedback FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.lesson_feedback
    USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
    WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.lesson_feedback TO ts_app;

COMMENT ON TABLE teaching.lesson_feedback IS '授课反馈（LESSON）与结课反馈（CLOSING），顾问按分班范围查阅。';

-- ------------------------------------------------------------------
-- 四、审计动作扩容：内容发布、作业布置/提交/批改/退回、反馈登记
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
    EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''LESSON_CONTENT_PUBLISHED'',''HOMEWORK_PUBLISHED'',''HOMEWORK_SUBMITTED'',''HOMEWORK_GRADED'',''HOMEWORK_RETURNED'',''LESSON_FEEDBACK_CREATED''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- ------------------------------------------------------------------
-- 五、权限动作扩容：课堂内容、作业与反馈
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''TEACHING_CONTENT_MAINTAIN'',''HOMEWORK_MAINTAIN'',''HOMEWORK_SUBMIT'',''FEEDBACK_MAINTAIN'',''FEEDBACK_READ''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
