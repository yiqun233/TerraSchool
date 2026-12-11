-- 教学 V196：报名预进班、整班合并与未进班监控的落地表与审计动作。
-- 预进班只是“拟进班”意向：登记时不写 teaching.enrollment_class，确认时才写正式在班关系。
-- 同一报名同一时刻只允许一条待确认记录，避免一个学员被同时预分到多个班。

CREATE TABLE teaching.class_preassignment (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  class_id uuid NOT NULL,
  note varchar(200),
  status varchar(16) NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING','CONFIRMED','CANCELED')),
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  version bigint NOT NULL DEFAULT 0,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  confirmed_at timestamptz,
  canceled_at timestamptz,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,created_by,request_id),
  CHECK ((status='CONFIRMED')=(confirmed_at IS NOT NULL)),
  CHECK ((status='CANCELED')=(canceled_at IS NOT NULL)),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
  FOREIGN KEY (tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE teaching.class_preassignment IS
  '报名预进班意向：登记待确认，确认后转入正式在班关系，取消保留记录便于追溯。';

-- 一个报名同时只能有一条待确认记录；已确认/已取消的历史记录不受限。
CREATE UNIQUE INDEX class_preassignment_pending
  ON teaching.class_preassignment(tenant_id,enrollment_id) WHERE status='PENDING';
CREATE INDEX class_preassignment_class ON teaching.class_preassignment(tenant_id,class_id,status,created_at DESC,id);
CREATE INDEX class_preassignment_enrollment ON teaching.class_preassignment(tenant_id,enrollment_id,created_at DESC,id);

ALTER TABLE teaching.class_preassignment ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.class_preassignment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.class_preassignment
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON teaching.class_preassignment TO ts_app;

-- 整班合并记录：保存首次迁移数量，使同一 requestId 的重放能返回首次结果。
CREATE TABLE teaching.class_merge (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  source_class_id uuid NOT NULL,
  target_class_id uuid NOT NULL,
  request_id uuid NOT NULL,
  migrated_members integer NOT NULL CHECK (migrated_members>=0),
  migrated_lessons integer NOT NULL CHECK (migrated_lessons>=0),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CHECK (source_class_id<>target_class_id),
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,created_by,request_id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,source_class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY (tenant_id,target_class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE teaching.class_merge IS
  '整班合并记录：留存源班、目标班与迁移数量，用于合并追溯和幂等重放。';
CREATE INDEX class_merge_source ON teaching.class_merge(tenant_id,source_class_id,created_at DESC,id);
CREATE INDEX class_merge_target ON teaching.class_merge(tenant_id,target_class_id,created_at DESC,id);

ALTER TABLE teaching.class_merge ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.class_merge FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.class_merge
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.class_merge TO ts_app;

-- 预进班确认等新请求类型的名字超过原有 20 字符上限，先放宽列宽再补约束。
ALTER TABLE teaching.creation_request ALTER COLUMN kind TYPE varchar(40);

-- 幂等服务要认得新增的请求类型；保留此前版本已有的全部取值。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='creation_request_kind_check'
      AND conrelid='teaching.creation_request'::regclass;
  ALTER TABLE teaching.creation_request DROP CONSTRAINT creation_request_kind_check;
  EXECUTE format('ALTER TABLE teaching.creation_request ADD CONSTRAINT creation_request_kind_check
      CHECK ((%s) OR kind IN (''CLASS_PREASSIGNMENT'',''CLASS_PREASSIGNMENT_CANCEL'',
      ''CLASS_PREASSIGNMENT_CONFIRM'',''CLASS_MERGE''))', previous);
END $$;

-- 教学审计动作：只追加本版新增的预进班与整班合并动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check'
      AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
      CHECK ((%s) OR action IN (''PREASSIGNED'',''PREASSIGNMENT_CONFIRMED'',
      ''PREASSIGNMENT_CANCELED'',''CLASS_MERGED''))', previous);
END $$;

-- 新动作必须同时进入角色授权与账号授权两处 CHECK，否则授权接口无法保存。
DO $$
DECLARE
  rule record;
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''CLASS_PREASSIGN'',''CLASS_MERGE''))',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
