ALTER TABLE funds.receipt_template
  ADD COLUMN unit_id uuid,
  ADD COLUMN unit_kind varchar(20),
  ADD COLUMN contact varchar(300) NOT NULL DEFAULT '',
  ADD COLUMN inherit_school_template boolean NOT NULL DEFAULT false,
  ADD COLUMN inherit_contract_party boolean NOT NULL DEFAULT true,
  ADD COLUMN signing_party varchar(160);

UPDATE funds.receipt_template
   SET unit_id = school_id,
       unit_kind = 'SCHOOL';

ALTER TABLE funds.formal_document
  DROP CONSTRAINT formal_document_tenant_id_school_id_template_revision_fkey;

ALTER TABLE funds.receipt_template
  ALTER COLUMN unit_id SET NOT NULL,
  ALTER COLUMN unit_kind SET NOT NULL,
  DROP CONSTRAINT receipt_template_pkey,
  ADD CONSTRAINT receipt_template_pkey PRIMARY KEY (tenant_id, unit_id, revision),
  ADD CONSTRAINT receipt_template_school_unit_unique UNIQUE (tenant_id, school_id, unit_id, revision),
  ADD CONSTRAINT receipt_template_unit_scope_fk
    FOREIGN KEY (tenant_id, unit_id, school_id, unit_kind)
    REFERENCES organization.unit (tenant_id, id, school_id, kind),
  ADD CONSTRAINT receipt_template_unit_kind_check
    CHECK ((unit_id = school_id) = (unit_kind = 'SCHOOL')),
  ADD CONSTRAINT receipt_template_inheritance_check
    CHECK (unit_kind = 'CAMPUS' OR NOT inherit_school_template),
  ADD CONSTRAINT receipt_template_signing_party_check
    CHECK ((inherit_contract_party AND signing_party IS NULL)
        OR (NOT inherit_contract_party AND length(trim(signing_party)) BETWEEN 1 AND 160));

ALTER TABLE funds.formal_document
  ADD COLUMN template_unit_id uuid,
  ADD COLUMN campus_id uuid,
  ADD COLUMN campus_name_snapshot varchar(100),
  ADD COLUMN signing_party_snapshot varchar(160);

UPDATE funds.formal_document
   SET template_unit_id = school_id
 WHERE template_revision IS NOT NULL;

ALTER TABLE funds.formal_document
  ADD CONSTRAINT formal_document_template_version_fk
    FOREIGN KEY (tenant_id, school_id, template_unit_id, template_revision)
    REFERENCES funds.receipt_template (tenant_id, school_id, unit_id, revision),
  ADD CONSTRAINT formal_document_template_scope_check
    CHECK ((template_revision IS NULL) = (template_unit_id IS NULL));
