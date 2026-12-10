-- 同校匿名查重的人工例外必须单独授权、填写原因；旧跟进记录只作为备注，不重置回收计时。
ALTER TABLE admissions.customer_request
  ADD COLUMN duplicate_override_reason varchar(300);

ALTER TABLE admissions.customer_followup
  ADD COLUMN contact_outcome varchar(20) NOT NULL DEFAULT 'NOTE_ONLY'
  CHECK (contact_outcome IN ('CONTACTED','NO_ANSWER','NOTE_ONLY'));
CREATE INDEX customer_school_phone_duplicate
  ON admissions.customer(tenant_id,school_id,normalized_phone);

ALTER TABLE audit.customer_event ALTER COLUMN detail TYPE varchar(300);

DO $$
DECLARE
  rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid,c.conname) IN (
      ('identity.role_action'::regclass,'role_action_action_check'),
      ('identity.account_permission'::regclass,'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action=''CUSTOMER_DUPLICATE_OVERRIDE'')',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;

ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_action_check;
ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_action_check CHECK (action IN (
  'CREATED','PHONE_VIEWED','DUPLICATE_DETECTED','DUPLICATE_OVERRIDE','CANCELLED','FOLLOWUP_ADDED',
  'FOLLOWUP_VIEWED','POOL_RELEASED','POOL_CLAIMED','MERGED','MERGE_REVERSED','STUDENT_LINKED',
  'OWNER_ASSIGNED','AUTO_RECYCLED','RECYCLE_POLICY_UPDATED'));
ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_check;
ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_check CHECK (
  (action IN ('CREATED','PHONE_VIEWED','FOLLOWUP_ADDED','FOLLOWUP_VIEWED','POOL_RELEASED',
    'POOL_CLAIMED','MERGED','MERGE_REVERSED','STUDENT_LINKED','OWNER_ASSIGNED','AUTO_RECYCLED')
    AND customer_id IS NOT NULL)
  OR (action IN ('DUPLICATE_DETECTED','CANCELLED','RECYCLE_POLICY_UPDATED') AND request_id IS NOT NULL)
  OR (action='DUPLICATE_OVERRIDE' AND customer_id IS NOT NULL AND request_id IS NOT NULL));
