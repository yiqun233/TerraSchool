-- 学员/家长门户（I01-02、G10-01、I13-01、I02-01）：账号类型、学员账号绑定、家长档案、
-- 监护关系与学习跟进回访。账号仍由 identity.account 承载，门户只记录“谁绑定了哪个学员”，
-- 因而登录、会话撤销和强制改密沿用既有身份链路。

-- 一、账号类型：员工默认 STAFF，不改变既有账号语义；学员与家长账号只能由档案侧绑定产生。
ALTER TABLE identity.account ADD COLUMN account_kind varchar(16) NOT NULL DEFAULT 'STAFF';
ALTER TABLE identity.account
  ADD CONSTRAINT account_kind_check CHECK(account_kind IN ('STAFF','STUDENT','GUARDIAN'));
-- 列级授权：账号类型可写但不可改，避免把员工账号悄悄改成学员账号绕过档案绑定。
GRANT SELECT(account_kind) ON identity.account TO ts_app;
GRANT INSERT(account_kind) ON identity.account TO ts_app;

-- 二、学员账号绑定：解绑只停用关联并停用账号，不删除账号与登录历史。
CREATE TABLE archive.student_account (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  student_id uuid NOT NULL,
  account_id uuid NOT NULL,
  login varchar(150) NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE','UNBOUND')),
  bound_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  bound_by uuid NOT NULL,
  unbound_at timestamptz,
  unbound_by uuid,
  version bigint NOT NULL DEFAULT 0,
  request_id uuid NOT NULL,
  fingerprint varchar(200) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id),
  FOREIGN KEY(tenant_id,student_id) REFERENCES archive.student(tenant_id,id),
  -- 解绑必须留下时间与操作人；仍有效的关联不允许带解绑时间。
  CHECK((status='ACTIVE' AND unbound_at IS NULL) OR (status='UNBOUND' AND unbound_at IS NOT NULL))
);
-- 一个学员同时只有一个有效账号，一个账号同时只绑定一个学员。
CREATE UNIQUE INDEX student_account_active_student
  ON archive.student_account(tenant_id,student_id) WHERE status='ACTIVE';
CREATE UNIQUE INDEX student_account_active_account
  ON archive.student_account(tenant_id,account_id) WHERE status='ACTIVE';
CREATE INDEX student_account_history ON archive.student_account(tenant_id,student_id,id);

-- 三、家长档案：家长可同时关联多个学员，账号可空（只在需要登录门户时创建）。
CREATE TABLE archive.guardian (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK(school_kind='SCHOOL'),
  name varchar(50) NOT NULL CHECK(length(trim(name))>0),
  relation varchar(20) NOT NULL CHECK(relation IN ('FATHER','MOTHER','GUARDIAN','OTHER')),
  phone varchar(30) NOT NULL CHECK(length(trim(phone))>0),
  email varchar(100),
  account_id uuid,
  login varchar(150),
  status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE','INACTIVE')),
  version bigint NOT NULL DEFAULT 0,
  request_id uuid NOT NULL,
  fingerprint varchar(200) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,account_id),
  UNIQUE(tenant_id,request_id),
  FOREIGN KEY(tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind),
  CHECK((account_id IS NULL AND login IS NULL) OR (account_id IS NOT NULL AND login IS NOT NULL))
);
CREATE INDEX guardian_phone ON archive.guardian(tenant_id,school_id,phone);
CREATE INDEX guardian_account ON archive.guardian(tenant_id,account_id);

-- 四、监护关系：绑定留痕，解绑不删除历史，便于回看“当时谁是主联系人”。
CREATE TABLE archive.guardian_student (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  guardian_id uuid NOT NULL,
  student_id uuid NOT NULL,
  is_primary boolean NOT NULL DEFAULT false,
  bound_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  bound_by uuid NOT NULL,
  unbound_at timestamptz,
  unbound_by uuid,
  version bigint NOT NULL DEFAULT 0,
  request_id uuid NOT NULL,
  fingerprint varchar(200) NOT NULL,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id),
  FOREIGN KEY(tenant_id,guardian_id) REFERENCES archive.guardian(tenant_id,id),
  FOREIGN KEY(tenant_id,student_id) REFERENCES archive.student(tenant_id,id)
);
CREATE UNIQUE INDEX guardian_student_open
  ON archive.guardian_student(tenant_id,guardian_id,student_id) WHERE unbound_at IS NULL;
CREATE UNIQUE INDEX guardian_student_primary
  ON archive.guardian_student(tenant_id,student_id) WHERE unbound_at IS NULL AND is_primary;
CREATE INDEX guardian_student_by_student ON archive.guardian_student(tenant_id,student_id);

-- 五、学习跟进回访：只追加，不做修改；到期待办按 next_follow_up_on 计算。
CREATE TABLE archive.student_followup (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  student_id uuid NOT NULL,
  school_id uuid NOT NULL,
  kind varchar(16) NOT NULL CHECK(kind IN ('PHONE','VISIT','ONLINE','OTHER')),
  summary varchar(400) NOT NULL CHECK(length(trim(summary))>0),
  followed_on date NOT NULL,
  next_follow_up_on date,
  created_by uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(200) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,created_by,request_id),
  FOREIGN KEY(tenant_id,student_id) REFERENCES archive.student(tenant_id,id),
  CHECK(next_follow_up_on IS NULL OR next_follow_up_on>=followed_on)
);
CREATE INDEX student_followup_student
  ON archive.student_followup(tenant_id,student_id,followed_on desc,id desc);
CREATE INDEX student_followup_due ON archive.student_followup(tenant_id,next_follow_up_on);

-- 五、请求去重：重置密码与解除监护关系要改写既有行，用独立请求表保证同一请求只生效一次。
CREATE TABLE archive.portal_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  action varchar(24) NOT NULL CHECK(action IN ('ACCOUNT_RESET','GUARDIAN_UNBIND')),
  resource_id uuid NOT NULL,
  fingerprint varchar(200) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,actor_id,request_id)
);

-- 六、租户隔离与应用授权：新表都按租户 RLS，门户账号只通过受控服务访问。
ALTER TABLE archive.student_account ENABLE ROW LEVEL SECURITY;
ALTER TABLE archive.student_account FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON archive.student_account
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE archive.guardian ENABLE ROW LEVEL SECURITY;
ALTER TABLE archive.guardian FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON archive.guardian
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE archive.guardian_student ENABLE ROW LEVEL SECURITY;
ALTER TABLE archive.guardian_student FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON archive.guardian_student
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE archive.portal_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE archive.portal_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON archive.portal_request
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE archive.student_followup ENABLE ROW LEVEL SECURITY;
ALTER TABLE archive.student_followup FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON archive.student_followup
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE ON archive.student_account TO ts_app;
GRANT SELECT,INSERT,UPDATE ON archive.guardian TO ts_app;
GRANT SELECT,INSERT,UPDATE ON archive.guardian_student TO ts_app;
GRANT SELECT,INSERT ON archive.student_followup TO ts_app;
GRANT SELECT,INSERT ON archive.portal_request TO ts_app;

-- 七、权限动作：学员账号维护、学习跟进查看/维护（按学校生效）。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''STUDENT_ACCOUNT_MAINTAIN'',''STUDENT_FOLLOWUP_READ'',''STUDENT_FOLLOWUP_MAINTAIN''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;

-- 八、失败/拒绝审计的动作目录同步扩展。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid='audit.operation_failure'::regclass
      AND c.conname='operation_failure_action_check'
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''STUDENT_ACCOUNT_CREATE'',''STUDENT_ACCOUNT_RESET'',''STUDENT_ACCOUNT_UNBIND'',''STUDENT_GUARDIAN_CREATE'',''STUDENT_GUARDIAN_BIND'',''STUDENT_GUARDIAN_UNBIND'',''STUDENT_FOLLOWUP_CREATE''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;

-- 九、档案审计的动作目录：门户账号、监护关系与学习跟进都写同一条学员事件流。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid='audit.student_event'::regclass
      AND c.conname='student_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.student_event DROP CONSTRAINT %I',rule.conname);
    EXECUTE format(
      'ALTER TABLE audit.student_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''STUDENT_ACCOUNT_CREATED'',''STUDENT_ACCOUNT_PASSWORD_RESET'',''STUDENT_ACCOUNT_UNBOUND'',''STUDENT_GUARDIAN_CREATED'',''STUDENT_GUARDIAN_LINKED'',''STUDENT_GUARDIAN_UNLINKED'',''STUDENT_FOLLOWUP_CREATED''))',
      rule.conname,rule.expression);
  END LOOP;
END $$;
