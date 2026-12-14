ALTER TABLE identity.list_view_user_preference
  ADD COLUMN personal_enabled boolean NOT NULL DEFAULT true;

-- identity.list_view_user_preference 是 FORCE ROW LEVEL SECURITY：迁移连接没有 app.tenant_id，策略对表 owner
-- 同样过滤，回填写入会命中 0 行。回填期间临时关闭 FORCE，结束后立即恢复（同 V113/V114/V115）。
ALTER TABLE identity.list_view_user_preference NO FORCE ROW LEVEL SECURITY;

UPDATE identity.list_view_user_preference
  SET personal_enabled=false
  WHERE preference IS NULL;

ALTER TABLE identity.list_view_user_preference FORCE ROW LEVEL SECURITY;

ALTER TABLE identity.list_view_user_preference
  ADD CONSTRAINT list_view_user_preference_enabled_check
  CHECK (NOT personal_enabled OR preference IS NOT NULL);
