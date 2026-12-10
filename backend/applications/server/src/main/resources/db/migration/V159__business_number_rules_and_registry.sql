-- A21：可版本化的业务编号规则、租户/学校/校区流水及跨类型号码占用登记。
-- 已产生号码一律原样保留；原有租户流水迁入统一计数器。

ALTER TABLE archive.student ALTER COLUMN student_no TYPE varchar(160);
ALTER TABLE enrollment.contract ALTER COLUMN number TYPE varchar(160);
ALTER TABLE funds.formal_document ALTER COLUMN number TYPE varchar(160);
ALTER TABLE enrollment.enrollment ADD COLUMN enrollment_no varchar(160);

CREATE UNIQUE INDEX enrollment_number_unique
  ON enrollment.enrollment(tenant_id, enrollment_no)
  WHERE enrollment_no IS NOT NULL;

CREATE TABLE organization.business_number_rule (
  id uuid NOT NULL DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  scope_kind varchar(12) NOT NULL CHECK (scope_kind IN ('TENANT','SCHOOL')),
  scope_id uuid NOT NULL,
  kind varchar(24) NOT NULL CHECK (kind IN ('STUDENT','ENROLLMENT','CONTRACT','RECEIPT','REFUND')),
  prefix varchar(24) NOT NULL CHECK (prefix ~ '^[A-Z0-9][A-Z0-9_-]{0,23}$'),
  year_digits smallint NOT NULL CHECK (year_digits IN (0,2,4)),
  serial_width smallint NOT NULL CHECK (serial_width BETWEEN 1 AND 12),
  counter_scope varchar(12) NOT NULL CHECK (counter_scope IN ('TENANT','SCHOOL','CAMPUS')),
  version bigint NOT NULL CHECK (version > 0),
  inherit_tenant_default boolean NOT NULL DEFAULT false,
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,scope_kind,scope_id,kind),
  UNIQUE (tenant_id,id),
  FOREIGN KEY (tenant_id,updated_by) REFERENCES identity.account(tenant_id,id),
  CHECK ((scope_kind='TENANT' AND scope_id=tenant_id AND NOT inherit_tenant_default)
      OR (scope_kind='SCHOOL' AND scope_id<>tenant_id)),
  CHECK (kind<>'STUDENT' OR (year_digits=0 AND counter_scope='TENANT'))
);

CREATE TABLE organization.business_number_rule_history (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  scope_kind varchar(12) NOT NULL CHECK (scope_kind IN ('TENANT','SCHOOL')),
  scope_id uuid NOT NULL,
  kind varchar(24) NOT NULL CHECK (kind IN ('STUDENT','ENROLLMENT','CONTRACT','RECEIPT','REFUND')),
  version bigint NOT NULL CHECK (version > 0),
  prefix varchar(24) NOT NULL CHECK (prefix ~ '^[A-Z0-9][A-Z0-9_-]{0,23}$'),
  year_digits smallint NOT NULL CHECK (year_digits IN (0,2,4)),
  serial_width smallint NOT NULL CHECK (serial_width BETWEEN 1 AND 12),
  counter_scope varchar(12) NOT NULL CHECK (counter_scope IN ('TENANT','SCHOOL','CAMPUS')),
  inherit_tenant_default boolean NOT NULL,
  action varchar(16) NOT NULL CHECK (action IN ('SET','RESTORE','INHERIT')),
  restored_from uuid,
  actor_id uuid NOT NULL,
  occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,scope_kind,scope_id,kind,version),
  UNIQUE (tenant_id,id),
  FOREIGN KEY (tenant_id,actor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,restored_from)
    REFERENCES organization.business_number_rule_history(tenant_id,id),
  CHECK ((scope_kind='TENANT' AND scope_id=tenant_id AND NOT inherit_tenant_default)
      OR (scope_kind='SCHOOL' AND scope_id<>tenant_id)),
  CHECK (kind<>'STUDENT' OR (year_digits=0 AND counter_scope='TENANT'))
);

CREATE TABLE organization.business_number_counter (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  kind varchar(24) NOT NULL CHECK (kind IN ('STUDENT','ENROLLMENT','CONTRACT','RECEIPT','REFUND')),
  year_key integer NOT NULL CHECK (year_key BETWEEN 0 AND 9999),
  counter_scope varchar(12) NOT NULL CHECK (counter_scope IN ('TENANT','SCHOOL','CAMPUS')),
  scope_id uuid NOT NULL,
  scope_identifier varchar(120) NOT NULL DEFAULT '',
  last_number bigint NOT NULL DEFAULT 0 CHECK (last_number >= 0),
  PRIMARY KEY (tenant_id,kind,year_key,counter_scope,scope_id),
  CHECK ((counter_scope='TENANT' AND scope_id=tenant_id)
      OR (counter_scope IN ('SCHOOL','CAMPUS') AND scope_id<>tenant_id)),
  CHECK ((counter_scope='TENANT' AND scope_identifier='')
      OR (counter_scope IN ('SCHOOL','CAMPUS') AND length(scope_identifier)>0))
);

CREATE TABLE organization.business_number_issued (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  number varchar(160) NOT NULL,
  kind varchar(24) NOT NULL CHECK (kind IN ('STUDENT','ENROLLMENT','CONTRACT','RECEIPT','REFUND','LEGACY')),
  counter_scope varchar(12) NOT NULL CHECK (counter_scope IN ('TENANT','SCHOOL','CAMPUS')),
  scope_id uuid NOT NULL,
  scope_identifier varchar(120) NOT NULL DEFAULT '',
  year_key integer NOT NULL CHECK (year_key BETWEEN 0 AND 9999),
  sequence_number bigint,
  rule_version bigint NOT NULL DEFAULT 0 CHECK (rule_version >= 0),
  origin varchar(32) NOT NULL CHECK (origin IN ('GENERATED','LEGACY_STUDENT','LEGACY_CONTRACT','LEGACY_RECEIPT','LEGACY_REFUND')),
  source_id uuid,
  issued_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,number),
  UNIQUE (tenant_id,origin,source_id),
  CHECK (sequence_number IS NULL OR sequence_number > 0),
  CHECK ((counter_scope='TENANT' AND scope_id=tenant_id)
      OR (counter_scope IN ('SCHOOL','CAMPUS') AND scope_id<>tenant_id)),
  CHECK ((counter_scope='TENANT' AND scope_identifier='')
      OR (counter_scope IN ('SCHOOL','CAMPUS') AND length(scope_identifier)>0))
);

CREATE UNIQUE INDEX business_number_issued_sequence
  ON organization.business_number_issued
    (tenant_id,kind,counter_scope,scope_id,year_key,sequence_number)
  WHERE sequence_number IS NOT NULL;
CREATE INDEX business_number_issued_scope
  ON organization.business_number_issued(tenant_id,kind,counter_scope,scope_id,year_key);

CREATE TABLE organization.business_number_legacy_conflict (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  number varchar(160) NOT NULL,
  origin varchar(32) NOT NULL,
  source_id uuid NOT NULL,
  PRIMARY KEY (tenant_id,number,origin,source_id)
);

-- 把旧的两套计数器迁入统一流水；计数不回退。
INSERT INTO organization.business_number_counter
  (tenant_id,kind,year_key,counter_scope,scope_id,scope_identifier,last_number)
SELECT tenant_id,'STUDENT',0,'TENANT',tenant_id,'',next_value-1
  FROM archive.student_number
ON CONFLICT (tenant_id,kind,year_key,counter_scope,scope_id)
DO UPDATE SET last_number=greatest(organization.business_number_counter.last_number,excluded.last_number);

INSERT INTO organization.business_number_counter
  (tenant_id,kind,year_key,counter_scope,scope_id,scope_identifier,last_number)
SELECT tenant_id,
       CASE kind WHEN 'HT' THEN 'CONTRACT' WHEN 'SK' THEN 'RECEIPT' ELSE 'REFUND' END,
       year,'TENANT',tenant_id,'',last_number
  FROM infra.business_document_number
ON CONFLICT (tenant_id,kind,year_key,counter_scope,scope_id)
DO UPDATE SET last_number=greatest(organization.business_number_counter.last_number,excluded.last_number);

-- 旧版学员号也可能由迁移写入；计数至少高于可识别的 S+数字最大值。
INSERT INTO organization.business_number_counter
  (tenant_id,kind,year_key,counter_scope,scope_id,scope_identifier,last_number)
SELECT s.tenant_id,'STUDENT',0,'TENANT',s.tenant_id,'',
       greatest(coalesce(max(CASE WHEN s.student_no ~ '^S[0-9]+$'
                                   THEN substring(s.student_no from 2)::numeric::bigint END),0),
                coalesce(max(n.next_value-1),0))
  FROM archive.student s
  LEFT JOIN archive.student_number n ON n.tenant_id=s.tenant_id
 GROUP BY s.tenant_id
ON CONFLICT (tenant_id,kind,year_key,counter_scope,scope_id)
DO UPDATE SET last_number=greatest(organization.business_number_counter.last_number,excluded.last_number);

-- 先收集号码来源，再识别跨业务表的既有冲突。保留冲突供迁移预检展示，不自动改写旧号。
CREATE TEMP TABLE business_number_legacy_source (
  tenant_id uuid NOT NULL,
  number varchar(160) NOT NULL,
  origin varchar(32) NOT NULL,
  source_id uuid NOT NULL
) ON COMMIT DROP;

INSERT INTO business_number_legacy_source(tenant_id,number,origin,source_id)
SELECT tenant_id,student_no,'LEGACY_STUDENT',id FROM archive.student
UNION ALL
SELECT tenant_id,number,'LEGACY_CONTRACT',id FROM enrollment.contract
UNION ALL
SELECT tenant_id,number,
       CASE WHEN receipt_id IS NULL THEN 'LEGACY_REFUND' ELSE 'LEGACY_RECEIPT' END,id
  FROM funds.formal_document;

INSERT INTO organization.business_number_legacy_conflict(tenant_id,number,origin,source_id)
SELECT source.tenant_id,source.number,source.origin,source.source_id
  FROM business_number_legacy_source source
  JOIN (
    SELECT tenant_id,number FROM business_number_legacy_source
     GROUP BY tenant_id,number HAVING count(*)>1
  ) conflicts USING (tenant_id,number);

INSERT INTO organization.business_number_issued
  (tenant_id,number,kind,counter_scope,scope_id,scope_identifier,year_key,sequence_number,rule_version,origin,source_id)
SELECT tenant_id,number,
       CASE origin
         WHEN 'LEGACY_STUDENT' THEN 'STUDENT'
         WHEN 'LEGACY_CONTRACT' THEN 'CONTRACT'
         WHEN 'LEGACY_RECEIPT' THEN 'RECEIPT'
         ELSE 'REFUND'
       END,
       'TENANT',tenant_id,'',0,NULL,0,origin,source_id
  FROM (
    SELECT DISTINCT ON (tenant_id,number) tenant_id,number,origin,source_id
      FROM business_number_legacy_source ORDER BY tenant_id,number,origin,source_id
  ) legacy;

ALTER TABLE organization.business_number_rule ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.business_number_rule FORCE ROW LEVEL SECURITY;
CREATE POLICY business_number_rule_tenant ON organization.business_number_rule
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE organization.business_number_rule_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.business_number_rule_history FORCE ROW LEVEL SECURITY;
CREATE POLICY business_number_rule_history_tenant ON organization.business_number_rule_history
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE organization.business_number_counter ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.business_number_counter FORCE ROW LEVEL SECURITY;
CREATE POLICY business_number_counter_tenant ON organization.business_number_counter
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE organization.business_number_issued ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.business_number_issued FORCE ROW LEVEL SECURITY;
CREATE POLICY business_number_issued_tenant ON organization.business_number_issued
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE organization.business_number_legacy_conflict ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.business_number_legacy_conflict FORCE ROW LEVEL SECURITY;
CREATE POLICY business_number_legacy_conflict_tenant ON organization.business_number_legacy_conflict
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE ON organization.business_number_rule TO ts_app;
GRANT SELECT,INSERT ON organization.business_number_rule_history TO ts_app;
GRANT SELECT,INSERT,UPDATE ON organization.business_number_counter TO ts_app;
GRANT SELECT,INSERT ON organization.business_number_issued TO ts_app;
GRANT SELECT ON organization.business_number_legacy_conflict TO ts_app;

COMMENT ON TABLE organization.business_number_issued IS
  '跨业务域租户唯一的号码占用表；业务记录与占号同一事务写入，历史号只登记不重编号';
COMMENT ON COLUMN enrollment.enrollment.enrollment_no IS
  '正式报名业务编号；存量记录可为空，新正式提交的报名必须出号';
