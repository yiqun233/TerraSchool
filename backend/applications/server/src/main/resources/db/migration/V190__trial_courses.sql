-- 招生 B08-01：试听体验课闭环（课程维护 → 预约签到 → 转报名）。
-- 试听不走审批引擎：课程属校区、跨校不可见；预约按课程时段计容量，同一客户同一课程同一时段只保留一条有效预约。

CREATE TABLE admissions.trial_course (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  name varchar(120) NOT NULL CHECK (length(trim(name)) > 0),
  subject varchar(60),
  duration_minutes integer NOT NULL CHECK (duration_minutes BETWEEN 15 AND 480),
  capacity integer NOT NULL CHECK (capacity BETWEEN 1 AND 500),
  status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','INACTIVE')),
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_by uuid NOT NULL,
  -- 新建是写命令：按请求号幂等，换内容重放报 IDEMPOTENCY_MISMATCH。
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,created_by,request_id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE admissions.trial_course IS
  '试听课程：隶属单个校区，容量与时长在维护时固定，跨校不可见。';

CREATE INDEX trial_course_school ON admissions.trial_course(tenant_id,school_id,status,name,id);

CREATE TABLE admissions.trial_booking (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  trial_course_id uuid NOT NULL,
  scheduled_at timestamptz NOT NULL,
  advisor_id uuid NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'BOOKED'
    CHECK (status IN ('BOOKED','ATTENDED','NO_SHOW','CANCELED','CONVERTED')),
  result_note varchar(500),
  enrollment_id uuid,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  -- 签到状态与转报名是独立写命令：各自留存请求号与指纹，同请求号重放返回同一结果。
  status_request_id uuid,
  status_fingerprint varchar(64) CHECK (status_fingerprint IS NULL OR length(status_fingerprint)=64),
  convert_request_id uuid,
  convert_fingerprint varchar(64) CHECK (convert_fingerprint IS NULL OR length(convert_fingerprint)=64),
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_by uuid NOT NULL,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,created_by,request_id),
  CHECK (status <> 'CONVERTED' OR enrollment_id IS NOT NULL),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,customer_id) REFERENCES admissions.customer(tenant_id,id),
  FOREIGN KEY (tenant_id,trial_course_id) REFERENCES admissions.trial_course(tenant_id,id),
  FOREIGN KEY (tenant_id,advisor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
COMMENT ON TABLE admissions.trial_booking IS
  '试听预约：BOOKED/ATTENDED/NO_SHOW/CANCELED/CONVERTED 五态；转报名成功后置 CONVERTED 并关联生成的报名。';

-- 同一客户同一课程同一时段只允许一条非取消预约；取消后可重新预约。
CREATE UNIQUE INDEX trial_booking_active_slot
  ON admissions.trial_booking(tenant_id,customer_id,trial_course_id,scheduled_at)
  WHERE status <> 'CANCELED';
CREATE INDEX trial_booking_school_time ON admissions.trial_booking(tenant_id,school_id,scheduled_at,id);
CREATE INDEX trial_booking_course_time
  ON admissions.trial_booking(tenant_id,trial_course_id,scheduled_at);

ALTER TABLE admissions.trial_course ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.trial_course FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.trial_course
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE admissions.trial_booking ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.trial_booking FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.trial_booking
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON admissions.trial_course TO ts_app;
GRANT SELECT,INSERT,UPDATE ON admissions.trial_booking TO ts_app;

-- 试听事件审计：课程维护、预约、签到与转报名各记一条，含请求号与变更字段。
CREATE TABLE audit.trial_event (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  school_id uuid NOT NULL,
  trial_course_id uuid,
  trial_booking_id uuid,
  action varchar(20) NOT NULL CHECK (action IN (
    'COURSE_CREATED','COURSE_UPDATED','BOOKED','ATTENDED','NO_SHOW','CANCELED','CONVERTED')),
  changed_fields varchar(200) NOT NULL DEFAULT '',
  detail varchar(500),
  request_id uuid,
  trace_id uuid NOT NULL,
  happened_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE audit.trial_event IS '试听课程与预约的审计事件；每次写命令一条，随业务事务提交。';
ALTER TABLE audit.trial_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.trial_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON audit.trial_event
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT INSERT ON audit.trial_event TO ts_app;

-- 新增动作码要同时进入角色授权与账号授权两处 CHECK，否则授权接口无法保存试听动作。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''TRIAL_READ'',''TRIAL_MAINTAIN''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
