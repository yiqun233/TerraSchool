-- 公转私与共享申请：沿用旧系统 0-3 申请状态语义，扩展撤回与过期。
CREATE TABLE admissions.customer_transfer_request (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  applicant_id uuid NOT NULL,
  target_owner_id uuid NOT NULL,
  request_id uuid NOT NULL,
  customer_version bigint NOT NULL,
  fingerprint varchar(64) NOT NULL,
  reason varchar(300) NOT NULL,
  requested_until date,
  status varchar(12) NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED','WITHDRAWN','EXPIRED')),
  decision_reason varchar(300),
  decided_by uuid,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  decided_at timestamptz,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,applicant_id,request_id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,customer_id) REFERENCES admissions.customer(tenant_id,id),
  FOREIGN KEY (tenant_id,applicant_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,target_owner_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,decided_by) REFERENCES identity.account(tenant_id,id),
  CHECK ((status='PENDING' AND decided_by IS NULL AND decided_at IS NULL)
      OR (status<>'PENDING' AND decided_at IS NOT NULL))
);
CREATE UNIQUE INDEX customer_transfer_one_pending
  ON admissions.customer_transfer_request(tenant_id,customer_id) WHERE status='PENDING';
CREATE INDEX customer_transfer_school_status
  ON admissions.customer_transfer_request(tenant_id,school_id,status,created_at,id);

CREATE TABLE admissions.customer_share_request (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  applicant_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  reason varchar(300) NOT NULL,
  requested_until date,
  status varchar(12) NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED','WITHDRAWN','EXPIRED')),
  decision_reason varchar(300),
  decided_by uuid,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  decided_at timestamptz,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,applicant_id,request_id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,customer_id) REFERENCES admissions.customer(tenant_id,id),
  FOREIGN KEY (tenant_id,applicant_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,decided_by) REFERENCES identity.account(tenant_id,id),
  CHECK ((status='PENDING' AND decided_by IS NULL AND decided_at IS NULL)
      OR (status<>'PENDING' AND decided_at IS NOT NULL))
);
CREATE UNIQUE INDEX customer_share_request_one_pending
  ON admissions.customer_share_request(tenant_id,customer_id) WHERE status='PENDING';
CREATE INDEX customer_share_request_school_status
  ON admissions.customer_share_request(tenant_id,school_id,status,created_at,id);

CREATE TABLE admissions.customer_share_request_target (
  tenant_id uuid NOT NULL,
  request_id uuid NOT NULL,
  employee_id uuid NOT NULL,
  PRIMARY KEY (tenant_id,request_id,employee_id),
  FOREIGN KEY (tenant_id,request_id) REFERENCES admissions.customer_share_request(tenant_id,id) ON DELETE CASCADE,
  FOREIGN KEY (tenant_id,employee_id) REFERENCES identity.account(tenant_id,id)
);

CREATE TABLE admissions.customer_share (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  employee_id uuid NOT NULL,
  granted_by uuid NOT NULL,
  request_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  revoked_at timestamptz,
  revoked_by uuid,
  version bigint NOT NULL DEFAULT 0,
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,customer_id) REFERENCES admissions.customer(tenant_id,id),
  FOREIGN KEY (tenant_id,employee_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,granted_by) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY (tenant_id,revoked_by) REFERENCES identity.account(tenant_id,id)
);
CREATE UNIQUE INDEX customer_share_active_unique
  ON admissions.customer_share(tenant_id,customer_id,employee_id) WHERE revoked_at IS NULL;
CREATE INDEX customer_share_employee_page
  ON admissions.customer_share(tenant_id,employee_id,created_at) WHERE revoked_at IS NULL;

DO $$
DECLARE table_name text;
BEGIN
  FOREACH table_name IN ARRAY ARRAY[
    'customer_transfer_request','customer_share_request','customer_share_request_target','customer_share'
  ] LOOP
    EXECUTE format('ALTER TABLE admissions.%I ENABLE ROW LEVEL SECURITY',table_name);
    EXECUTE format('ALTER TABLE admissions.%I FORCE ROW LEVEL SECURITY',table_name);
    EXECUTE format(
      'CREATE POLICY tenant_scope ON admissions.%I USING (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid) WITH CHECK (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid)',
      table_name);
  END LOOP;
END $$;

GRANT SELECT,INSERT,UPDATE ON admissions.customer_transfer_request TO ts_app;
GRANT SELECT,INSERT,UPDATE ON admissions.customer_share_request TO ts_app;
GRANT SELECT,INSERT,DELETE ON admissions.customer_share_request_target TO ts_app;
GRANT SELECT,INSERT,UPDATE ON admissions.customer_share TO ts_app;

DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid,c.conname) IN (
      ('audit.customer_event'::regclass,'customer_event_action_check'),
      ('audit.customer_event'::regclass,'customer_event_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    IF rule.conname='customer_event_action_check' THEN
      EXECUTE format(
        'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''TRANSFER_REQUESTED'',''TRANSFER_APPROVED'',''TRANSFER_REJECTED'',''TRANSFER_WITHDRAWN'',''TRANSFER_EXPIRED'',''SHARE_REQUESTED'',''SHARE_APPROVED'',''SHARE_REJECTED'',''SHARE_WITHDRAWN'',''SHARE_EXPIRED'',''SHARE_REVOKED''))',
        rule.target,rule.conname,rule.expression);
    ELSE
      EXECUTE format(
        'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR (action IN (''TRANSFER_REQUESTED'',''TRANSFER_APPROVED'',''TRANSFER_REJECTED'',''TRANSFER_WITHDRAWN'',''TRANSFER_EXPIRED'',''SHARE_REQUESTED'',''SHARE_APPROVED'',''SHARE_REJECTED'',''SHARE_WITHDRAWN'',''SHARE_EXPIRED'',''SHARE_REVOKED'') AND customer_id IS NOT NULL AND request_id IS NOT NULL))',
        rule.target,rule.conname,rule.expression);
    END IF;
  END LOOP;
END $$;
-- 新增客户申请动作：扩展权限动作约束（角色动作与账号授权两张表）。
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
    EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''CUSTOMER_TRANSFER_APPLY'',''CUSTOMER_SHARE_APPLY'',''CUSTOMER_ACCESS_AUDIT''))',
        rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;
