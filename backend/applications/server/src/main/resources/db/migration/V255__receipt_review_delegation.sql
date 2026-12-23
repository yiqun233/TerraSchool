CREATE TABLE funds.review_delegation (
 id uuid PRIMARY KEY DEFAULT uuidv7(), tenant_id uuid NOT NULL, school_id uuid NOT NULL,
 receipt_id uuid NOT NULL, reviewer uuid NOT NULL, reviewed_at timestamptz NOT NULL, reviewed_on date NOT NULL,
 applicant uuid NOT NULL CHECK(applicant<>reviewer), cause text NOT NULL CHECK(cause IN ('LEAVE','LEFT','DISABLED')),
 reason varchar(180) NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
 status text NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','APPROVED','REJECTED','CANCELLED')),
 decided_by uuid, decision varchar(180), decided_at timestamptz,
 CHECK(status NOT IN ('APPROVED','REJECTED') OR (decided_by IS NOT NULL AND decided_by NOT IN (applicant,reviewer))),
 FOREIGN KEY(tenant_id,receipt_id) REFERENCES funds.receipt(tenant_id,id)
);
CREATE UNIQUE INDEX review_delegation_pending ON funds.review_delegation(tenant_id,receipt_id) WHERE status='PENDING';
ALTER TABLE funds.review_delegation ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.review_delegation FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.review_delegation USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON funds.review_delegation TO ts_app;
ALTER TABLE funds.receipt_review_request DROP CONSTRAINT receipt_review_request_kind_check,
 ADD CONSTRAINT receipt_review_request_kind_check CHECK(kind IN ('RECEIPT_REVIEW_BATCH','RECEIPT_REVIEW_DATE','REVIEW_WITHDRAW','REVIEW_DELEGATE'));
DO $$
DECLARE expr text;
BEGIN
 SELECT pg_get_expr(conbin,conrelid) INTO STRICT expr FROM pg_constraint
 WHERE conrelid='audit.funds_event'::regclass AND conname='funds_event_action_check';
 ALTER TABLE audit.funds_event DROP CONSTRAINT funds_event_action_check;
 EXECUTE format('ALTER TABLE audit.funds_event ADD CONSTRAINT funds_event_action_check CHECK ((%s) OR action=''REVIEW_DELEGATION'')',expr);
END $$;
DO $$
DECLARE
  rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,
      c.conname,
      pg_get_expr(c.conbin, c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid, c.conname) IN (
      ('identity.role_action'::regclass, 'role_action_action_check'),
      ('identity.account_permission'::regclass, 'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rule.target, rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''REVIEW_DELEGATE'',''REVIEW_DELEGATE_DECIDE''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
