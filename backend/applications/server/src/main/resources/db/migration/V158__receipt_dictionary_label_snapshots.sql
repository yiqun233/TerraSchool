ALTER TABLE funds.receipt
  ADD COLUMN method_label_snapshot varchar(100),
  ADD COLUMN purpose_label_snapshot varchar(100);

UPDATE funds.receipt
SET method_label_snapshot = CASE method
      WHEN 'CASH' THEN '现金'
      WHEN 'BANK' THEN '银行转账'
      ELSE '其他'
    END,
    purpose_label_snapshot = CASE purpose
      WHEN 'DEPOSIT' THEN '定金'
      WHEN 'TUITION' THEN '学费'
      ELSE '预收或历史收款'
    END;

ALTER TABLE funds.receipt
  ALTER COLUMN method_label_snapshot SET NOT NULL,
  ALTER COLUMN purpose_label_snapshot SET NOT NULL;

COMMENT ON COLUMN funds.receipt.method_label_snapshot IS
  '收款时的支付方式显示名快照；业务代码保存在 method';
COMMENT ON COLUMN funds.receipt.purpose_label_snapshot IS
  '收款时的金额类型显示名快照；业务代码保存在 purpose';
