-- 校区资料补齐（旧库 H_Area 39 字段中尚缺的部分）。
-- 第一批 13 个纯文本/日期列；第二批含区县文本、合同模板类型与校区大区分组。
ALTER TABLE organization.unit
  ADD COLUMN code varchar(20) CHECK (code ~ '^[A-Za-z0-9]{1,20}$'),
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
  ADD COLUMN contract_template_type varchar(20),
  ADD COLUMN area_group_id uuid;

-- 校区大区分组：旧库 H_Area_Group，每所学校可建多个，校区只归一个组。
CREATE TABLE organization.area_group(
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  name varchar(20) NOT NULL CHECK (length(trim(name)) > 0),
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id),
  CONSTRAINT area_group_tenant_school_name UNIQUE (tenant_id, school_id, name),
  CONSTRAINT area_group_tenant_id UNIQUE (tenant_id, id),
  CONSTRAINT area_group_tenant_school_id UNIQUE (tenant_id, school_id, id)
);
-- 同请求重放只产生一个分组，与 school_creation_request 同一套幂等口径。
CREATE TABLE organization.area_group_creation_request(
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  area_group_id uuid NOT NULL,
  name varchar(20) NOT NULL,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id),
  FOREIGN KEY (tenant_id, school_id, area_group_id)
    REFERENCES organization.area_group(tenant_id, school_id, id)
);
ALTER TABLE organization.area_group ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.area_group FORCE ROW LEVEL SECURITY;
CREATE POLICY area_group_tenant ON organization.area_group
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT, UPDATE ON organization.area_group TO ts_app;
ALTER TABLE organization.area_group_creation_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.area_group_creation_request FORCE ROW LEVEL SECURITY;
CREATE POLICY area_group_request_tenant ON organization.area_group_creation_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON organization.area_group_creation_request TO ts_app;

ALTER TABLE organization.unit
  ADD CONSTRAINT unit_campus_area_group
    FOREIGN KEY (tenant_id, school_id, area_group_id)
    REFERENCES organization.area_group(tenant_id, school_id, id);

-- 新增列只对校区生效，学校与部门必须留空。
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_campus_extended_only
    CHECK (kind = 'CAMPUS' OR (
      code IS NULL AND taxpayer_name IS NULL AND approval_authority IS NULL
      AND registration_authority IS NULL AND phone IS NULL AND fax IS NULL
      AND school_license_valid_from IS NULL AND school_license_valid_to IS NULL
      AND icp_record_number IS NULL AND unified_social_credit_code IS NULL
      AND business_license_valid_from IS NULL AND business_license_valid_to IS NULL
      AND business_hours IS NULL AND district IS NULL
      AND contract_template_type IS NULL AND area_group_id IS NULL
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

CREATE UNIQUE INDEX unit_campus_code
  ON organization.unit(tenant_id, school_id, lower(code))
  WHERE code IS NOT NULL AND kind = 'CAMPUS';

GRANT UPDATE(
  code, taxpayer_name, approval_authority, registration_authority, phone, fax,
  school_license_valid_from, school_license_valid_to, icp_record_number,
  unified_social_credit_code, business_license_valid_from, business_license_valid_to,
  business_hours, district, contract_template_type, area_group_id, version
) ON organization.unit TO ts_app;
