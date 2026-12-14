ALTER TABLE funds.receipt
  ADD COLUMN method_label_snapshot varchar(100),
  ADD COLUMN purpose_label_snapshot varchar(100);

-- 这张表是 ENABLE + FORCE ROW LEVEL SECURITY：FORCE 让表 owner 也受策略约束，
-- 而迁移连接没有 app.tenant_id，策略求值为 NULL，UPDATE 会命中 0 行，随后 SET NOT NULL
-- 报 23502。回填必须临时关掉 FORCE（owner 暂时可见全表），语句结束立即恢复，
-- 与 V113/V114/V115 同一条路径；期间非 owner 角色仍受策略约束。
ALTER TABLE funds.receipt NO FORCE ROW LEVEL SECURITY;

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

ALTER TABLE funds.receipt FORCE ROW LEVEL SECURITY;

ALTER TABLE funds.receipt
  ALTER COLUMN method_label_snapshot SET NOT NULL,
  ALTER COLUMN purpose_label_snapshot SET NOT NULL;

COMMENT ON COLUMN funds.receipt.method_label_snapshot IS
  '收款时的支付方式显示名快照；业务代码保存在 method';
COMMENT ON COLUMN funds.receipt.purpose_label_snapshot IS
  '收款时的金额类型显示名快照；业务代码保存在 purpose';
