ALTER TABLE teaching.class_withdrawal
  ADD COLUMN reason_code varchar(64);

ALTER TABLE teaching.class_withdrawal
  ADD CONSTRAINT class_withdrawal_reason_code_format
    CHECK (reason_code IS NULL OR reason_code ~ '^[A-Z][A-Z0-9_]{0,63}$');

COMMENT ON COLUMN teaching.class_withdrawal.reason_code IS
  '退班原因稳定字典代码；reason 保存提交时的名称快照';
