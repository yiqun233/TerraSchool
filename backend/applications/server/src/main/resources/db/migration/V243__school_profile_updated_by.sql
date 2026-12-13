-- 学校档案最近修改人：档案保存与启停在同一条学校行上记录操作账号和修改时间，
-- 供学校档案面板直接核对“最近修改的账号与本地时间”，无需联查审计流水。
ALTER TABLE organization.unit
  ADD COLUMN updated_at timestamptz,
  ADD COLUMN updated_by uuid;

-- 只追加两列的写权限；账号删除后仍保留原账号主键，作为历史快照，不建外键。
GRANT UPDATE(updated_at, updated_by) ON organization.unit TO ts_app;

-- 建校幂等记录同时保存当次提交的学校编码：同一 requestId 重放时编码不一致必须拒绝。
ALTER TABLE organization.school_creation_request ADD COLUMN code varchar(50);
