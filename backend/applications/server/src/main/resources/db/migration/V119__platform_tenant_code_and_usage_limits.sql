-- 短码只作为可读标识。默认值也覆盖内部建租户入口和升级前已有的租户。
ALTER TABLE identity.tenant
  ADD COLUMN code varchar(24) NOT NULL DEFAULT ('ts-' || left(replace(gen_random_uuid()::text,'-',''),12)),
  ADD CONSTRAINT tenant_code_format CHECK (code ~ '^[a-z0-9][a-z0-9-]{1,22}[a-z0-9]$'),
  ADD CONSTRAINT tenant_code_key UNIQUE(code);

CREATE FUNCTION platform.provision_tenant(
  p_operator uuid, p_request_id uuid, p_fingerprint char(64), p_tenant_name varchar,
  p_admin_login varchar, p_admin_hash varchar, p_admin_name varchar, p_code varchar)
RETURNS TABLE(tenant_id uuid, account_id uuid, tenant_code varchar)
LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,identity,platform
AS $$
DECLARE
  previous platform.provisioning_request;
  customer_code varchar := nullif(lower(btrim(p_code)), '');
  actual_code varchar;
  new_tenant uuid;
  new_account uuid;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM platform.operator o JOIN platform.operator_permission p ON p.operator_id=o.id
      WHERE o.id=p_operator AND o.active AND p.action='TENANT_CREATE' AND p.effect='ALLOW') THEN
    RAISE EXCEPTION 'TENANT_CREATE_ACCESS_DENIED';
  END IF;
  IF p_request_id IS NULL THEN RAISE EXCEPTION 'REQUEST_ID_REQUIRED'; END IF;
  IF p_tenant_name IS NULL OR length(trim(p_tenant_name)) = 0 THEN
    RAISE EXCEPTION 'TENANT_NAME_REQUIRED';
  END IF;
  IF p_admin_login IS NULL OR length(trim(p_admin_login)) < 3 THEN
    RAISE EXCEPTION 'ADMIN_LOGIN_REQUIRED';
  END IF;
  IF customer_code IS NOT NULL AND customer_code !~ '^[a-z0-9][a-z0-9-]{1,22}[a-z0-9]$' THEN
    RAISE EXCEPTION 'INVALID_TENANT_CODE';
  END IF;

  PERFORM pg_advisory_xact_lock(hashtextextended(
    'platform-provision:' || p_operator::text || ':' || p_request_id::text, 0));
  SELECT * INTO previous FROM platform.provisioning_request
    WHERE operator_id=p_operator AND request_id=p_request_id;
  IF FOUND THEN
    IF previous.fingerprint <> p_fingerprint THEN RAISE EXCEPTION 'IDEMPOTENCY_MISMATCH'; END IF;
    IF previous.status='ACTIVE' THEN
      RETURN QUERY SELECT previous.tenant_id, previous.account_id, t.code
        FROM identity.tenant t WHERE t.id=previous.tenant_id;
      RETURN;
    END IF;
    DELETE FROM platform.provisioning_request WHERE id=previous.id;
  END IF;

  FOR attempt IN 1..4 LOOP
    IF customer_code IS NULL THEN
      INSERT INTO identity.tenant(id,name) VALUES (uuidv7(),trim(p_tenant_name))
        ON CONFLICT ON CONSTRAINT tenant_code_key DO NOTHING RETURNING id,code INTO new_tenant,actual_code;
    ELSE
      INSERT INTO identity.tenant(id,name,code) VALUES (uuidv7(),trim(p_tenant_name),customer_code)
        ON CONFLICT ON CONSTRAINT tenant_code_key DO NOTHING RETURNING id,code INTO new_tenant,actual_code;
      IF new_tenant IS NULL THEN RAISE EXCEPTION 'TENANT_CODE_TAKEN'; END IF;
    END IF;
    EXIT WHEN new_tenant IS NOT NULL;
  END LOOP;
  IF new_tenant IS NULL THEN RAISE EXCEPTION 'TENANT_CODE_GENERATION_FAILED'; END IF;

  INSERT INTO identity.account(tenant_id,login,password_hash,tenant_admin,password_change_required)
    VALUES (new_tenant,trim(p_admin_login),p_admin_hash,true,true) RETURNING id INTO new_account;
  INSERT INTO platform.provisioning_request(
    operator_id,request_id,fingerprint,status,tenant_id,account_id,tenant_name,admin_login,finished_at)
    VALUES (p_operator,p_request_id,p_fingerprint,'ACTIVE',new_tenant,new_account,trim(p_tenant_name),trim(p_admin_login),now());
  INSERT INTO platform.audit_event(operator_id,action,tenant_id,changed_fields,trace_id)
    VALUES (p_operator,'TENANT_PROVISIONED',new_tenant,'admin=' || trim(p_admin_login) || ',code=' || actual_code,uuidv7());
  RETURN QUERY SELECT new_tenant,new_account,actual_code;
END;
$$;
REVOKE ALL ON FUNCTION platform.provision_tenant(uuid,uuid,char,varchar,varchar,varchar,varchar,varchar) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION platform.provision_tenant(uuid,uuid,char,varchar,varchar,varchar,varchar,varchar) TO ts_platform;

-- 保留旧开通函数签名，旧调用也通过同一并发和幂等路径开通。
CREATE OR REPLACE FUNCTION platform.provision_tenant(
  p_operator uuid, p_request_id uuid, p_fingerprint char(64), p_tenant_name varchar,
  p_admin_login varchar, p_admin_hash varchar, p_admin_name varchar)
RETURNS TABLE(tenant_id uuid, account_id uuid)
LANGUAGE sql SECURITY DEFINER
SET search_path=pg_catalog,identity,platform
AS $$
  SELECT provisioned.tenant_id,provisioned.account_id FROM platform.provision_tenant(
    p_operator,p_request_id,p_fingerprint,p_tenant_name,p_admin_login,p_admin_hash,p_admin_name,NULL::varchar) AS provisioned;
$$;

-- 学校表启用了强制行级权限。计数函数按租户建立上下文，退出时恢复原上下文。
CREATE OR REPLACE FUNCTION platform.tenant_summary(p_tenant uuid)
RETURNS TABLE(schools bigint, accounts bigint, administrators bigint)
LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,identity,organization,platform
AS $$
DECLARE
  previous_tenant text := current_setting('app.tenant_id',true);
BEGIN
  PERFORM set_config('app.tenant_id',coalesce(p_tenant::text,''),true);
  RETURN QUERY SELECT
    (SELECT count(*) FROM organization.unit u WHERE u.tenant_id=p_tenant AND u.kind='SCHOOL'),
    (SELECT count(*) FROM identity.account a WHERE a.tenant_id=p_tenant),
    (SELECT count(*) FROM identity.account a WHERE a.tenant_id=p_tenant AND a.tenant_admin);
  PERFORM set_config('app.tenant_id',coalesce(previous_tenant,''),true);
END;
$$;

CREATE OR REPLACE FUNCTION platform.tenant_totals()
RETURNS TABLE(schools bigint, accounts bigint)
LANGUAGE sql SECURITY DEFINER
SET search_path=pg_catalog,identity,platform
AS $$
  SELECT coalesce(sum(s.schools),0)::bigint,coalesce(sum(s.accounts),0)::bigint
    FROM identity.tenant t CROSS JOIN LATERAL platform.tenant_summary(t.id) s;
$$;

CREATE TABLE platform.tenant_usage_limit (
  tenant_id uuid PRIMARY KEY REFERENCES identity.tenant(id),
  school_threshold integer CHECK (school_threshold>0),
  account_threshold integer CHECK (account_threshold>0),
  version bigint NOT NULL CHECK(version>0)
);
GRANT SELECT ON platform.tenant_usage_limit TO ts_platform;

-- 用量来自既有统计。阈值仅由平台维护，租户业务写入无需读取本表。
CREATE FUNCTION platform.set_tenant_usage_limits(
  p_operator uuid, p_tenant uuid, p_version bigint, p_schools integer, p_accounts integer)
RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,identity,platform
AS $$
DECLARE
  previous platform.tenant_usage_limit;
  previous_version bigint;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM platform.operator o WHERE o.id=p_operator AND o.active)
      OR (SELECT count(*) FROM platform.operator_permission p WHERE p.operator_id=p_operator
          AND p.action IN ('TENANT_READ','TENANT_CREATE') AND p.effect='ALLOW') <> 2 THEN
    RAISE EXCEPTION 'USAGE_LIMIT_ACCESS_DENIED';
  END IF;
  IF p_version IS NULL OR p_version<0 OR p_schools<=0 OR p_accounts<=0 THEN
    RAISE EXCEPTION 'INVALID_USAGE_LIMIT';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM identity.tenant WHERE id=p_tenant) THEN
    RAISE EXCEPTION 'TENANT_NOT_FOUND';
  END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended('platform-usage:' || p_tenant::text,0));
  SELECT * INTO previous FROM platform.tenant_usage_limit WHERE tenant_id=p_tenant FOR UPDATE;
  previous_version := coalesce(previous.version,0);
  IF previous_version <> p_version THEN RAISE EXCEPTION 'USAGE_LIMIT_VERSION_CONFLICT'; END IF;
  IF previous.school_threshold IS NOT DISTINCT FROM p_schools
      AND previous.account_threshold IS NOT DISTINCT FROM p_accounts THEN
    RETURN previous_version;
  END IF;
  INSERT INTO platform.tenant_usage_limit(tenant_id,school_threshold,account_threshold,version)
    VALUES (p_tenant,p_schools,p_accounts,previous_version+1)
    ON CONFLICT(tenant_id) DO UPDATE SET school_threshold=excluded.school_threshold,
      account_threshold=excluded.account_threshold,version=excluded.version;
  INSERT INTO platform.audit_event(operator_id,action,tenant_id,changed_fields,trace_id)
    VALUES (p_operator,'TENANT_USAGE_LIMITS_UPDATED',p_tenant,
      format('schools=%s,accounts=%s',coalesce(p_schools::text,'unset'),coalesce(p_accounts::text,'unset')),uuidv7());
  RETURN previous_version+1;
END;
$$;
REVOKE ALL ON FUNCTION platform.set_tenant_usage_limits(uuid,uuid,bigint,integer,integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION platform.set_tenant_usage_limits(uuid,uuid,bigint,integer,integer) TO ts_platform;
