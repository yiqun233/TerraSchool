-- 登录名变更保留旧名归属，改名前后均写入账号生命周期审计。
ALTER TABLE audit.account_lifecycle_event
  ADD COLUMN previous_login varchar(150),
  ADD COLUMN next_login varchar(150);

CREATE TABLE identity.account_login_history (
  login varchar(150) PRIMARY KEY,
  tenant_id uuid NOT NULL,
  account_id uuid NOT NULL,
  changed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE identity.account_login_history IS
  '曾使用登录名及原账号归属；保留为历史身份事实，在登录名复用规则确定前不删除或释放。';

CREATE FUNCTION identity.reserve_account_login_history() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, identity
AS $reserve$
DECLARE
  historical_login text;
BEGIN
  -- 当前登录名有全局唯一约束；本锁把“检查历史名+登记旧名”与并发开户串行化。
  PERFORM pg_advisory_xact_lock(hashtextextended('identity:account-login-history', 0));

  IF TG_OP = 'INSERT' THEN
    IF EXISTS (SELECT 1 FROM identity.account_login_history h WHERE h.login = NEW.login) THEN
      RAISE EXCEPTION USING
        ERRCODE = '23505',
        MESSAGE = 'ACCOUNT_LOGIN_UNAVAILABLE',
        CONSTRAINT = 'account_login_history_pkey';
    END IF;
    RETURN NEW;
  END IF;

  IF NEW.login IS DISTINCT FROM OLD.login THEN
    SELECT h.login INTO historical_login
      FROM identity.account_login_history h
      WHERE h.login = NEW.login;
    IF FOUND THEN
      RAISE EXCEPTION USING
        ERRCODE = '23505',
        MESSAGE = 'ACCOUNT_LOGIN_UNAVAILABLE',
        CONSTRAINT = 'account_login_history_pkey';
    END IF;
    INSERT INTO identity.account_login_history(login, tenant_id, account_id)
      VALUES (OLD.login, OLD.tenant_id, OLD.id)
      ON CONFLICT (login) DO NOTHING;
  END IF;
  RETURN NEW;
END;
$reserve$;

CREATE TRIGGER account_login_history_guard
  BEFORE INSERT OR UPDATE OF login ON identity.account
  FOR EACH ROW EXECUTE FUNCTION identity.reserve_account_login_history();

-- 直接改登录名也必须递增凭据版本，确保旧会话立即失效。
CREATE OR REPLACE FUNCTION identity.ensure_credential_version() RETURNS trigger
LANGUAGE plpgsql AS $guard$
BEGIN
  IF NEW.credential_version < OLD.credential_version THEN
    RAISE EXCEPTION 'credential version cannot decrease';
  END IF;
  IF (NEW.active IS DISTINCT FROM OLD.active
      OR NEW.password_hash IS DISTINCT FROM OLD.password_hash
      OR NEW.login IS DISTINCT FROM OLD.login)
      AND NEW.credential_version = OLD.credential_version THEN
    NEW.credential_version := OLD.credential_version + 1;
  END IF;
  RETURN NEW;
END;
$guard$;
DROP TRIGGER account_credential_version ON identity.account;
CREATE TRIGGER account_credential_version
  BEFORE UPDATE OF active, password_hash, login, credential_version ON identity.account
  FOR EACH ROW EXECUTE FUNCTION identity.ensure_credential_version();
GRANT UPDATE(login) ON identity.account TO ts_app;

DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname = 'operation_failure_action_check'
      AND conrelid = 'audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format(
    'ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check CHECK ((%s) OR action = ''ACCOUNT_LOGIN_RENAME'')',
    previous);
END $$;
