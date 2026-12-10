-- 员工开户使用临时初始密码；允许业务账号创建事务一并写入首次改密标记。
-- 保持列级最小授权，不授予 ts_app 对 identity.account 的整表 INSERT 权限。
GRANT INSERT(password_change_required) ON identity.account TO ts_app;
