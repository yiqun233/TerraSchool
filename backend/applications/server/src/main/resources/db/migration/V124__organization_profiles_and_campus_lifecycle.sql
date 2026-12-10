-- 第二批 2A：学校/校区档案、租户城市大区字典与校区生命周期。
--
-- 设计取舍：
-- 1. 学校编码与校区编码都是业务识别字段，不是主键；缺省保持 NULL，不能用空串或伪造默认值。
-- 2. 学校城市保留旧库原始 City 文本（city），另以 city_code 可选关联租户城市字典；大区只从字典派生，
--    不把城市文本猜成大区，也不把校区“分组”混入地理大区。
-- 3. is_k12 可空：旧库缺值、未维护与本系统未填写都保持“未知”，不默认成 false。
-- 4. 校区负责人同时保留 manager_name 原姓名快照和 manager_employee_id 显式员工关联；员工停用后原姓名仍在。
-- 5. 城市字典是本批所需的最小公开契约，不做通用配置平台。

ALTER TABLE organization.unit
  ADD COLUMN code varchar(50)
    CHECK (code IS NULL OR (length(trim(code)) > 0 AND length(code) <= 50)),
  ADD COLUMN legacy_code_b varchar(50)
    CHECK (legacy_code_b IS NULL OR (length(trim(legacy_code_b)) > 0 AND length(legacy_code_b) <= 50)),
  ADD COLUMN full_name varchar(200)
    CHECK (full_name IS NULL OR (length(trim(full_name)) > 0 AND length(full_name) <= 200)),
  ADD COLUMN city varchar(100)
    CHECK (city IS NULL OR (length(trim(city)) > 0 AND length(city) <= 100)),
  ADD COLUMN city_code varchar(50),
  ADD COLUMN schoolmaster varchar(100)
    CHECK (schoolmaster IS NULL OR (length(trim(schoolmaster)) > 0 AND length(schoolmaster) <= 100)),
  ADD COLUMN is_k12 boolean,
  ADD COLUMN contact_phone varchar(50)
    CHECK (contact_phone IS NULL OR (length(trim(contact_phone)) > 0 AND length(contact_phone) <= 50)),
  ADD COLUMN manager_employee_id uuid;

-- 租户城市/大区字典：code 是稳定业务代码，name 可改；大区码和名称随城市保留。
CREATE TABLE organization.geo_city (
  id uuid NOT NULL DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  code varchar(50) NOT NULL CHECK (length(trim(code)) > 0 AND length(code) <= 50),
  name varchar(100) NOT NULL CHECK (length(trim(name)) > 0 AND length(name) <= 100),
  province_code varchar(50),
  province_name varchar(100),
  large_zone_code varchar(50),
  large_zone_name varchar(100),
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, id),
  UNIQUE (tenant_id, code),
  CHECK (province_name IS NULL OR length(trim(province_name)) > 0),
  CHECK (large_zone_name IS NULL OR length(trim(large_zone_name)) > 0)
);

ALTER TABLE organization.unit
  ADD CONSTRAINT unit_school_profile_only CHECK (
    kind = 'SCHOOL' OR (
      legacy_code_b IS NULL AND full_name IS NULL AND city IS NULL AND city_code IS NULL
      AND schoolmaster IS NULL AND is_k12 IS NULL
    )
  ),
  ADD CONSTRAINT unit_school_city FOREIGN KEY (tenant_id, city_code)
    REFERENCES organization.geo_city(tenant_id, code),
  ADD CONSTRAINT unit_campus_manager_employee FOREIGN KEY (tenant_id, school_id, manager_employee_id)
    REFERENCES organization.employee(tenant_id, school_id, id);

-- V73/V89 把校区专属字段写成 kind='CAMPUS' 或全空。本批学校要使用简称，新字段也要区分归属：
-- 地址/邮编/公交/负责人/坐标/证照/电话/员工关联仍只属于校区，简称允许学校和校区共用。
ALTER TABLE organization.unit DROP CONSTRAINT unit_campus_details_only;
ALTER TABLE organization.unit DROP CONSTRAINT unit_campus_profile_only;
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_campus_details_only CHECK (
    kind = 'CAMPUS' OR (
      address IS NULL AND postal_code IS NULL AND bus_routes IS NULL
      AND manager_name IS NULL AND longitude IS NULL AND latitude IS NULL
      AND school_license_number IS NULL AND contact_phone IS NULL AND manager_employee_id IS NULL
    )
  );

-- 编码唯一范围：学校在租户内唯一；校区在同一学校内唯一。NULL 可有多条，表示“未维护”，
-- 不把空串当编码，也不因重名无法区分而强制改名。
CREATE UNIQUE INDEX unit_school_code ON organization.unit(tenant_id, code)
  WHERE kind = 'SCHOOL' AND code IS NOT NULL;
CREATE UNIQUE INDEX unit_campus_code ON organization.unit(tenant_id, school_id, code)
  WHERE kind = 'CAMPUS' AND code IS NOT NULL;

ALTER TABLE organization.geo_city ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.geo_city FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.geo_city
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT, UPDATE ON organization.geo_city TO ts_app;
GRANT UPDATE(code, legacy_code_b, full_name, city, city_code, schoolmaster, is_k12, short_name)
  ON organization.unit TO ts_app;
GRANT UPDATE(contact_phone, manager_employee_id) ON organization.unit TO ts_app;

-- 失败审计动作：新增学校状态、校区状态/批量、城市字典维护；保留既有全部取值。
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
  'ORGANIZATION_CAMPUS_BATCH_STATUS','ORGANIZATION_GEO_CITY_UPDATE'));
