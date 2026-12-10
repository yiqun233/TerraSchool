ALTER TABLE organization.dictionary_item
  ADD COLUMN scope_kind varchar(12) NOT NULL DEFAULT 'SCHOOL'
    CHECK (scope_kind IN ('TENANT', 'SCHOOL'));

ALTER TABLE organization.dictionary_item
  ALTER COLUMN school_id DROP NOT NULL;

ALTER TABLE organization.dictionary_item
  ADD CONSTRAINT dictionary_item_scope_school_check
  CHECK ((scope_kind = 'TENANT' AND school_id IS NULL)
      OR (scope_kind = 'SCHOOL' AND school_id IS NOT NULL));

DO $$
DECLARE existing_constraint record;
BEGIN
  FOR existing_constraint IN
    SELECT conname
      FROM pg_constraint
     WHERE conrelid = 'organization.dictionary_item'::regclass
       AND contype = 'u'
       AND pg_get_constraintdef(oid) =
           'UNIQUE (tenant_id, school_id, dictionary_code, item_code)'
  LOOP
    EXECUTE format(
      'ALTER TABLE organization.dictionary_item DROP CONSTRAINT %I',
      existing_constraint.conname);
  END LOOP;
END $$;

CREATE UNIQUE INDEX dictionary_item_school_code
  ON organization.dictionary_item(tenant_id, school_id, dictionary_code, item_code)
  WHERE scope_kind = 'SCHOOL';

CREATE UNIQUE INDEX dictionary_item_tenant_code
  ON organization.dictionary_item(tenant_id, dictionary_code, item_code)
  WHERE scope_kind = 'TENANT';

CREATE INDEX dictionary_item_tenant_listing
  ON organization.dictionary_item(tenant_id, dictionary_code, active, sort_order, item_code)
  WHERE scope_kind = 'TENANT';
