-- 仅列出需要人工核对的账号标识。
WITH names AS (
 SELECT tenant_id,id,lower(btrim(login)) AS name FROM identity.account
 UNION
 SELECT tenant_id,account_id,lower(btrim(login)) FROM identity.account_login_history WHERE released_at IS NULL
)
SELECT tenant_id,array_agg(id ORDER BY id) AS accounts FROM names
GROUP BY tenant_id,name HAVING count(*)>1;
