-- A07-01：保留旧系统员工审核状态，但不将其等同于当前员工启停状态。
ALTER TABLE organization.employee
  ADD COLUMN legacy_review_status boolean;

COMMENT ON COLUMN organization.employee.legacy_review_status IS
  '旧系统员工审核状态快照；NULL 表示未迁入/未知，不参与当前员工启停或授权判断';
