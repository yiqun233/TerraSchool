CREATE TABLE organization.employee_account_onboarding_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  employee_id uuid NOT NULL,
  school_id uuid NOT NULL,
  login varchar(150) NOT NULL,
  account_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id),
  FOREIGN KEY (tenant_id, school_id, employee_id)
    REFERENCES organization.employee(tenant_id, school_id, id),
  FOREIGN KEY (tenant_id, account_id) REFERENCES identity.account(tenant_id, id)
);

ALTER TABLE organization.employee_account_onboarding_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.employee_account_onboarding_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.employee_account_onboarding_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON organization.employee_account_onboarding_request TO ts_app;
