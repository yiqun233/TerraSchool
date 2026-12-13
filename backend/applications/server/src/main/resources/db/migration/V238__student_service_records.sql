-- 第九批 W1 学员服务记录（I04-01 访谈登记、I06-01 考试组织与成绩、I08-01 续费意愿登记）：
-- 新建 servicerecords schema，访谈修订留痕、考试成绩快照名单与续费转跟进字段全部落库；
-- 同时扩学员审计动作与八个服务记录权限动作的取值集合，按“旧表达式并集”追加，不改已有取值。

CREATE SCHEMA servicerecords;
GRANT USAGE ON SCHEMA servicerecords TO ts_app;

-- 一、访谈登记：对象为学员或班级二选一；提交后内容冻结，只能以修订记录追加留痕。
CREATE TABLE servicerecords.interview (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  target_type varchar(16) NOT NULL CHECK (target_type IN ('STUDENT','CLASS')),
  student_id uuid,
  class_id uuid,
  method varchar(16) NOT NULL CHECK (method IN ('IN_PERSON','PHONE','WECHAT','OTHER')),
  topic varchar(100) NOT NULL CHECK (length(trim(topic)) BETWEEN 1 AND 100),
  content varchar(4000) NOT NULL CHECK (length(trim(content)) BETWEEN 1 AND 4000),
  next_follow_up_at timestamptz,
  status varchar(16) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','SUBMITTED')),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  submitted_by uuid,
  submitted_at timestamptz,
  last_revised_by uuid,
  last_revised_at timestamptz,
  revision_no integer NOT NULL DEFAULT 0 CHECK (revision_no >= 0),
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  version integer NOT NULL DEFAULT 1 CHECK (version >= 1),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, created_by, request_id),
  CHECK ((target_type='STUDENT' AND student_id IS NOT NULL AND class_id IS NULL)
      OR (target_type='CLASS' AND class_id IS NOT NULL AND student_id IS NULL)),
  CHECK ((status='SUBMITTED') = (submitted_at IS NOT NULL)),
  CHECK ((status='SUBMITTED') = (submitted_by IS NOT NULL))
);
COMMENT ON TABLE servicerecords.interview IS
  '学员服务访谈登记：草稿可改，提交后只允许修订并以 interview_revision 保留前后内容。';
ALTER TABLE servicerecords.interview ENABLE ROW LEVEL SECURITY;
ALTER TABLE servicerecords.interview FORCE ROW LEVEL SECURITY;
CREATE POLICY interview_tenant ON servicerecords.interview
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON servicerecords.interview TO ts_app;
CREATE INDEX interview_school_page ON servicerecords.interview (tenant_id, school_id, created_at DESC, id);
CREATE INDEX interview_student_page ON servicerecords.interview (tenant_id, student_id, created_at DESC);
CREATE INDEX interview_class_page ON servicerecords.interview (tenant_id, class_id, created_at DESC);
CREATE INDEX interview_creator_page ON servicerecords.interview (tenant_id, created_by, created_at DESC);

CREATE TABLE servicerecords.interview_revision (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  interview_id uuid NOT NULL REFERENCES servicerecords.interview(id),
  school_id uuid NOT NULL,
  revision_no integer NOT NULL CHECK (revision_no >= 1),
  before_topic varchar(100) NOT NULL,
  after_topic varchar(100) NOT NULL,
  before_content varchar(4000) NOT NULL,
  after_content varchar(4000) NOT NULL,
  before_next_follow_up_at timestamptz,
  after_next_follow_up_at timestamptz,
  changed_by uuid NOT NULL,
  changed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id, interview_id, revision_no)
);
COMMENT ON TABLE servicerecords.interview_revision IS '已提交访谈的修订留痕：逐次保存修订前后主题、内容与下次跟进时间。';
ALTER TABLE servicerecords.interview_revision ENABLE ROW LEVEL SECURITY;
ALTER TABLE servicerecords.interview_revision FORCE ROW LEVEL SECURITY;
CREATE POLICY interview_revision_tenant ON servicerecords.interview_revision
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON servicerecords.interview_revision TO ts_app;

-- 二、考试：创建时按所选班级展开在班学员快照，之后班级变动不影响本场名单；
-- 成绩逐条录入并单独幂等，结果发布后才对仅有查看权限的人展示分数。
CREATE TABLE servicerecords.exam (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  name varchar(100) NOT NULL CHECK (length(trim(name)) BETWEEN 1 AND 100),
  subject varchar(50) NOT NULL CHECK (length(trim(subject)) BETWEEN 1 AND 50),
  full_score numeric(6,2) NOT NULL CHECK (full_score > 0),
  pass_score numeric(6,2) NOT NULL CHECK (pass_score >= 0 AND pass_score <= full_score),
  exam_at timestamptz NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','PUBLISHED')),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  published_by uuid,
  published_at timestamptz,
  results_published_by uuid,
  results_published_at timestamptz,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  version integer NOT NULL DEFAULT 1 CHECK (version >= 1),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, created_by, request_id),
  CHECK ((status='PUBLISHED') = (published_at IS NOT NULL)),
  CHECK ((status='PUBLISHED') = (published_by IS NOT NULL)),
  CHECK (results_published_at IS NULL OR published_at IS NOT NULL),
  CHECK ((results_published_by IS NULL) = (results_published_at IS NULL))
);
COMMENT ON TABLE servicerecords.exam IS '考试场次：草稿可改，发布后可录成绩，结果发布后成绩对查看者开放。';
ALTER TABLE servicerecords.exam ENABLE ROW LEVEL SECURITY;
ALTER TABLE servicerecords.exam FORCE ROW LEVEL SECURITY;
CREATE POLICY exam_tenant ON servicerecords.exam
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON servicerecords.exam TO ts_app;
CREATE INDEX exam_school_page ON servicerecords.exam (tenant_id, school_id, exam_at DESC, id);
CREATE INDEX exam_status_page ON servicerecords.exam (tenant_id, status, exam_at DESC);

CREATE TABLE servicerecords.exam_class (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  exam_id uuid NOT NULL REFERENCES servicerecords.exam(id),
  school_id uuid NOT NULL,
  class_id uuid NOT NULL,
  PRIMARY KEY (exam_id, class_id)
);
ALTER TABLE servicerecords.exam_class ENABLE ROW LEVEL SECURITY;
ALTER TABLE servicerecords.exam_class FORCE ROW LEVEL SECURITY;
CREATE POLICY exam_class_tenant ON servicerecords.exam_class
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,DELETE ON servicerecords.exam_class TO ts_app;
CREATE INDEX exam_class_class ON servicerecords.exam_class (tenant_id, class_id);

CREATE TABLE servicerecords.exam_participant (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  exam_id uuid NOT NULL REFERENCES servicerecords.exam(id),
  student_id uuid NOT NULL,
  school_id uuid NOT NULL,
  class_id uuid,
  status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','RECORDED','ABSENT')),
  score numeric(6,2) CHECK (score >= 0),
  comment varchar(500),
  recorded_by uuid,
  recorded_at timestamptz,
  version integer NOT NULL DEFAULT 1 CHECK (version >= 1),
  PRIMARY KEY (exam_id, student_id),
  CHECK ((status='RECORDED' AND score IS NOT NULL)
      OR (status IN ('PENDING','ABSENT') AND score IS NULL)),
  CHECK ((status='PENDING') = (recorded_at IS NULL))
);
COMMENT ON TABLE servicerecords.exam_participant IS '考试参与名单快照：创建考试时展开所选班级在班学员，名单外学员不得录入成绩。';
ALTER TABLE servicerecords.exam_participant ENABLE ROW LEVEL SECURITY;
ALTER TABLE servicerecords.exam_participant FORCE ROW LEVEL SECURITY;
CREATE POLICY exam_participant_tenant ON servicerecords.exam_participant
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE,DELETE ON servicerecords.exam_participant TO ts_app;
CREATE INDEX exam_participant_student ON servicerecords.exam_participant (tenant_id, student_id);

CREATE TABLE servicerecords.exam_result_request (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  exam_id uuid NOT NULL,
  student_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id)
);
ALTER TABLE servicerecords.exam_result_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE servicerecords.exam_result_request FORCE ROW LEVEL SECURITY;
CREATE POLICY exam_result_request_tenant ON servicerecords.exam_result_request
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON servicerecords.exam_result_request TO ts_app;

-- 三、续费意愿：开放后可改，转跟进后冻结；到期提醒记录 reminded_at，转跟进保存客户与跟进记录标识。
CREATE TABLE servicerecords.renewal_intent (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  student_id uuid NOT NULL,
  level varchar(16) NOT NULL CHECK (level IN ('STRONG','MEDIUM','WEAK')),
  intended_course varchar(100),
  expected_renewal_on date NOT NULL CHECK (expected_renewal_on >= DATE '2000-01-01'),
  note varchar(1000),
  status varchar(16) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','CONVERTED')),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  handoff_request_id uuid,
  handoff_customer_id uuid,
  handoff_followup_id uuid,
  handoff_at timestamptz,
  reminded_at timestamptz,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  version integer NOT NULL DEFAULT 1 CHECK (version >= 1),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, created_by, request_id),
  CHECK ((status='CONVERTED') = (handoff_followup_id IS NOT NULL)),
  CHECK ((status='CONVERTED') = (handoff_at IS NOT NULL)),
  CHECK (status='OPEN' OR handoff_request_id IS NOT NULL)
);
COMMENT ON TABLE servicerecords.renewal_intent IS '续费意愿登记：强/中/弱意向、预计续费时间与一键转招生回访结果。';
ALTER TABLE servicerecords.renewal_intent ENABLE ROW LEVEL SECURITY;
ALTER TABLE servicerecords.renewal_intent FORCE ROW LEVEL SECURITY;
CREATE POLICY renewal_intent_tenant ON servicerecords.renewal_intent
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON servicerecords.renewal_intent TO ts_app;
CREATE INDEX renewal_intent_school_page ON servicerecords.renewal_intent (tenant_id, school_id, expected_renewal_on, id);
CREATE INDEX renewal_intent_student_page ON servicerecords.renewal_intent (tenant_id, student_id, created_at DESC);
CREATE INDEX renewal_intent_due ON servicerecords.renewal_intent (tenant_id, expected_renewal_on) WHERE status='OPEN' AND reminded_at IS NULL;

-- 四、学员审计动作：沿用 audit.student_event，只扩取值集合。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='student_event_action_check' AND conrelid='audit.student_event'::regclass;
  ALTER TABLE audit.student_event DROP CONSTRAINT student_event_action_check;
  EXECUTE format('ALTER TABLE audit.student_event ADD CONSTRAINT student_event_action_check CHECK ((%s) OR action IN (''INTERVIEW_CREATED'',''INTERVIEW_UPDATED'',''INTERVIEW_SUBMITTED'',''INTERVIEW_REVISED'',''EXAM_CREATED'',''EXAM_UPDATED'',''EXAM_PUBLISHED'',''EXAM_RESULT_RECORDED'',''EXAM_RESULTS_PUBLISHED'',''RENEWAL_INTENT_CREATED'',''RENEWAL_INTENT_UPDATED'',''RENEWAL_INTENT_CONVERTED'',''RENEWAL_INTENT_REMINDED''))', previous);
END $$;

-- 五、权限动作：八个服务记录动作，同步扩角色动作与账号直授权取值集合。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''SERVICE_INTERVIEW_READ'',''SERVICE_INTERVIEW_WRITE'',''SERVICE_INTERVIEW_REVIEW'',''EXAM_READ'',''EXAM_MAINTAIN'',''EXAM_RESULT_PUBLISH'',''RENEWAL_INTENT_READ'',''RENEWAL_INTENT_WRITE''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
