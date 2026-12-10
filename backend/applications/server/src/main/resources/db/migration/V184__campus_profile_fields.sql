-- 校区资料补齐（旧库 H_Area 39 字段中尚缺的部分）。
-- 第一批 13 个纯文本/日期列；第二批含区县文本与合同模板类型。
-- 校区所属分组由 V126__campus_groups 的 organization.campus_group 负责，本迁移不再实现分组。
-- code 列与同校唯一索引已由 V124__organization_profiles_and_campus_lifecycle 建立，本迁移不再重复添加。
ALTER TABLE organization.unit
  ADD COLUMN taxpayer_name varchar(50),
  ADD COLUMN approval_authority varchar(50),
  ADD COLUMN registration_authority varchar(50),
  ADD COLUMN phone varchar(50),
  ADD COLUMN fax varchar(50),
  ADD COLUMN school_license_valid_from date,
  ADD COLUMN school_license_valid_to date,
  ADD COLUMN icp_record_number varchar(50),
  ADD COLUMN unified_social_credit_code varchar(50),
  ADD COLUMN business_license_valid_from date,
  ADD COLUMN business_license_valid_to date,
  ADD COLUMN business_hours varchar(100),
  ADD COLUMN district varchar(50),
  ADD COLUMN contract_template_type varchar(20);

-- 新增列只对校区生效，学校与部门必须留空。
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_campus_extended_only
    CHECK (kind = 'CAMPUS' OR (
      taxpayer_name IS NULL AND approval_authority IS NULL
      AND registration_authority IS NULL AND phone IS NULL AND fax IS NULL
      AND school_license_valid_from IS NULL AND school_license_valid_to IS NULL
      AND icp_record_number IS NULL AND unified_social_credit_code IS NULL
      AND business_license_valid_from IS NULL AND business_license_valid_to IS NULL
      AND business_hours IS NULL AND district IS NULL
      AND contract_template_type IS NULL
    )),
  ADD CONSTRAINT unit_campus_license_period
    CHECK (school_license_valid_from IS NULL OR school_license_valid_to IS NULL
      OR school_license_valid_from <= school_license_valid_to),
  ADD CONSTRAINT unit_campus_business_license_period
    CHECK (business_license_valid_from IS NULL OR business_license_valid_to IS NULL
      OR business_license_valid_from <= business_license_valid_to),
  ADD CONSTRAINT unit_campus_contract_template
    CHECK (contract_template_type IS NULL
      OR contract_template_type IN ('1','2','3','4','5','6','7','8','9'));

GRANT UPDATE(
  code, taxpayer_name, approval_authority, registration_authority, phone, fax,
  school_license_valid_from, school_license_valid_to, icp_record_number,
  unified_social_credit_code, business_license_valid_from, business_license_valid_to,
  business_hours, district, contract_template_type, version
) ON organization.unit TO ts_app;
