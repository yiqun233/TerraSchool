-- 公海认领规则新校兼容直领；零上限表示无限，角色空集沿用既有可认领权限。
CREATE TABLE admissions.customer_claim_policy (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind='SCHOOL'),
  mode varchar(12) NOT NULL DEFAULT 'DIRECT' CHECK (mode IN ('DIRECT','APPROVAL')),
  max_owned integer NOT NULL DEFAULT 0 CHECK (max_owned BETWEEN 0 AND 10000),
  daily_claim_limit integer NOT NULL DEFAULT 0 CHECK (daily_claim_limit BETWEEN 0 AND 10000),
  version bigint NOT NULL DEFAULT 0,
  updated_by uuid,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,school_id),
  FOREIGN KEY (tenant_id,school_id,school_kind)
    REFERENCES organization.unit(tenant_id,id,kind)
);

CREATE TABLE admissions.customer_claim_role (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  role_id uuid NOT NULL,
  PRIMARY KEY (tenant_id,school_id,role_id),
  FOREIGN KEY (tenant_id,school_id)
    REFERENCES admissions.customer_claim_policy(tenant_id,school_id) ON DELETE CASCADE,
  FOREIGN KEY (tenant_id,role_id)
    REFERENCES identity.permission_role(tenant_id,id) ON DELETE CASCADE
);

CREATE TABLE admissions.customer_claim_policy_request (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  school_id uuid NOT NULL,
  policy_version bigint NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,actor_id,request_id),
  FOREIGN KEY (tenant_id,school_id)
    REFERENCES admissions.customer_claim_policy(tenant_id,school_id)
);

CREATE TABLE admissions.customer_claim_request (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  claimant_id uuid NOT NULL,
  request_id uuid NOT NULL,
  customer_version bigint NOT NULL,
  fingerprint varchar(64) NOT NULL,
  status varchar(12) NOT NULL CHECK (status IN ('PENDING','CLAIMED','APPROVED','REJECTED')),
  decision_reason varchar(300),
  decided_by uuid,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  decided_at timestamptz,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE (tenant_id,claimant_id,request_id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,customer_id) REFERENCES admissions.customer(tenant_id,id),
  FOREIGN KEY (tenant_id,claimant_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,decided_by) REFERENCES identity.account(tenant_id,id),
  CHECK ((status='PENDING' AND decided_by IS NULL AND decided_at IS NULL)
      OR (status<>'PENDING' AND decided_at IS NOT NULL))
);
CREATE UNIQUE INDEX customer_claim_one_pending_per_customer
  ON admissions.customer_claim_request(tenant_id,customer_id) WHERE status='PENDING';
CREATE INDEX customer_claim_pending_school
  ON admissions.customer_claim_request(tenant_id,school_id,created_at,id) WHERE status='PENDING';
CREATE INDEX customer_claim_quota_by_account
  ON admissions.customer_claim_request(tenant_id,school_id,claimant_id,status,created_at,decided_at);

DO $$
DECLARE table_name text;
BEGIN
  FOREACH table_name IN ARRAY ARRAY[
    'customer_claim_policy','customer_claim_role','customer_claim_policy_request','customer_claim_request'
  ] LOOP
    EXECUTE format('ALTER TABLE admissions.%I ENABLE ROW LEVEL SECURITY',table_name);
    EXECUTE format('ALTER TABLE admissions.%I FORCE ROW LEVEL SECURITY',table_name);
    EXECUTE format(
      'CREATE POLICY tenant_scope ON admissions.%I USING (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid) WITH CHECK (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid)',
      table_name);
  END LOOP;
END $$;

GRANT SELECT,INSERT,UPDATE ON admissions.customer_claim_policy TO ts_app;
GRANT SELECT,INSERT,DELETE ON admissions.customer_claim_role TO ts_app;
GRANT SELECT,INSERT ON admissions.customer_claim_policy_request TO ts_app;
GRANT SELECT,INSERT,UPDATE ON admissions.customer_claim_request TO ts_app;

ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_action_check;
ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_action_check CHECK (action IN (
  'CREATED','PHONE_VIEWED','DUPLICATE_DETECTED','DUPLICATE_OVERRIDE','CANCELLED','FOLLOWUP_ADDED',
  'FOLLOWUP_VIEWED','POOL_RELEASED','POOL_CLAIMED','POOL_CLAIM_REQUESTED','POOL_CLAIM_APPROVED',
  'POOL_CLAIM_REJECTED','MERGED','MERGE_REVERSED','STUDENT_LINKED','OWNER_ASSIGNED',
  'AUTO_RECYCLED','RECYCLE_POLICY_UPDATED','CLAIM_POLICY_UPDATED'));
ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_check;
ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_check CHECK (
  (action IN ('CREATED','PHONE_VIEWED','FOLLOWUP_ADDED','FOLLOWUP_VIEWED','POOL_RELEASED',
    'POOL_CLAIMED','POOL_CLAIM_REQUESTED','POOL_CLAIM_APPROVED','POOL_CLAIM_REJECTED','MERGED',
    'MERGE_REVERSED','STUDENT_LINKED','OWNER_ASSIGNED','AUTO_RECYCLED') AND customer_id IS NOT NULL)
  OR (action IN ('DUPLICATE_DETECTED','CANCELLED','RECYCLE_POLICY_UPDATED','CLAIM_POLICY_UPDATED') AND request_id IS NOT NULL)
  OR (action='DUPLICATE_OVERRIDE' AND customer_id IS NOT NULL AND request_id IS NOT NULL));
