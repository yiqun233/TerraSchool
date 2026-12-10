-- A15-02 第二段：教室生命周期安全写入口、受影响课次待调整、临时不可用软撤销与请求幂等。
--
-- 设计取舍：
-- 1. “待调整”是课次之外的独立关联状态，不改写 teaching.lesson.status、时间、教师/教室和课时；
--    同一课次、教室和原因只保留一条未解除记录，处理/解除保留处理人、时间与说明。
-- 2. resource_block 只做软撤销：旧行 revoked_at 为空即视为未撤销，原因、资源、时段和历史原值都不改写。
--    旧 UI 未携带请求号时仍可登记；新 UI 可带请求号，同一账号原样重试返回同一条记录。
-- 3. 教室生命周期批量请求沿用“请求身份 + 完整指纹 + 逐项成功记录”的口径，和容量批量分开保存目标事实，
--    不把 active 或有效期混入容量请求的字段约束。
-- 4. 所有历史行保持可读；本迁移不使用 CURRENT_DATE/CURRENT_TIMESTAMP 回填旧业务事实。

-- 受教室生命周期、容量约束或临时不可用影响的未来课次，由教务持久化独立待调整关联。
CREATE TABLE teaching.lesson_adjustment (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  lesson_id uuid NOT NULL,
  room_id uuid NOT NULL,
  reason varchar(40) NOT NULL CHECK (reason IN (
    'ROOM_INACTIVE','ROOM_OUTSIDE_EFFECTIVE_PERIOD','ROOM_UNAVAILABLE','ROOM_CAPACITY_REDUCED'
  )),
  source varchar(40) NOT NULL CHECK (source IN ('ROOM_LIFECYCLE','ROOM_CAPACITY','RESOURCE_BLOCK')),
  status varchar(16) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','RESOLVED')),
  detail varchar(200),
  version bigint NOT NULL DEFAULT 0,
  created_by uuid,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  resolved_by uuid,
  resolved_at timestamptz,
  resolve_note varchar(200),
  UNIQUE(tenant_id,id),
  -- 待调整记录是历史事实：课次删除不得级联删除 OPEN/RESOLVED 记录；服务层先做显式检查。
  FOREIGN KEY (tenant_id,lesson_id) REFERENCES teaching.lesson(tenant_id,id) ON DELETE RESTRICT,
  FOREIGN KEY (tenant_id,room_id) REFERENCES organization.room(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  CHECK (status = 'OPEN' OR resolved_at IS NOT NULL)
);
COMMENT ON TABLE teaching.lesson_adjustment IS
  '教室生命周期/容量/临时不可用导致的未来课次待调整关联；不改写课次本体，处理时只关闭关联';
COMMENT ON COLUMN teaching.lesson_adjustment.reason IS
  '稳定业务原因码：停用、有效期外、临时不可用、容量降低';
COMMENT ON COLUMN teaching.lesson_adjustment.source IS
  '产生该关联的公开业务入口来源，便于追问';
CREATE UNIQUE INDEX lesson_adjustment_open_unique
  ON teaching.lesson_adjustment(tenant_id,lesson_id,room_id,reason)
  WHERE status = 'OPEN';
CREATE INDEX lesson_adjustment_school_status
  ON teaching.lesson_adjustment(tenant_id,school_id,status,created_at,id);
CREATE INDEX lesson_adjustment_room
  ON teaching.lesson_adjustment(tenant_id,room_id,status);

ALTER TABLE teaching.lesson_adjustment ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.lesson_adjustment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.lesson_adjustment
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT, UPDATE ON teaching.lesson_adjustment TO ts_app;

-- 临时不可用的登记身份、软撤销和历史版本。旧行保留原原因、资源和时段。
ALTER TABLE teaching.resource_block
  ADD COLUMN created_by uuid,
  ADD COLUMN request_id uuid,
  ADD COLUMN fingerprint varchar(64),
  ADD COLUMN revoked_at timestamptz,
  ADD COLUMN revoked_by uuid,
  ADD COLUMN version bigint NOT NULL DEFAULT 0;
COMMENT ON COLUMN teaching.resource_block.revoked_at IS
  '软撤销时间；为空表示仍未撤销，旧记录按此继续生效';
COMMENT ON COLUMN teaching.resource_block.revoked_by IS
  '撤销操作账号；撤销不删除或改写原原因、资源和时段';
COMMENT ON COLUMN teaching.resource_block.request_id IS
  '登记请求号；同一租户+账号内用于重试幂等，旧记录为空';
CREATE UNIQUE INDEX resource_block_request
  ON teaching.resource_block(tenant_id,created_by,request_id)
  WHERE request_id IS NOT NULL;
CREATE INDEX resource_block_revoked
  ON teaching.resource_block(tenant_id,school_id,revoked_at,block_date);

-- 教室生命周期批量请求：目标 active 与有效期是完整事实，和容量批量分开。
CREATE TABLE organization.room_lifecycle_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  school_id uuid NOT NULL,
  target_active boolean,
  target_effective_mode varchar(16) NOT NULL DEFAULT 'KEEP'
    CHECK (target_effective_mode IN ('KEEP','PERMANENT','PERIOD')),
  target_effective_from date,
  target_effective_to date,
  scope_ids uuid[] NOT NULL,
  scope_label varchar(120) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,actor_id,request_id),
  CHECK (target_active IS NOT NULL OR target_effective_mode <> 'KEEP'),
  CHECK ((target_effective_mode <> 'PERIOD'
      AND target_effective_from IS NULL AND target_effective_to IS NULL)
    OR (target_effective_mode = 'PERIOD'
      AND target_effective_from IS NOT NULL AND target_effective_to IS NOT NULL
      AND target_effective_from <= target_effective_to)),
  CHECK (cardinality(scope_ids) BETWEEN 1 AND 500),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);

CREATE TABLE organization.room_lifecycle_item (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  room_id uuid NOT NULL,
  version bigint NOT NULL CHECK (version >= 0),
  active boolean NOT NULL,
  effective_from date,
  effective_to date,
  completed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,actor_id,request_id,room_id),
  FOREIGN KEY (tenant_id,actor_id,request_id)
    REFERENCES organization.room_lifecycle_request(tenant_id,actor_id,request_id),
  FOREIGN KEY (tenant_id,room_id) REFERENCES organization.room(tenant_id,id)
);

ALTER TABLE organization.room_lifecycle_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.room_lifecycle_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.room_lifecycle_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE organization.room_lifecycle_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.room_lifecycle_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.room_lifecycle_item
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT ON organization.room_lifecycle_request TO ts_app;
GRANT SELECT, INSERT ON organization.room_lifecycle_item TO ts_app;

-- 教室生命周期 SQL 会同时更新 organization.room 的有效期两列。V9 已授予 active/version，
-- V128 已授予 code；这里只为 V129 新增的 effective_from/effective_to 补最小列级 UPDATE，
-- 不授予整表 UPDATE，也不扩大其他字段权限。
GRANT UPDATE(effective_from, effective_to) ON organization.room TO ts_app;

-- 成功审计动作：保留既有全部取值，只追加本段新增动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
      CHECK ((%s) OR action IN (''RESOURCE_BLOCK_CREATED'',''RESOURCE_BLOCK_REVOKED'',
      ''LESSON_ADJUSTMENT_RESOLVED''))', previous);
END $$;

-- 失败审计动作：教室生命周期预览/执行。保留既有全部取值。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='operation_failure_action_check' AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format('ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check
      CHECK ((%s) OR action IN (''ROOM_LIFECYCLE_PREVIEW'',''ROOM_LIFECYCLE'',
      ''LESSON_ADJUSTMENT_RESOLVE''))', previous);
END $$;
