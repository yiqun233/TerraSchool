-- 合同模板按学校维护稳定身份、不可变发布版本及明确的校区/产品适用范围。
CREATE TABLE enrollment.contract_template_catalog (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  name varchar(100) NOT NULL CHECK (length(trim(name)) BETWEEN 1 AND 100),
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 1,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, school_id, name),
  UNIQUE (tenant_id, school_id, id),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit (tenant_id, id)
);

CREATE TABLE enrollment.contract_template_version (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  template_id uuid NOT NULL,
  revision bigint NOT NULL CHECK (revision > 0),
  title varchar(120) NOT NULL CHECK (length(trim(title)) BETWEEN 1 AND 120),
  terms text NOT NULL CHECK (length(trim(terms)) BETWEEN 1 AND 16000),
  all_campuses boolean NOT NULL DEFAULT false,
  all_products boolean NOT NULL DEFAULT false,
  status varchar(12) NOT NULL CHECK (status IN ('DRAFT', 'PUBLISHED')),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  published_by uuid,
  published_at timestamptz,
  PRIMARY KEY (tenant_id, template_id, revision),
  UNIQUE (tenant_id, school_id, template_id, revision),
  FOREIGN KEY (tenant_id, school_id, template_id)
    REFERENCES enrollment.contract_template_catalog (tenant_id, school_id, id),
  CHECK ((status = 'DRAFT' AND published_by IS NULL AND published_at IS NULL)
      OR (status = 'PUBLISHED' AND published_by IS NOT NULL AND published_at IS NOT NULL))
);

CREATE UNIQUE INDEX contract_template_single_draft
  ON enrollment.contract_template_version (tenant_id, template_id)
  WHERE status = 'DRAFT';
CREATE INDEX contract_template_published
  ON enrollment.contract_template_version (tenant_id, template_id, revision DESC)
  WHERE status = 'PUBLISHED';

CREATE TABLE enrollment.contract_template_campus_scope (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  template_id uuid NOT NULL,
  revision bigint NOT NULL,
  campus_id uuid NOT NULL,
  campus_kind varchar(20) NOT NULL DEFAULT 'CAMPUS' CHECK (campus_kind = 'CAMPUS'),
  PRIMARY KEY (tenant_id, template_id, revision, campus_id),
  FOREIGN KEY (tenant_id, template_id, revision)
    REFERENCES enrollment.contract_template_version (tenant_id, template_id, revision),
  FOREIGN KEY (tenant_id, campus_id, school_id, campus_kind)
    REFERENCES organization.unit (tenant_id, id, school_id, kind)
);

CREATE TABLE enrollment.contract_template_product_scope (
  tenant_id uuid NOT NULL,
  template_id uuid NOT NULL,
  revision bigint NOT NULL,
  product_id uuid NOT NULL,
  PRIMARY KEY (tenant_id, template_id, revision, product_id),
  FOREIGN KEY (tenant_id, template_id, revision)
    REFERENCES enrollment.contract_template_version (tenant_id, template_id, revision),
  FOREIGN KEY (tenant_id, product_id) REFERENCES product.product (tenant_id, id)
);

CREATE TABLE enrollment.contract_signing_party (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  unit_id uuid NOT NULL,
  unit_kind varchar(20) NOT NULL CHECK (unit_kind IN ('SCHOOL', 'CAMPUS')),
  display_name varchar(160) NOT NULL CHECK (length(trim(display_name)) BETWEEN 1 AND 160),
  version bigint NOT NULL DEFAULT 1,
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, unit_id),
  FOREIGN KEY (tenant_id, unit_id, school_id, unit_kind)
    REFERENCES organization.unit (tenant_id, id, school_id, kind)
);

-- 兼容已有学校单模板：把每个学校的旧版本纳入一个“标准合同”模板，作用范围显式为全校区/全产品。
CREATE TEMPORARY TABLE contract_template_legacy_seed ON COMMIT DROP AS
SELECT uuidv7() AS template_id, tenant_id, school_id
  FROM (SELECT DISTINCT tenant_id, school_id FROM enrollment.contract_template) schools;

INSERT INTO enrollment.contract_template_catalog
  (id, tenant_id, school_id, name, created_by)
SELECT template_id, tenant_id, school_id, '历史标准合同',
       (SELECT created_by FROM enrollment.contract_template old
         WHERE old.tenant_id = seed.tenant_id AND old.school_id = seed.school_id
         ORDER BY revision LIMIT 1)
  FROM contract_template_legacy_seed seed;

INSERT INTO enrollment.contract_template_version
  (tenant_id, school_id, template_id, revision, title, terms, all_campuses, all_products,
   status, created_by, created_at, published_by, published_at)
SELECT old.tenant_id, old.school_id, seed.template_id, old.revision, old.title, old.terms, true, true,
       'PUBLISHED', old.created_by, old.created_at, old.created_by, old.created_at
  FROM enrollment.contract_template old
  JOIN contract_template_legacy_seed seed
    ON seed.tenant_id = old.tenant_id AND seed.school_id = old.school_id;

ALTER TABLE enrollment.contract
  DROP CONSTRAINT contract_tenant_id_school_id_template_revision_fkey;

ALTER TABLE enrollment.contract
  ADD COLUMN template_id uuid,
  ADD COLUMN campus_id uuid,
  ADD COLUMN campus_name_snapshot varchar(100),
  ADD COLUMN signing_party_snapshot varchar(160),
  ADD COLUMN student_name_snapshot varchar(100);

UPDATE enrollment.contract c
   SET template_id = seed.template_id
  FROM contract_template_legacy_seed seed
 WHERE c.tenant_id = seed.tenant_id
   AND c.school_id = seed.school_id
   AND c.template_revision IS NOT NULL;

ALTER TABLE enrollment.contract
  ADD CONSTRAINT contract_template_version_fk
    FOREIGN KEY (tenant_id, school_id, template_id, template_revision)
    REFERENCES enrollment.contract_template_version (tenant_id, school_id, template_id, revision);

ALTER TABLE enrollment.contract_item
  ADD COLUMN enrollment_date date,
  ADD COLUMN product_id uuid,
  ADD COLUMN campus_id uuid,
  ADD COLUMN campus_name_snapshot varchar(100);
UPDATE enrollment.contract_item item
   SET enrollment_date = enrollment.created_at::date,
       product_id = enrollment.product_id,
       campus_id = enrollment.campus_id,
       campus_name_snapshot = campus.name
  FROM enrollment.enrollment enrollment
  LEFT JOIN organization.unit campus
    ON campus.tenant_id = enrollment.tenant_id AND campus.id = enrollment.campus_id
 WHERE enrollment.tenant_id = item.tenant_id
   AND enrollment.id = item.enrollment_id;

-- 模板编辑、真实数据预览、发布与合同使用分别授权。旧授权仅迁为对应的细分动作，后续可独立收回。
ALTER TABLE identity.role_action DROP CONSTRAINT role_action_action_check;
ALTER TABLE identity.role_action ADD CONSTRAINT role_action_action_check CHECK (action IN (
  'ORGANIZATION_READ','ORGANIZATION_MAINTAIN','AUTHORIZATION_MANAGE','TENANT_BRANDING_WRITE',
  'EMPLOYEE_READ','EMPLOYEE_MAINTAIN','TEACHER_READ','TEACHER_MAINTAIN','ROOM_READ','ROOM_MAINTAIN',
  'PERSONNEL_READ','PERSONNEL_MAINTAIN','STUDENT_READ','STUDENT_MAINTAIN','STUDENT_SENSITIVE_READ',
  'STUDENT_ASSIGN','STUDENT_EXPORT','PRODUCT_READ','PRODUCT_MAINTAIN','PRICE_PUBLISH','CHANNEL_READ',
  'CHANNEL_MAINTAIN','CHANNEL_CONTACT_READ','CUSTOMER_READ','CUSTOMER_MAINTAIN','CUSTOMER_PHONE_READ',
  'CUSTOMER_POOL_READ','CUSTOMER_POOL_MANAGE','CUSTOMER_RECYCLE_POLICY_MANAGE','CUSTOMER_ASSIGN',
  'ENROLLMENT_READ','ENROLLMENT_MAINTAIN','ENROLLMENT_APPROVE','ENROLLMENT_DISCOUNT','FUNDS_READ',
  'FUNDS_RECEIPT','FUNDS_ALLOCATE','REFUND_READ','REFUND_APPLY','REFUND_PAY',
  'ADMISSION_POLICY_MANAGE','PAYMENT_EXCEPTION_GRANT','RECEIPT_REVIEW','TEACHING_READ',
  'TEACHING_SELF_READ','TEACHING_MAINTAIN','ATTENDANCE_RECORD','LESSON_CLOSE','APPROVAL_READ',
  'APPROVAL_MANAGE','APPROVAL_DECIDE','PERIOD_READ','PERIOD_LOCK','PERIOD_UNLOCK','MIGRATION_MANAGE',
  'CONTRACT_TEMPLATE_EDIT','CONTRACT_TEMPLATE_PREVIEW','CONTRACT_TEMPLATE_PUBLISH','CONTRACT_USE'
));

ALTER TABLE identity.account_permission DROP CONSTRAINT account_permission_action_check;
ALTER TABLE identity.account_permission ADD CONSTRAINT account_permission_action_check CHECK (action IN (
  'ORGANIZATION_READ','ORGANIZATION_MAINTAIN','AUTHORIZATION_MANAGE','TENANT_BRANDING_WRITE',
  'EMPLOYEE_READ','EMPLOYEE_MAINTAIN','TEACHER_READ','TEACHER_MAINTAIN','ROOM_READ','ROOM_MAINTAIN',
  'PERSONNEL_READ','PERSONNEL_MAINTAIN','STUDENT_READ','STUDENT_MAINTAIN','STUDENT_SENSITIVE_READ',
  'STUDENT_ASSIGN','STUDENT_EXPORT','PRODUCT_READ','PRODUCT_MAINTAIN','PRICE_PUBLISH','CHANNEL_READ',
  'CHANNEL_MAINTAIN','CHANNEL_CONTACT_READ','CUSTOMER_READ','CUSTOMER_MAINTAIN','CUSTOMER_PHONE_READ',
  'CUSTOMER_POOL_READ','CUSTOMER_POOL_MANAGE','CUSTOMER_RECYCLE_POLICY_MANAGE','CUSTOMER_ASSIGN',
  'ENROLLMENT_READ','ENROLLMENT_MAINTAIN','ENROLLMENT_APPROVE','ENROLLMENT_DISCOUNT','FUNDS_READ',
  'FUNDS_RECEIPT','FUNDS_ALLOCATE','REFUND_READ','REFUND_APPLY','REFUND_PAY',
  'ADMISSION_POLICY_MANAGE','PAYMENT_EXCEPTION_GRANT','RECEIPT_REVIEW','TEACHING_READ',
  'TEACHING_SELF_READ','TEACHING_MAINTAIN','ATTENDANCE_RECORD','LESSON_CLOSE','APPROVAL_READ',
  'APPROVAL_MANAGE','APPROVAL_DECIDE','PERIOD_READ','PERIOD_LOCK','PERIOD_UNLOCK','MIGRATION_MANAGE',
  'CONTRACT_TEMPLATE_EDIT','CONTRACT_TEMPLATE_PREVIEW','CONTRACT_TEMPLATE_PUBLISH','CONTRACT_USE'
));

INSERT INTO identity.role_action (tenant_id, role_id, action, effect)
SELECT DISTINCT tenant_id, role_id, 'CONTRACT_USE', effect
  FROM identity.role_action legacy
 WHERE legacy.action = 'ENROLLMENT_MAINTAIN'
   AND NOT EXISTS (
     SELECT 1 FROM identity.role_action existing
      WHERE existing.tenant_id = legacy.tenant_id AND existing.role_id = legacy.role_id
        AND existing.action = 'CONTRACT_USE' AND existing.effect = legacy.effect);

INSERT INTO identity.role_action (tenant_id, role_id, action, effect)
SELECT DISTINCT legacy.tenant_id, legacy.role_id, actions.action, legacy.effect
  FROM identity.role_action legacy
 CROSS JOIN (VALUES ('CONTRACT_TEMPLATE_EDIT'), ('CONTRACT_TEMPLATE_PREVIEW'),
                    ('CONTRACT_TEMPLATE_PUBLISH')) actions(action)
 WHERE legacy.action = 'ADMISSION_POLICY_MANAGE'
   AND NOT EXISTS (
     SELECT 1 FROM identity.role_action existing
      WHERE existing.tenant_id = legacy.tenant_id AND existing.role_id = legacy.role_id
        AND existing.action = actions.action AND existing.effect = legacy.effect);

INSERT INTO identity.account_permission (tenant_id, account_id, school_id, action, effect)
SELECT legacy.tenant_id, legacy.account_id, legacy.school_id, 'CONTRACT_USE', legacy.effect
  FROM identity.account_permission legacy
 WHERE legacy.action = 'ENROLLMENT_MAINTAIN'
   AND NOT EXISTS (
     SELECT 1 FROM identity.account_permission existing
      WHERE existing.tenant_id = legacy.tenant_id AND existing.account_id = legacy.account_id
        AND existing.school_id IS NOT DISTINCT FROM legacy.school_id
        AND existing.action = 'CONTRACT_USE' AND existing.effect = legacy.effect);

INSERT INTO identity.account_permission (tenant_id, account_id, school_id, action, effect)
SELECT legacy.tenant_id, legacy.account_id, legacy.school_id, actions.action, legacy.effect
  FROM identity.account_permission legacy
 CROSS JOIN (VALUES ('CONTRACT_TEMPLATE_EDIT'), ('CONTRACT_TEMPLATE_PREVIEW'),
                    ('CONTRACT_TEMPLATE_PUBLISH')) actions(action)
 WHERE legacy.action = 'ADMISSION_POLICY_MANAGE'
   AND NOT EXISTS (
     SELECT 1 FROM identity.account_permission existing
      WHERE existing.tenant_id = legacy.tenant_id AND existing.account_id = legacy.account_id
        AND existing.school_id IS NOT DISTINCT FROM legacy.school_id
        AND existing.action = actions.action AND existing.effect = legacy.effect);

DO $$
DECLARE
  table_name text;
BEGIN
  FOREACH table_name IN ARRAY ARRAY[
      'contract_template_catalog','contract_template_version','contract_template_campus_scope',
      'contract_template_product_scope','contract_signing_party']
  LOOP
    EXECUTE format('ALTER TABLE enrollment.%I ENABLE ROW LEVEL SECURITY', table_name);
    EXECUTE format('ALTER TABLE enrollment.%I FORCE ROW LEVEL SECURITY', table_name);
    EXECUTE format('CREATE POLICY tenant_scope ON enrollment.%I USING '
                   || '(tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid) '
                   || 'WITH CHECK (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)',
                   table_name);
  END LOOP;
END $$;

GRANT SELECT, INSERT, UPDATE ON enrollment.contract_template_catalog TO ts_app;
GRANT SELECT, INSERT, UPDATE ON enrollment.contract_template_version TO ts_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON enrollment.contract_template_campus_scope TO ts_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON enrollment.contract_template_product_scope TO ts_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON enrollment.contract_signing_party TO ts_app;
GRANT UPDATE(template_id, campus_id, campus_name_snapshot, signing_party_snapshot,
             student_name_snapshot) ON enrollment.contract TO ts_app;
GRANT UPDATE(enrollment_date, product_id, campus_id, campus_name_snapshot)
  ON enrollment.contract_item TO ts_app;
