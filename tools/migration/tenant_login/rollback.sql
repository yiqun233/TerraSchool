BEGIN;
LOCK TABLE identity.account,identity.account_login_history IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
 IF EXISTS(SELECT FROM identity.account GROUP BY lower(btrim(login)) HAVING count(*)>1) THEN
 RAISE EXCEPTION 'GLOBAL_LOGIN_CONFLICT';
 END IF;
 IF NOT EXISTS(SELECT FROM pg_constraint WHERE conrelid='identity.account'::regclass AND conname='account_login_key') THEN
 ALTER TABLE identity.account ADD CONSTRAINT account_login_key UNIQUE(login);
 END IF;
END $$;
UPDATE identity.login_policy SET scoped=false;
COMMIT;
