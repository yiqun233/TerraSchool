-- 第二批 2B：部门层级、负责人、备注、旧库字段承接与停用检查。
--
-- 设计取舍：
-- 1. 部门仍是 organization.unit 的 kind='DEPARTMENT' 节点，不另建组织表。同校上下级用
--    parent_id 自关联；parent_id 为空表示学校直属部门。校区与部门平行，校区不得有父级。
-- 2. 父级联合外键同时约束租户、学校与父节点类型；自指由 CHECK 拒绝，循环由应用在同一机构
--    写锁内用递归查询拒绝。历史迁入不默默修树，异常数据保留原样供迁移对账。
-- 3. 负责人同时保留 leader_employee_id 显式员工关联和 leader_name 原姓名快照；员工改名或停用
--    后快照仍在。旧库 Leader_Code/Leader 分别落在 legacy_leader_code/leader_name 供迁移对照。
-- 4. 旧库 Code/School_Code/Parent_Code/Memo/Is_Valid 分别落在 legacy_code/legacy_school_code/
--    legacy_parent_code/remark/legacy_active；当前 code/name/active 是新系统字段，不能把旧值
--    直接冒充新事实。Teaching_Item_Code/Is_Partake_PR_Distribution 只留迁移线索；旧库
--    H_Department_Supervisor 监督人关系不在本批建立新权威表，待对应业务确认归属。
-- 5. 部门编码同校唯一；旧编码另建同校唯一索引，便于迁移映射，不与新编码混用。
-- 6. 新建部门使用独立请求账本保存输入与首次结果；同一请求身份换参数拒绝，结果未确认时可原样重试。
-- 7. 部门停用只改自身 active，不级联下级、成员或历史关系；停用前由应用检查活跃下级与在职员工，
--    没有接入的待办/资源/教学来源在公开阻断预览中明确列为“待联动”，不伪造已覆盖。

ALTER TABLE organization.unit
  ADD COLUMN parent_id uuid,
  ADD COLUMN parent_kind varchar(20),
  ADD COLUMN remark varchar(500)
    CHECK (remark IS NULL OR (length(trim(remark)) > 0 AND length(remark) <= 500)),
  ADD COLUMN leader_employee_id uuid,
  ADD COLUMN leader_name varchar(100)
    CHECK (leader_name IS NULL OR (length(trim(leader_name)) > 0 AND length(leader_name) <= 100)),
  ADD COLUMN legacy_code varchar(50)
    CHECK (legacy_code IS NULL OR length(legacy_code) <= 50),
  ADD COLUMN legacy_school_code varchar(50)
    CHECK (legacy_school_code IS NULL OR length(legacy_school_code) <= 50),
  ADD COLUMN legacy_parent_code varchar(50)
    CHECK (legacy_parent_code IS NULL OR length(legacy_parent_code) <= 50),
  ADD COLUMN legacy_memo varchar(500)
    CHECK (legacy_memo IS NULL OR length(legacy_memo) <= 500),
  ADD COLUMN legacy_leader_code varchar(50)
    CHECK (legacy_leader_code IS NULL OR length(legacy_leader_code) <= 50),
  ADD COLUMN legacy_leader_name varchar(100)
    CHECK (legacy_leader_name IS NULL OR length(legacy_leader_name) <= 100),
  ADD COLUMN legacy_active boolean,
  ADD COLUMN legacy_teaching_item_code varchar(50)
    CHECK (legacy_teaching_item_code IS NULL OR length(legacy_teaching_item_code) <= 50),
  ADD COLUMN legacy_pr_distribution boolean;

-- 层级只属于部门：学校/校区不能带 parent 或旧部门字段；父级为空时 parent_kind 也必须为空。
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_department_parent_kind CHECK (
    (parent_id IS NULL AND parent_kind IS NULL)
    OR (kind = 'DEPARTMENT' AND parent_id IS NOT NULL AND parent_kind = 'DEPARTMENT')
  ),
  -- 上面的复合表达式在 parent_kind IS NULL 时可能得到 UNKNOWN，而 CHECK 会放行 UNKNOWN；
  -- 复合外键 MATCH SIMPLE 也会跳过含 NULL 的引用。这里显式断言必须非空，堵住“有父级但缺类型”的漏口。
  ADD CONSTRAINT unit_department_parent_kind_not_null CHECK (
    parent_id IS NULL OR parent_kind IS NOT NULL
  ),
  ADD CONSTRAINT unit_department_parent_not_self CHECK (parent_id IS NULL OR parent_id <> id),
  ADD CONSTRAINT unit_department_fields_only CHECK (
    kind = 'DEPARTMENT' OR (
      parent_id IS NULL AND parent_kind IS NULL AND remark IS NULL
      AND leader_employee_id IS NULL AND leader_name IS NULL
      AND legacy_code IS NULL AND legacy_school_code IS NULL
      AND legacy_parent_code IS NULL AND legacy_memo IS NULL
      AND legacy_leader_code IS NULL AND legacy_leader_name IS NULL
      AND legacy_active IS NULL AND legacy_teaching_item_code IS NULL
      AND legacy_pr_distribution IS NULL
    )
  ),
  ADD CONSTRAINT unit_department_parent_fk
    FOREIGN KEY (tenant_id, parent_id, school_id, parent_kind)
    REFERENCES organization.unit(tenant_id, id, school_id, kind),
  ADD CONSTRAINT unit_department_leader_fk
    FOREIGN KEY (tenant_id, school_id, leader_employee_id)
    REFERENCES organization.employee(tenant_id, school_id, id);

-- 同校部门编码唯一；NULL 表示未维护，不把空串当编码。
CREATE UNIQUE INDEX unit_department_code
  ON organization.unit(tenant_id, school_id, code)
  WHERE kind = 'DEPARTMENT' AND code IS NOT NULL;
-- 旧部门编码只用于迁移对照，和当前编码分开唯一，避免旧值覆盖新编码。
CREATE UNIQUE INDEX unit_department_legacy_code
  ON organization.unit(tenant_id, school_id, legacy_code)
  WHERE kind = 'DEPARTMENT' AND legacy_code IS NOT NULL;
CREATE INDEX unit_department_parent
  ON organization.unit(tenant_id, school_id, parent_id)
  WHERE kind = 'DEPARTMENT';
CREATE INDEX unit_department_leader
  ON organization.unit(tenant_id, school_id, leader_employee_id)
  WHERE kind = 'DEPARTMENT' AND leader_employee_id IS NOT NULL;
CREATE INDEX unit_department_directory
  ON organization.unit(tenant_id, school_id, active, name)
  WHERE kind = 'DEPARTMENT';

-- 新建部门的持久请求身份：同一账号同一 requestId 只创建一次，换参数重放拒绝；
-- 保存首次输入与首次返回，结果未确认时可原样重试，不把后来改名/调整上级的结果冒充首次创建。
CREATE TABLE organization.department_creation_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  input_json jsonb NOT NULL,
  created_json jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id)
);

ALTER TABLE organization.department_creation_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.department_creation_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.department_creation_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT ON organization.department_creation_request TO ts_app;

-- 批量调整上级/启停的持久请求身份与逐项成功结果。
--
-- 设计取舍与 A04/A05 的校区批量协议一致：
-- 1. 按租户+操作账号+requestId 唯一；动作、学校、目标上级/状态和所选部门及各自确认版本生成参数指纹。
--    换参数重放直接拒绝，不能借旧请求号改操作另一批部门或另一目标。
-- 2. 首次请求的部门顺序与各项目标版本持久化；响应丢失后重发同一请求沿用原参数，已成功项返回当时结果，
--    不再用原版本重新写入，失败项才继续续办。
-- 3. 成功项与业务写入同事务提交；回滚时逐项成功记录一起回滚，不会把未提交的修改当成已完成。
-- 4. 读取历史结果仍按当前账号重新授权并限定请求学校；条目通过复合外键绑定同校 DEPARTMENT 节点。
CREATE TABLE organization.department_batch_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  action varchar(16) NOT NULL CHECK (action IN ('PARENT','STATUS')),
  school_id uuid NOT NULL,
  parent_id uuid,
  target_active boolean,
  department_ids uuid[] NOT NULL,
  expected_versions bigint[] NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  CHECK (cardinality(department_ids) BETWEEN 1 AND 500),
  CHECK (cardinality(expected_versions) = cardinality(department_ids)),
  CHECK (action = 'PARENT' OR (parent_id IS NULL AND target_active IS NOT NULL)),
  CHECK (action = 'STATUS' OR target_active IS NULL),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);

CREATE TABLE organization.department_batch_item (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  department_id uuid NOT NULL,
  school_id uuid NOT NULL,
  department_kind varchar(20) NOT NULL DEFAULT 'DEPARTMENT'
    CHECK (department_kind = 'DEPARTMENT'),
  version bigint NOT NULL CHECK (version >= 0),
  parent_id uuid,
  active boolean NOT NULL,
  completed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id, department_id),
  FOREIGN KEY (tenant_id, actor_id, request_id)
    REFERENCES organization.department_batch_request(tenant_id, actor_id, request_id),
  -- 联合外键同时限定租户、学校、节点类型：历史成功项不能指向他校或非部门节点。
  FOREIGN KEY (tenant_id, department_id, school_id, department_kind)
    REFERENCES organization.unit(tenant_id, id, school_id, kind)
);

ALTER TABLE organization.department_batch_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.department_batch_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.department_batch_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE organization.department_batch_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.department_batch_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.department_batch_item
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT ON organization.department_batch_request TO ts_app;
GRANT SELECT, INSERT ON organization.department_batch_item TO ts_app;
GRANT UPDATE(parent_id, parent_kind, remark, leader_employee_id, leader_name)
  ON organization.unit TO ts_app;

-- 失败审计动作：部门新建、资料/负责人、上级调整、停用/恢复及批量逐项动作。保留既有全部取值。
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
  'CHANNEL_CREATE','CHANNEL_UPDATE','CHANNEL_CONTACT_VIEW','CUSTOMER_CREATE','CUSTOMER_CANCEL',
  'CUSTOMER_PHONE_VIEW',
  'CUSTOMER_FOLLOWUP_CREATE','CUSTOMER_FOLLOWUP_READ','CUSTOMER_POOL_RELEASE','CUSTOMER_POOL_CLAIM',
  'CUSTOMER_POOL_READ','CUSTOMER_ASSIGN','CUSTOMER_MERGE','CUSTOMER_MERGE_REVERSE',
  'CUSTOMER_CONVERT_TO_STUDENT','CUSTOMER_RECYCLE_POLICY_UPDATE',
  'CUSTOMER_CONVERSION_POLICY_UPDATE',
  'PRODUCT_CAMPUS_SCOPE',
  'CAMPUS_DISTANCE_UPDATE',
  'ORGANIZATION_SCHOOL_STATUS','ORGANIZATION_CAMPUS_STATUS',
  'ORGANIZATION_CAMPUS_BATCH_STATUS','ORGANIZATION_GEO_CITY_UPDATE',
  'ORGANIZATION_CAMPUS_GROUP_CREATE','ORGANIZATION_CAMPUS_GROUP_UPDATE',
  'ORGANIZATION_CAMPUS_GROUP_STATUS','ORGANIZATION_CAMPUS_GROUP_MEMBERS',
  'ORGANIZATION_DEPARTMENT_CREATE','ORGANIZATION_DEPARTMENT_UPDATE',
  'ORGANIZATION_DEPARTMENT_PARENT','ORGANIZATION_DEPARTMENT_STATUS',
  'ORGANIZATION_DEPARTMENT_BATCH_PARENT','ORGANIZATION_DEPARTMENT_BATCH_STATUS'));
