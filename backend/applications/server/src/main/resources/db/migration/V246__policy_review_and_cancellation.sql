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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''APPROVAL_CONFIG_REVIEW'',''HOURS_REVERSAL_VERIFY'',''HOURS_REVERSAL_APPROVE'',''HOURS_REVERSAL_EXECUTE''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
CREATE TABLE approval.policy_revision (
 id uuid PRIMARY KEY DEFAULT uuidv7(),tenant_id uuid NOT NULL,school_id uuid NOT NULL,action text NOT NULL,
 base_version bigint NOT NULL,proposed jsonb NOT NULL,previous jsonb,
 author uuid NOT NULL,submitted_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 status text NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','PUBLISHED','REJECTED')),
 reviewer uuid CHECK(reviewer<>author), reviewed_at timestamptz, note text,
 CHECK((status='PENDING')=(reviewer IS NULL)));
CREATE UNIQUE INDEX policy_one_pending ON approval.policy_revision(tenant_id,school_id,action) WHERE status='PENDING';
ALTER TABLE approval.policy_revision ENABLE ROW LEVEL SECURITY;
ALTER TABLE approval.policy_revision FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON approval.policy_revision USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE(status,reviewer,reviewed_at,note) ON approval.policy_revision TO ts_app;
ALTER TABLE approval.request ADD COLUMN requested_hours numeric(10,2), ADD COLUMN risk_basis jsonb;

ALTER TABLE approval.policy_stage DROP CONSTRAINT policy_stage_condition_check;
ALTER TABLE approval.policy_stage ADD CONSTRAINT policy_stage_condition_check CHECK(
 (condition_operator='NONE' AND condition_amount IS NULL) OR
 (condition_operator IN ('GTE','LTE','TOTAL','HOURS','DAYS','RATE') AND condition_amount IS NOT NULL AND condition_amount>=0));

ALTER TABLE approval.request_stage DROP CONSTRAINT request_stage_condition_check;
ALTER TABLE approval.request_stage ADD CONSTRAINT request_stage_condition_check CHECK(
 (condition_operator='NONE' AND condition_amount IS NULL) OR
 (condition_operator IN ('GTE','LTE','TOTAL','HOURS','DAYS','RATE') AND condition_amount IS NOT NULL AND condition_amount>=0));

ALTER TABLE enrollment.hours_cancellation
 DROP CONSTRAINT hours_cancellation_hours_check,
 DROP CONSTRAINT hours_cancellation_amount_check,
 ADD COLUMN reversal_of uuid,
 ADD UNIQUE(tenant_id,reversal_of),
 ADD FOREIGN KEY(tenant_id,reversal_of) REFERENCES enrollment.hours_cancellation(tenant_id,id),
 ADD CHECK((reversal_of IS NULL AND hours>0 AND amount>0) OR (reversal_of IS NOT NULL AND hours<0 AND amount<0));

CREATE TABLE funds.hours_return (
 tenant_id uuid NOT NULL, id uuid NOT NULL, enrollment_id uuid NOT NULL, student_id uuid NOT NULL, school_id uuid NOT NULL,
 operator_id uuid NOT NULL, hours numeric NOT NULL, amount numeric NOT NULL, net numeric NOT NULL, consumed numeric NOT NULL,
 consumed_amount numeric NOT NULL, released numeric NOT NULL, business_date date NOT NULL, created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(tenant_id,id), FOREIGN KEY(tenant_id,id) REFERENCES enrollment.hours_cancellation(tenant_id,id)
);
CREATE TABLE funds.hours_source (
 tenant_id uuid NOT NULL, cancellation_id uuid NOT NULL, allocation_id uuid NOT NULL, amount numeric NOT NULL CHECK(amount>0),
 PRIMARY KEY(tenant_id,allocation_id), FOREIGN KEY(tenant_id,allocation_id) REFERENCES funds.allocation(tenant_id,id),
 FOREIGN KEY(tenant_id,cancellation_id) REFERENCES funds.hours_return(tenant_id,id)
);
CREATE TABLE funds.hours_step (
 tenant_id uuid NOT NULL, cancellation_id uuid NOT NULL, stage int NOT NULL CHECK(stage BETWEEN 1 AND 4),
 actor_id uuid NOT NULL, note varchar(200) NOT NULL CHECK(trim(note)<>''), created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(tenant_id,cancellation_id,stage), UNIQUE(tenant_id,cancellation_id,actor_id),
 FOREIGN KEY(tenant_id,cancellation_id) REFERENCES funds.hours_return(tenant_id,id)
);

ALTER TABLE funds.hours_return ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.hours_return FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.hours_return USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.hours_return TO ts_app;

ALTER TABLE funds.hours_source ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.hours_source FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.hours_source USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.hours_source TO ts_app;

ALTER TABLE funds.hours_step ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.hours_step FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.hours_step USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.hours_step TO ts_app;
