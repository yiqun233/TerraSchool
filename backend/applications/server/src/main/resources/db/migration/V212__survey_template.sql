-- 问卷模板 V212：学校级问卷模板、题目、下发、答卷与结果统计。
-- 模板下发即固化当前版本；发布后题目不可改，改题必须新建版本（复制为新草稿并 version+1），
-- 历史答卷在提交时把题目文本与类型一并写入 answers 快照，模板后续改版不影响已回收结果。

CREATE TABLE organization.survey_template (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  name varchar(120) NOT NULL CHECK (length(trim(name)) > 0),
  description varchar(500) NOT NULL DEFAULT '',
  status varchar(16) NOT NULL DEFAULT 'DRAFT'
    CHECK (status IN ('DRAFT','PUBLISHED','ARCHIVED')),
  version integer NOT NULL DEFAULT 1 CHECK (version >= 1),
  revision integer NOT NULL DEFAULT 0 CHECK (revision >= 0),
  published_at timestamptz,
  published_by uuid,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,school_id,name),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,published_by) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE organization.survey_template IS
  '学校级问卷模板：草稿可改题，下发时固化 version，题目随版本保存。';
COMMENT ON COLUMN organization.survey_template.status IS
  'DRAFT 草稿可改题、PUBLISHED 已固化、ARCHIVED 已归档不再下发。';
COMMENT ON COLUMN organization.survey_template.version IS
  '业务版本号：每次新建版本 +1，历史版本题目与答卷保留。';
COMMENT ON COLUMN organization.survey_template.revision IS
  '草稿内容的乐观锁版本，题目或说明每改一次 +1。';

CREATE INDEX survey_template_school
  ON organization.survey_template(tenant_id,school_id,status,updated_at DESC);

-- 题目按 (模板,版本) 保存：选项统一存 JSON 数组 [{code,label}]，单选/多选至少一项，
-- 评分固定 1-5 分、文本题不存选项，避免同一题出现两套口径。
CREATE TABLE organization.survey_question (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  survey_id uuid NOT NULL,
  version integer NOT NULL CHECK (version >= 1),
  seq integer NOT NULL CHECK (seq >= 1),
  type varchar(8) NOT NULL CHECK (type IN ('SINGLE','MULTI','TEXT','RATING')),
  title varchar(200) NOT NULL CHECK (length(trim(title)) > 0),
  required boolean NOT NULL DEFAULT false,
  enabled boolean NOT NULL DEFAULT true,
  options jsonb NOT NULL DEFAULT '[]'::jsonb,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,survey_id,version,seq),
  CHECK (jsonb_typeof(options) = 'array'),
  CHECK ((type IN ('SINGLE','MULTI') AND jsonb_array_length(options) BETWEEN 1 AND 20)
      OR (type IN ('TEXT','RATING') AND jsonb_array_length(options) = 0)),
  FOREIGN KEY (tenant_id,survey_id) REFERENCES organization.survey_template(tenant_id,id)
);
COMMENT ON TABLE organization.survey_question IS
  '问卷题目：按模板版本保存，已发布版本的题目行只读，改题复制到新版本。';
COMMENT ON COLUMN organization.survey_question.options IS
  '选项列表 [{code,label}]；单选/多选 1-20 项，评分与文本题必须为空数组。';

CREATE INDEX survey_question_version
  ON organization.survey_question(tenant_id,survey_id,version,seq);

-- 下发：目标全校或某个班级，开放起止时间与是否匿名；link_token 作为对外填写标识。
CREATE TABLE organization.survey_publish (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  survey_id uuid NOT NULL,
  school_id uuid NOT NULL,
  version integer NOT NULL CHECK (version >= 1),
  target_type varchar(8) NOT NULL CHECK (target_type IN ('SCHOOL','CLASS')),
  class_id uuid,
  opens_at timestamptz NOT NULL,
  closes_at timestamptz NOT NULL,
  anonymous boolean NOT NULL DEFAULT false,
  status varchar(16) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','CLOSED')),
  link_token varchar(40) NOT NULL CHECK (length(link_token) >= 16),
  closed_at timestamptz,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,link_token),
  CHECK (closes_at > opens_at),
  CHECK ((target_type = 'SCHOOL' AND class_id IS NULL)
      OR (target_type = 'CLASS' AND class_id IS NOT NULL)),
  FOREIGN KEY (tenant_id,survey_id) REFERENCES organization.survey_template(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE organization.survey_publish IS
  '问卷下发：固化模板版本，记录目标学校/班级、开放时间与匿名口径。';
COMMENT ON COLUMN organization.survey_publish.link_token IS
  '填写链接标识，对外展示；填写页仍按登录身份与发布目标校验可见性。';

CREATE INDEX survey_publish_survey
  ON organization.survey_publish(tenant_id,survey_id,status,created_at DESC);
CREATE INDEX survey_publish_class
  ON organization.survey_publish(tenant_id,school_id,class_id) WHERE class_id IS NOT NULL;

-- 答卷：同一发布下每名答卷人只允许一份；匿名时用与发布绑定的匿名标识去重，不落账号。
-- 请求号在发布内唯一：重放先比指纹，指纹不同即拒绝。
CREATE TABLE organization.survey_response (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  publish_id uuid NOT NULL,
  survey_id uuid NOT NULL,
  version integer NOT NULL CHECK (version >= 1),
  school_id uuid NOT NULL,
  respondent_id uuid,
  respondent_token varchar(64),
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  answers jsonb NOT NULL,
  submitted_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,publish_id,request_id),
  CHECK (jsonb_typeof(answers) = 'array'),
  CHECK ((respondent_id IS NULL) <> (respondent_token IS NULL)),
  FOREIGN KEY (tenant_id,publish_id) REFERENCES organization.survey_publish(tenant_id,id),
  FOREIGN KEY (tenant_id,survey_id) REFERENCES organization.survey_template(tenant_id,id),
  FOREIGN KEY (tenant_id,respondent_id) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE organization.survey_response IS
  '问卷答卷：answers 存题目文本/类型/选项的快照，模板改版不影响已回收结果。';
COMMENT ON COLUMN organization.survey_response.respondent_token IS
  '匿名答卷标识：由租户+发布+账号摘要得出，用于同一发布内去重，不能反查账号。';

CREATE UNIQUE INDEX survey_response_respondent
  ON organization.survey_response(tenant_id,publish_id,respondent_id)
  WHERE respondent_id IS NOT NULL;
CREATE UNIQUE INDEX survey_response_anonymous
  ON organization.survey_response(tenant_id,publish_id,respondent_token)
  WHERE respondent_token IS NOT NULL;
CREATE INDEX survey_response_publish
  ON organization.survey_response(tenant_id,publish_id,submitted_at,id);

-- 问卷写操作幂等：同一账号同一请求号只生效一次；重放比对指纹，指纹不同即判冲突。
-- 答卷以外的写操作（建模板/改草稿/新建版本/下发/关闭/归档）都靠这张表去重。
CREATE TABLE organization.survey_request (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL REFERENCES identity.account(id),
  request_id uuid NOT NULL,
  kind varchar(16) NOT NULL
    CHECK (kind IN ('CREATE','UPDATE','VERSION','PUBLISH','CLOSE','ARCHIVE','RESPONSE')),
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  school_id uuid NOT NULL,
  survey_id uuid,
  publish_id uuid,
  response_id uuid,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,actor_id,request_id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,survey_id) REFERENCES organization.survey_template(tenant_id,id),
  FOREIGN KEY (tenant_id,publish_id) REFERENCES organization.survey_publish(tenant_id,id),
  FOREIGN KEY (tenant_id,response_id) REFERENCES organization.survey_response(tenant_id,id)
);
COMMENT ON TABLE organization.survey_request IS
  '问卷写操作幂等台账：按账号+请求号去重，重放只允许指纹一致的同一请求。';
-- 问卷审计动作：模板创建/改草稿/发布/新建版本、发布开启关闭、答卷提交、结果导出与归档。
CREATE TABLE audit.survey_event (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  school_id uuid NOT NULL,
  survey_id uuid,
  publish_id uuid,
  response_id uuid,
  request_id uuid,
  action varchar(40) NOT NULL CHECK (action IN ('SURVEY_CREATED','SURVEY_PUBLISHED',
    'SURVEY_VERSION_CREATED','SURVEY_PUBLISH_OPENED','SURVEY_PUBLISH_CLOSED',
    'SURVEY_RESPONSE_SUBMITTED','SURVEY_SUMMARY_EXPORTED','SURVEY_UPDATED','SURVEY_ARCHIVED')),
  detail varchar(300) NOT NULL DEFAULT '',
  trace_id uuid NOT NULL,
  happened_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CHECK (survey_id IS NOT NULL)
);
COMMENT ON TABLE audit.survey_event IS
  '问卷成功审计：动作、学校、模板/发布/答卷标识与请求号，detail 只放摘要。';

ALTER TABLE organization.survey_template ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.survey_template FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.survey_template
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE organization.survey_question ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.survey_question FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.survey_question
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE organization.survey_publish ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.survey_publish FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.survey_publish
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE organization.survey_response ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.survey_response FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.survey_response
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE organization.survey_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.survey_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.survey_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE audit.survey_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.survey_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON audit.survey_event
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE ON organization.survey_template TO ts_app;
GRANT SELECT,INSERT,DELETE ON organization.survey_question TO ts_app;
GRANT SELECT,INSERT,UPDATE ON organization.survey_publish TO ts_app;
GRANT SELECT,INSERT ON organization.survey_response TO ts_app;
GRANT SELECT,INSERT ON organization.survey_request TO ts_app;
GRANT SELECT,INSERT ON audit.survey_event TO ts_app;

-- 新动作码 SURVEY_READ/SURVEY_MAINTAIN 要同时进入角色授权与账号授权两处 CHECK，
-- 否则授权接口无法保存问卷动作；旧表达式原样保留，只做并集。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''SURVEY_READ'',''SURVEY_MAINTAIN''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
