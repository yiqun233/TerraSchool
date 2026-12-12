-- A03-03 学校安全删除：只允许删除误建且没有任何业务数据的学校，删除为软删除。
-- 学校仍是 organization.unit 的 kind='SCHOOL' 行；删除期间保留原行以支持恢复和审计追溯。
ALTER TABLE organization.unit
  ADD COLUMN deleted_at timestamptz,
  ADD COLUMN deleted_by uuid,
  ADD COLUMN delete_reason varchar(200);

-- 三个删除标记必须同时存在或同时为空，避免只写一半的“半删除”状态。
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_deletion_metadata CHECK (
    deleted_at IS NOT NULL OR (deleted_by IS NULL AND delete_reason IS NULL)
  );
-- 只有学校可以删除；校区和部门随学校一并由阻断规则保护。
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_school_only_deleted CHECK (kind = 'SCHOOL' OR deleted_at IS NULL);
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_deleted_school_reason CHECK (
    deleted_at IS NULL
    OR (deleted_by IS NOT NULL AND length(trim(delete_reason)) > 0)
  );

-- 已删除学校不再占用编码：回收站保留期间允许用同一编码重建，恢复时由应用层复检冲突。
DROP INDEX organization.unit_school_code;
CREATE UNIQUE INDEX unit_school_code ON organization.unit(tenant_id, code)
  WHERE kind = 'SCHOOL' AND code IS NOT NULL AND deleted_at IS NULL;

-- 回收站列表按删除时间倒序分页，只覆盖已删除学校。
CREATE INDEX unit_school_deleted ON organization.unit(tenant_id, deleted_at DESC)
  WHERE kind = 'SCHOOL' AND deleted_at IS NOT NULL;

GRANT UPDATE(deleted_at, deleted_by, delete_reason) ON organization.unit TO ts_app;

-- 失败审计动作：删除与恢复学校。取旧表达式再追加，保留后续迁移新增的动作。
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='operation_failure_action_check' AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format(
    'ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check CHECK ((%s) OR action IN (''ORGANIZATION_SCHOOL_DELETE'',''ORGANIZATION_SCHOOL_RESTORE''))',
    previous);
END $$;
