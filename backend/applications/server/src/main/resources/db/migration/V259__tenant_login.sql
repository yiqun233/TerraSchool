-- 同租户冲突由唯一索引拒绝，历史冲突先人工核实。
CREATE UNIQUE INDEX account_tenant_login_key ON identity.account(tenant_id,lower(btrim(login)));
ALTER TABLE identity.account_login_history DROP CONSTRAINT account_login_history_pkey;
CREATE UNIQUE INDEX account_login_history_pkey ON identity.account_login_history(tenant_id,lower(btrim(login)));
CREATE TABLE identity.login_policy(singleton boolean PRIMARY KEY CHECK(singleton), scoped boolean NOT NULL);
INSERT INTO identity.login_policy VALUES(true,false);
GRANT SELECT ON identity.login_policy TO ts_identity;
CREATE FUNCTION identity.keep_tenant_code() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.code IS DISTINCT FROM OLD.code THEN RAISE EXCEPTION 'TENANT_CODE_CHANGE_REQUIRES_REVIEW'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER keep_tenant_code BEFORE UPDATE OF code ON identity.tenant
 FOR EACH ROW EXECUTE FUNCTION identity.keep_tenant_code();
CREATE TABLE identity.login_attempt(account_id uuid PRIMARY KEY REFERENCES identity.account(id) ON DELETE CASCADE,
 version bigint NOT NULL, failures int NOT NULL, until_at timestamptz NOT NULL);
GRANT SELECT ON identity.login_attempt TO ts_identity;
CREATE FUNCTION identity.login_result(subject uuid, ver bigint, ok boolean) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,identity AS $$
BEGIN
 IF NOT EXISTS(SELECT FROM identity.account WHERE id=subject AND credential_version=ver FOR SHARE) THEN RETURN; END IF;
 IF ok THEN DELETE FROM identity.login_attempt WHERE account_id=subject AND version=ver AND (failures<5 OR until_at<=now());
 ELSE
 INSERT INTO identity.login_attempt AS old_attempt VALUES(subject,ver,1,now()+interval '15 min')
 ON CONFLICT(account_id) DO UPDATE SET version=ver,
 failures=CASE WHEN old_attempt.version<>ver OR old_attempt.until_at<=now() THEN 1 ELSE old_attempt.failures+1 END,
 until_at=CASE WHEN old_attempt.version<>ver OR old_attempt.until_at<=now() OR old_attempt.failures=4 THEN now()+interval '15 min' ELSE old_attempt.until_at END
 WHERE old_attempt.version<>ver OR old_attempt.failures<5 OR old_attempt.until_at<=now();
 END IF;
END $$;
REVOKE ALL ON FUNCTION identity.login_result(uuid,bigint,boolean) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION identity.login_result(uuid,bigint,boolean) TO ts_identity;
CREATE OR REPLACE FUNCTION identity.reserve_account_login_history() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, identity
AS $reserve$
DECLARE
  held boolean;
BEGIN
  NEW.login:=btrim(NEW.login);
  IF NEW.login='' OR NEW.login ~ '[[:space:][:cntrl:]​-‏‪-‮⁠-⁯﻿]' THEN
    RAISE EXCEPTION 'INVALID_LOGIN' USING ERRCODE='23514';
  END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended('identity:account-login-history', 0));

  IF TG_OP = 'INSERT' THEN
    SELECT h.released_at IS NULL INTO held
      FROM identity.account_login_history h WHERE h.tenant_id=NEW.tenant_id AND lower(btrim(h.login)) = lower(NEW.login);
    IF FOUND THEN
      IF held THEN
        RAISE EXCEPTION USING
          ERRCODE = '23505',
          MESSAGE = 'ACCOUNT_LOGIN_UNAVAILABLE',
          CONSTRAINT = 'account_login_history_pkey';
      END IF;
      -- 已释放的登录名被新账号重新占用：历史行改记到当前持有人并回到占用状态。
      UPDATE identity.account_login_history
        SET tenant_id = NEW.tenant_id,
            account_id = NEW.id,
            changed_at = CURRENT_TIMESTAMP,
            released_at = NULL,
            released_by = NULL
        WHERE tenant_id=NEW.tenant_id AND lower(btrim(login)) = lower(NEW.login);
    END IF;
    RETURN NEW;
  END IF;

  IF lower(NEW.login) IS DISTINCT FROM lower(btrim(OLD.login)) THEN
    SELECT h.released_at IS NULL INTO held
      FROM identity.account_login_history h WHERE h.tenant_id=NEW.tenant_id AND lower(btrim(h.login)) = lower(NEW.login);
    IF FOUND THEN
      IF held THEN
        RAISE EXCEPTION USING
          ERRCODE = '23505',
          MESSAGE = 'ACCOUNT_LOGIN_UNAVAILABLE',
          CONSTRAINT = 'account_login_history_pkey';
      END IF;
      UPDATE identity.account_login_history
        SET tenant_id = OLD.tenant_id,
            account_id = OLD.id,
            changed_at = CURRENT_TIMESTAMP,
            released_at = NULL,
            released_by = NULL
        WHERE tenant_id=NEW.tenant_id AND lower(btrim(login)) = lower(NEW.login);
    END IF;
    INSERT INTO identity.account_login_history(login, tenant_id, account_id)
      VALUES (OLD.login, OLD.tenant_id, OLD.id)
      ON CONFLICT (tenant_id,lower(btrim(login))) DO UPDATE
        SET tenant_id = EXCLUDED.tenant_id,
            account_id = EXCLUDED.account_id,
            changed_at = CURRENT_TIMESTAMP,
            released_at = NULL,
            released_by = NULL;
  END IF;
  RETURN NEW;
END;
$reserve$;
CREATE OR REPLACE FUNCTION platform.reset_tenant_admin_password(
  p_operator uuid,
  p_tenant uuid,
  p_login varchar,
  p_new_hash varchar)
RETURNS boolean
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, identity, platform
AS $$
DECLARE
  v_account uuid;
BEGIN
  SELECT a.id INTO v_account
    FROM identity.account a
   WHERE a.tenant_id = p_tenant AND lower(btrim(a.login)) = lower(btrim(p_login)) AND a.tenant_admin
     FOR UPDATE;
  IF NOT FOUND THEN
    RETURN false;
  END IF;

  UPDATE identity.account
     SET password_hash = p_new_hash,
         password_change_required = true,
         credential_version = credential_version + 1
   WHERE id = v_account;

  INSERT INTO platform.audit_event(operator_id, action, tenant_id, changed_fields, trace_id)
  VALUES (p_operator, 'TENANT_ADMIN_PASSWORD_RESET', p_tenant,
          'login=' || p_login, uuidv7());

  RETURN true;
END;
$$;

