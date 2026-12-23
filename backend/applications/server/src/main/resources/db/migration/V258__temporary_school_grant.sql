-- 到期只停止放权，保留原规则供管理、审计和交接查询。
ALTER TABLE identity.account_permission
  ADD COLUMN expires_at timestamptz,
  ADD COLUMN grant_reason varchar(200),
  ADD CONSTRAINT temporary_school_grant CHECK (
    expires_at IS NULL OR (effect='ALLOW' AND school_id IS NOT NULL
      AND action NOT IN ('AUTHORIZATION_MANAGE','TENANT_BRANDING_WRITE','ORGANIZATION_MAINTAIN')
      AND nullif(btrim(grant_reason),'') IS NOT NULL)
  );

CREATE VIEW identity.active_account_permission WITH (security_invoker=true) AS
  SELECT account_id,tenant_id,school_id,action,effect FROM identity.account_permission
  WHERE expires_at IS NULL OR expires_at > statement_timestamp();
GRANT SELECT ON identity.active_account_permission TO ts_app,ts_identity;
