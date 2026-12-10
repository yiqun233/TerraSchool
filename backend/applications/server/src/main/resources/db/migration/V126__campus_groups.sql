-- 第二批 2B：学校内校区分组与可选单组归组。
--
-- 设计取舍：
-- 1. 分组是校区业务分组，用于学校内组织校区；不是城市字典派生出的地理大区，也不做分组价格。
-- 2. 旧系统 H_Area.Group_Code 是单值字段，所以这里采用“一个校区最多一个分组”的单组模型；未归组保持 NULL。
-- 3. 分组只能停用，不删除。停用只改 organization.campus_group.active，不级联修改校区 active、成员关系或
--    历史价格映射；未来分组价格继续引用同一 group id，旧成员关系保持不变。
-- 4. legacy_code 只承接旧库分组编码用于迁移对照，不由当前页面维护；旧价格表的 Area_Group_Code 可在后续
--    分组价格/迁移批次通过它映射，不在本批建立价格表。
-- 5. 新建分组使用持久请求身份；批量归组是“设置到目标分组/移出”的天然幂等动作，逐项按校区版本提交并返回结果。

CREATE TABLE organization.campus_group (
  id uuid NOT NULL DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  legacy_code varchar(50)
    CHECK (legacy_code IS NULL OR (length(trim(legacy_code)) > 0 AND length(legacy_code) <= 50)),
  name varchar(100) NOT NULL
    CHECK (length(trim(name)) > 0 AND length(name) <= 100),
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, id),
  UNIQUE (tenant_id, school_id, id),
  FOREIGN KEY (tenant_id, school_id, school_kind)
    REFERENCES organization.unit(tenant_id, id, kind)
);

-- 同校分组按可用状态、名称稳定排序；旧编码只在迁移映射时唯一。
CREATE INDEX campus_group_school
  ON organization.campus_group(tenant_id, school_id, active, name, id);
CREATE UNIQUE INDEX campus_group_legacy_code
  ON organization.campus_group(tenant_id, school_id, legacy_code)
  WHERE legacy_code IS NOT NULL;

-- 新建请求身份：同一账号同一 requestId 只创建一次，换参数重放拒绝；历史结果保留最初名称。
CREATE TABLE organization.campus_group_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  group_id uuid NOT NULL,
  name varchar(100) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, school_id, group_id)
    REFERENCES organization.campus_group(tenant_id, school_id, id)
);

ALTER TABLE organization.campus_group ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.campus_group FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.campus_group
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE organization.campus_group_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.campus_group_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.campus_group_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

-- 校区可选归组；学校/部门必须保持 NULL。联合外键同时阻止跨租户、跨学校归组。
ALTER TABLE organization.unit ADD COLUMN group_id uuid;
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_campus_group_only CHECK (kind = 'CAMPUS' OR group_id IS NULL);
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_campus_group_fk
  FOREIGN KEY (tenant_id, school_id, group_id)
  REFERENCES organization.campus_group(tenant_id, school_id, id);
CREATE INDEX unit_campus_group
  ON organization.unit(tenant_id, school_id, group_id)
  WHERE kind = 'CAMPUS' AND group_id IS NOT NULL;

GRANT SELECT, INSERT ON organization.campus_group TO ts_app;
GRANT UPDATE(name, active, version) ON organization.campus_group TO ts_app;
GRANT SELECT, INSERT ON organization.campus_group_request TO ts_app;
GRANT UPDATE(group_id) ON organization.unit TO ts_app;

-- 失败审计动作：新建、改名、停用/恢复、批量归组。保留既有全部取值。
ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check CHECK (action IN (
  'ORGANIZATION_CREATE','ORGANIZATION_RENAME','AUTHORIZATION_REPLACE','ROLE_TEMPLATE_CREATE',
  'ROLE_TEMPLATE_REPLACE','ACCOUNT_CREATE','ACCOUNT_STATUS','ACCOUNT_PASSWORD_RESET',
  'ACCOUNT_SESSIONS_REVOKE','ORGANIZATION_SCHOOL_CREATE','ORGANIZATION_SCHOOL_UPDATE',
  'ORGANIZATION_DICTIONARY_READ','ORGANIZATION_DICTIONARY_CREATE','ORGANIZATION_DICTIONARY_UPDATE',
  'EMPLOYEE_CREATE','EMPLOYEE_UPDATE','EMPLOYEE_ACCOUNT_BIND','PERSONNEL_UPDATE',
  'PERSONNEL_ATTACHMENT_CREATE','PERSONNEL_ATTACHMENT_READ','PERSONNEL_ATTACHMENT_REMOVE',
  'EMPLOYEE_EMAIL_UPDATE','PERSONNEL_EXTERNAL_UPDATE','TEACHER_CREATE','TEACHER_UPDATE',
  'TEACHER_QUALIFICATION_UPDATE','ROOM_CREATE','ROOM_UPDATE','STUDENT_CREATE','STUDENT_UPDATE',
  'STUDENT_ASSIGN','STUDENT_MERGE','STUDENT_MERGE_REVERSE','STUDENT_SENSITIVE_READ',
  'CURRICULUM_CREATE','CURRICULUM_UPDATE','PRODUCT_CREATE','PRODUCT_UPDATE','PRODUCT_GROUP_CREATE',
  'PRODUCT_GROUP_UPDATE','PRODUCT_GROUP_ASSIGN','PRICE_VERSION_CREATE','PRICE_VERSION_UPDATE',
  'PRICE_VERSION_PUBLISH','PRICE_VERSION_RETIRE','ENROLLMENT_CREATE','ENROLLMENT_APPROVE',
  'RECEIPT_CONFIRM','RECEIPT_VOID','ALLOCATION_CREATE','ALLOCATION_RELEASE','CLASS_CREATE',
  'CLASS_MEMBER_ADD','CLASS_CLOSE','CLASS_CANCEL','CLASS_CAPACITY_UPDATE','LESSON_CREATE',
  'LESSON_PUBLISH','LESSON_RESCHEDULE','LESSON_SWAP','MAKEUP_CREATE','SCHOOL_CLOSURE_CREATE',
  'SCHOOL_CLOSURE_CANCEL','ATTENDANCE_CONFIRM','LESSON_CLOSE','REFUND_HOURS','REFUND_PREPARE',
  'REFUND_PAID','REFUND_CANCEL','APPROVAL_POLICY','APPROVAL_REQUEST','APPROVAL_REQUEST_WITHDRAW',
  'APPROVAL_REQUEST_EXPIRE','APPROVAL_DECIDE','PERIOD_LOCK','PERIOD_UNLOCK','SCHEDULE_PREVIEW',
  'SCHEDULE_CONFIRM','RESOURCE_BLOCK_CREATE','RESOURCE_BLOCK_DELETE','SCHEDULE_POLICY_UPDATE',
  'ENROLLMENT_DISCOUNT','MIGRATION_STAGE','MIGRATION_DRY_RUN','MIGRATION_COMMIT','STUDENT_EXPORT',
  'CHANNEL_CREATE','CHANNEL_UPDATE','CUSTOMER_CREATE','CUSTOMER_CANCEL','CUSTOMER_PHONE_VIEW',
  'CUSTOMER_FOLLOWUP_CREATE','CUSTOMER_FOLLOWUP_READ','CUSTOMER_POOL_RELEASE','CUSTOMER_POOL_CLAIM',
  'CUSTOMER_POOL_READ','CUSTOMER_ASSIGN','CUSTOMER_MERGE','CUSTOMER_MERGE_REVERSE',
  'CUSTOMER_CONVERT_TO_STUDENT','CUSTOMER_RECYCLE_POLICY_UPDATE',
  'PRODUCT_CAMPUS_SCOPE',
  'CAMPUS_DISTANCE_UPDATE',
  'ORGANIZATION_SCHOOL_STATUS','ORGANIZATION_CAMPUS_STATUS',
  'ORGANIZATION_CAMPUS_BATCH_STATUS','ORGANIZATION_GEO_CITY_UPDATE',
  'ORGANIZATION_CAMPUS_GROUP_CREATE','ORGANIZATION_CAMPUS_GROUP_UPDATE',
  'ORGANIZATION_CAMPUS_GROUP_STATUS','ORGANIZATION_CAMPUS_GROUP_MEMBERS'));
