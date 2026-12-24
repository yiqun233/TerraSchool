BEGIN;
LOCK TABLE identity.account,identity.account_login_history IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
 IF EXISTS(SELECT FROM identity.account a JOIN identity.account_login_history h
 ON a.tenant_id=h.tenant_id AND lower(btrim(a.login))=lower(btrim(h.login))
 WHERE h.released_at IS NULL AND a.id<>h.account_id) THEN
 RAISE EXCEPTION 'LOGIN_HISTORY_CONFLICT';
 END IF;
END $$;
UPDATE identity.login_policy SET scoped=true;
ALTER TABLE identity.account DROP CONSTRAINT IF EXISTS account_login_key;
COMMIT;
