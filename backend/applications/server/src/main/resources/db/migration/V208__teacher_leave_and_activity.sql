-- W5 教师休假审批与活动酬劳（F16-01/F16-02）。
-- 休假：教师/教务登记申请，教务审批通过后按天写入 teaching.resource_block 形成排课占用，
-- 撤销休假时软撤销这些占用；额度按教师+年度+类型维护，用于审批时的余额校验。
-- 活动：登记教师活动与非教务课时，同样形成资源占用，并按小时或固定额计算酬劳与有效课时。

CREATE TABLE teaching.teacher_leave_request (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  leave_type varchar(20) NOT NULL
    CHECK (leave_type IN ('PERSONAL','SICK','ANNUAL','OTHER')),
  starts_on date NOT NULL,
  ends_on date NOT NULL,
  starts_at time,
  ends_at time,
  reason varchar(200) NOT NULL CHECK (length(trim(reason)) > 0),
  status varchar(16) NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING','APPROVED','REJECTED','CANCELLED')),
  decided_by uuid,
  decided_at timestamptz,
  decision_note varchar(200),
  decision_request_id uuid,
  decision_fingerprint varchar(64),
  occupancy_block_ids uuid[] NOT NULL DEFAULT '{}',
  created_by uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE (tenant_id, id),
  CHECK (ends_on >= starts_on),
  CHECK ((starts_at IS NULL) = (ends_at IS NULL)),
  CHECK (starts_at IS NULL OR ends_at > starts_at),
  CHECK (starts_at IS NULL OR ends_on = starts_on),
  CHECK ((status = 'PENDING') = (decided_at IS NULL)),
  FOREIGN KEY (tenant_id, school_id, teacher_id)
    REFERENCES organization.teacher (tenant_id, school_id, id)
);
COMMENT ON TABLE teaching.teacher_leave_request IS
  '教师休假申请：PENDING 待审批、APPROVED 已批准并写入排课占用、REJECTED 已驳回、CANCELLED 已撤销。';
COMMENT ON COLUMN teaching.teacher_leave_request.occupancy_block_ids IS
  '审批通过时生成的 teaching.resource_block 编号；撤销休假时逐条软撤销。';
COMMENT ON COLUMN teaching.teacher_leave_request.starts_at IS
  '半天假的具体起止时间；整日休假为空，跨天休假必须为空。';
CREATE UNIQUE INDEX teacher_leave_request_command
  ON teaching.teacher_leave_request(tenant_id, created_by, request_id);
CREATE INDEX teacher_leave_request_page
  ON teaching.teacher_leave_request(tenant_id, school_id, status, starts_on);
CREATE INDEX teacher_leave_request_teacher
  ON teaching.teacher_leave_request(tenant_id, teacher_id, starts_on);

CREATE TABLE teaching.teacher_leave_entitlement (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  leave_year integer NOT NULL CHECK (leave_year BETWEEN 2000 AND 2100),
  leave_type varchar(20) NOT NULL
    CHECK (leave_type IN ('PERSONAL','SICK','ANNUAL','OTHER')),
  allotted_days numeric(5,1) NOT NULL CHECK (allotted_days >= 0 AND allotted_days <= 366),
  note varchar(200),
  created_by uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, school_id, teacher_id, leave_year, leave_type),
  FOREIGN KEY (tenant_id, school_id, teacher_id)
    REFERENCES organization.teacher (tenant_id, school_id, id)
);
COMMENT ON TABLE teaching.teacher_leave_entitlement IS
  '教师年度休假额度：按教师+年度+类型唯一；未维护额度时不校验余额，只记录已用天数。';

CREATE TABLE teaching.teacher_leave_entitlement_change (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  entitlement_id uuid NOT NULL,
  allotted_days numeric(5,1) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id)
);
COMMENT ON TABLE teaching.teacher_leave_entitlement_change IS
  '额度设置的请求号台账：同一账号原样重试返回原结果，指纹不同报幂等冲突，同时保留额度变更流水。';

CREATE TABLE teaching.teacher_activity (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  activity_type varchar(20) NOT NULL
    CHECK (activity_type IN ('TRAINING','MEETING','DUTY','OTHER')),
  title varchar(100) NOT NULL CHECK (length(trim(title)) > 0),
  activity_date date NOT NULL,
  starts_at time NOT NULL,
  ends_at time NOT NULL,
  counts_as_teaching boolean NOT NULL DEFAULT false,
  pay_mode varchar(16) NOT NULL CHECK (pay_mode IN ('HOURLY','FLAT')),
  hourly_rate numeric(10,2) CHECK (hourly_rate >= 0),
  flat_amount numeric(10,2) CHECK (flat_amount >= 0),
  pay_amount numeric(10,2) NOT NULL CHECK (pay_amount >= 0),
  note varchar(200),
  status varchar(16) NOT NULL DEFAULT 'RECORDED'
    CHECK (status IN ('RECORDED','CANCELLED')),
  occupancy_block_id uuid,
  created_by uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE (tenant_id, id),
  CHECK (ends_at > starts_at),
  CHECK ((pay_mode = 'HOURLY') = (hourly_rate IS NOT NULL)),
  CHECK ((pay_mode = 'FLAT') = (flat_amount IS NOT NULL)),
  FOREIGN KEY (tenant_id, school_id, teacher_id)
    REFERENCES organization.teacher (tenant_id, school_id, id)
);
COMMENT ON TABLE teaching.teacher_activity IS
  '教师活动与非教务课时：登记占用并计算酬劳；counts_as_teaching 标记是否计入有效课时统计。';
COMMENT ON COLUMN teaching.teacher_activity.occupancy_block_id IS
  '登记时写入的 teaching.resource_block 编号；撤销活动时软撤销该占用。';
CREATE UNIQUE INDEX teacher_activity_command
  ON teaching.teacher_activity(tenant_id, created_by, request_id);
CREATE INDEX teacher_activity_page
  ON teaching.teacher_activity(tenant_id, school_id, activity_date);
CREATE INDEX teacher_activity_teacher
  ON teaching.teacher_activity(tenant_id, teacher_id, activity_date);

DO $policies$
DECLARE tab text;
BEGIN
  FOR tab IN SELECT unnest(ARRAY['teacher_leave_request','teacher_leave_entitlement',
    'teacher_leave_entitlement_change','teacher_activity']) LOOP
    EXECUTE format('ALTER TABLE teaching.%I ENABLE ROW LEVEL SECURITY',tab);
    EXECUTE format('ALTER TABLE teaching.%I FORCE ROW LEVEL SECURITY',tab);
    EXECUTE format('CREATE POLICY tenant_scope ON teaching.%I USING(tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid) WITH CHECK(tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid)',tab);
  END LOOP;
END;
$policies$;

GRANT SELECT, INSERT, UPDATE ON teaching.teacher_leave_request TO ts_app;
GRANT SELECT, INSERT, UPDATE ON teaching.teacher_leave_entitlement TO ts_app;
GRANT SELECT, INSERT ON teaching.teacher_leave_entitlement_change TO ts_app;
GRANT SELECT, INSERT, UPDATE ON teaching.teacher_activity TO ts_app;

-- 成功审计动作：保留既有全部取值，只追加教师休假与活动动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
      CHECK ((%s) OR action IN (''TEACHER_LEAVE_REQUESTED'',''TEACHER_LEAVE_APPROVED'',
      ''TEACHER_LEAVE_REJECTED'',''TEACHER_LEAVE_CANCELLED'',
      ''TEACHER_LEAVE_ENTITLEMENT_SET'',''TEACHER_ACTIVITY_RECORDED'',
      ''TEACHER_ACTIVITY_CANCELLED''))',
      previous);
END $$;
