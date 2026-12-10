-- A15-01 教室档案与容量：业务编码、旧值承接、容量预览与按所选教室的批量维护。
--
-- 设计取舍：
-- 1. code 是当前业务识别字段，同一学校内非空唯一，空值表示未维护；不用名称充当身份，也不把同名教室强制改名。
-- 2. legacy_* 只承接旧库原值（普通/最大容量、旧编码、旧校区标识和容量取数方式），本批不导入、不回填、不参与
--    当前排课判断；正式映射在试用数据准备阶段核对。历史 0 容量仍保留为 0，不静默改成 NULL 或新值。
-- 3. 容量降低的预览令牌和受影响课次由教务投影实时计算，不在组织表复制课次或另建不可用记录。
-- 4. 批量请求身份与成功项分开持久化：同一请求原样重试返回历史成功结果，只续办未成功项；每项仍独立事务和审计。

ALTER TABLE organization.room
  ADD COLUMN code varchar(50)
    CHECK (code IS NULL OR (length(trim(code)) > 0 AND length(code) <= 50)),
  ADD COLUMN legacy_code varchar(50),
  ADD COLUMN legacy_normal_capacity integer,
  ADD COLUMN legacy_max_capacity integer,
  ADD COLUMN legacy_campus_code varchar(50),
  ADD COLUMN legacy_capacity_mode varchar(20);

COMMENT ON COLUMN organization.room.code IS '当前教室业务编码；同一学校非空唯一，NULL 表示未维护';
COMMENT ON COLUMN organization.room.legacy_code IS '旧库教室编码原值；本批不导入，供试用前对账';
COMMENT ON COLUMN organization.room.legacy_normal_capacity IS '旧库普通容量原值；不参与当前容量判断';
COMMENT ON COLUMN organization.room.legacy_max_capacity IS '旧库最大容量原值；不参与当前容量判断';
COMMENT ON COLUMN organization.room.legacy_campus_code IS '旧库校区/区域标识原值；不自动映射成当前校区';
COMMENT ON COLUMN organization.room.legacy_capacity_mode IS '旧库容量取数方式（普通/最大或源配置标识）；不自动折算';

CREATE UNIQUE INDEX room_school_code ON organization.room(tenant_id, school_id, code)
  WHERE code IS NOT NULL;
CREATE INDEX room_school_campus ON organization.room(tenant_id, school_id, campus_id, name, id);
ALTER TABLE organization.room ADD UNIQUE(tenant_id, id);

GRANT UPDATE(code) ON organization.room TO ts_app;

CREATE TABLE organization.room_batch_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  school_id uuid NOT NULL,
  target_campus_id uuid,
  target_capacity integer CHECK (target_capacity IS NULL OR target_capacity BETWEEN 1 AND 100000),
  scope_ids uuid[] NOT NULL,
  scope_label varchar(120) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  CHECK (target_campus_id IS NOT NULL OR target_capacity IS NOT NULL),
  CHECK (cardinality(scope_ids) BETWEEN 1 AND 500),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);

CREATE TABLE organization.room_batch_item (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  room_id uuid NOT NULL,
  version bigint NOT NULL CHECK (version >= 0),
  capacity integer CHECK (capacity IS NULL OR capacity BETWEEN 0 AND 100000),
  campus_id uuid,
  completed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id, room_id),
  FOREIGN KEY (tenant_id, actor_id, request_id)
    REFERENCES organization.room_batch_request(tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, room_id) REFERENCES organization.room(tenant_id, id)
);

ALTER TABLE organization.room_batch_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.room_batch_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.room_batch_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE organization.room_batch_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.room_batch_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.room_batch_item
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT ON organization.room_batch_request TO ts_app;
GRANT SELECT, INSERT ON organization.room_batch_item TO ts_app;

-- 失败审计动作：教室批量预览和执行。保留既有全部取值。
ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check CHECK (action IN (
  'ORGANIZATION_CREATE','ORGANIZATION_RENAME','AUTHORIZATION_REPLACE','ROLE_TEMPLATE_CREATE',
  'ROLE_TEMPLATE_REPLACE','ACCOUNT_CREATE','ACCOUNT_STATUS','ACCOUNT_PASSWORD_RESET',
  'ACCOUNT_SESSIONS_REVOKE','ORGANIZATION_SCHOOL_CREATE','ORGANIZATION_SCHOOL_UPDATE',
  'ORGANIZATION_DICTIONARY_READ','ORGANIZATION_DICTIONARY_CREATE','ORGANIZATION_DICTIONARY_UPDATE',
  'EMPLOYEE_CREATE','EMPLOYEE_UPDATE','EMPLOYEE_ACCOUNT_BIND','PERSONNEL_UPDATE',
  'PERSONNEL_ATTACHMENT_CREATE','PERSONNEL_ATTACHMENT_READ','PERSONNEL_ATTACHMENT_REMOVE',
  'EMPLOYEE_EMAIL_UPDATE','PERSONNEL_EXTERNAL_UPDATE','TEACHER_CREATE','TEACHER_UPDATE',
  'TEACHER_QUALIFICATION_UPDATE','ROOM_CREATE','ROOM_UPDATE','ROOM_BATCH_PREVIEW','ROOM_BATCH',
  'STUDENT_CREATE','STUDENT_UPDATE','STUDENT_ASSIGN','STUDENT_MERGE','STUDENT_MERGE_REVERSE',
  'STUDENT_SENSITIVE_READ','CURRICULUM_CREATE','CURRICULUM_UPDATE','PRODUCT_CREATE',
  'PRODUCT_UPDATE','PRODUCT_GROUP_CREATE','PRODUCT_GROUP_UPDATE','PRODUCT_GROUP_ASSIGN',
  'PRICE_VERSION_CREATE','PRICE_VERSION_UPDATE','PRICE_VERSION_PUBLISH','PRICE_VERSION_RETIRE',
  'ENROLLMENT_CREATE','ENROLLMENT_APPROVE','RECEIPT_CONFIRM','RECEIPT_VOID','ALLOCATION_CREATE',
  'ALLOCATION_RELEASE','CLASS_CREATE','CLASS_MEMBER_ADD','CLASS_CLOSE','CLASS_CANCEL',
  'CLASS_CAPACITY_UPDATE','LESSON_CREATE','LESSON_PUBLISH','LESSON_RESCHEDULE','LESSON_SWAP',
  'MAKEUP_CREATE','SCHOOL_CLOSURE_CREATE','SCHOOL_CLOSURE_CANCEL','ATTENDANCE_CONFIRM',
  'LESSON_CLOSE','REFUND_HOURS','REFUND_PREPARE','REFUND_PAID','REFUND_CANCEL','APPROVAL_POLICY',
  'APPROVAL_REQUEST','APPROVAL_REQUEST_WITHDRAW','APPROVAL_REQUEST_EXPIRE','APPROVAL_DECIDE',
  'PERIOD_LOCK','PERIOD_UNLOCK','SCHEDULE_PREVIEW','SCHEDULE_CONFIRM','RESOURCE_BLOCK_CREATE',
  'RESOURCE_BLOCK_DELETE','SCHEDULE_POLICY_UPDATE','ENROLLMENT_DISCOUNT','MIGRATION_STAGE',
  'MIGRATION_DRY_RUN','MIGRATION_COMMIT','STUDENT_EXPORT','CHANNEL_CREATE','CHANNEL_UPDATE',
  'CHANNEL_CONTACT_VIEW','CUSTOMER_CREATE','CUSTOMER_CANCEL','CUSTOMER_PHONE_VIEW',
  'CUSTOMER_FOLLOWUP_CREATE','CUSTOMER_FOLLOWUP_READ','CUSTOMER_POOL_RELEASE',
  'CUSTOMER_POOL_CLAIM','CUSTOMER_POOL_READ','CUSTOMER_ASSIGN','CUSTOMER_MERGE',
  'CUSTOMER_MERGE_REVERSE','CUSTOMER_CONVERT_TO_STUDENT','CUSTOMER_RECYCLE_POLICY_UPDATE',
  'CUSTOMER_CONVERSION_POLICY_UPDATE','PRODUCT_CAMPUS_SCOPE','CAMPUS_DISTANCE_UPDATE',
  'ORGANIZATION_SCHOOL_STATUS','ORGANIZATION_CAMPUS_STATUS',
  'ORGANIZATION_CAMPUS_BATCH_STATUS','ORGANIZATION_GEO_CITY_UPDATE',
  'ORGANIZATION_CAMPUS_GROUP_CREATE','ORGANIZATION_CAMPUS_GROUP_UPDATE',
  'ORGANIZATION_CAMPUS_GROUP_STATUS','ORGANIZATION_CAMPUS_GROUP_MEMBERS',
  'ORGANIZATION_DEPARTMENT_CREATE','ORGANIZATION_DEPARTMENT_UPDATE',
  'ORGANIZATION_DEPARTMENT_PARENT','ORGANIZATION_DEPARTMENT_STATUS',
  'ORGANIZATION_DEPARTMENT_BATCH_PARENT','ORGANIZATION_DEPARTMENT_BATCH_STATUS'));
