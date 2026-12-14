-- 招生闭环缺口补齐：
-- 1) 共享授予按申请有效期自动失效（旧系统共享/公转私都有有效期语义，此前只记录申请到期日）；
-- 2) 客户导入支持「重复手机号例外导入」并留下例外原因（复用 CUSTOMER_DUPLICATE_OVERRIDE 权限）；
-- 3) 转化统计可导出 CSV，导出动作写入客户审计。

-- 共享授予有效期：审批通过时从申请单带入，历史共享按原申请回填。
ALTER TABLE admissions.customer_share ADD COLUMN expires_at date;
COMMENT ON COLUMN admissions.customer_share.expires_at IS
  '共享失效日（含当日仍可见）；为空表示长期有效，由每日任务按此字段撤销过期共享。';
-- admissions.customer_share 是 FORCE ROW LEVEL SECURITY：迁移连接没有 app.tenant_id，策略对表 owner
-- 同样过滤，回填写入会命中 0 行。回填期间临时关闭 FORCE，结束后立即恢复（同 V113/V114/V115）。
ALTER TABLE admissions.customer_share NO FORCE ROW LEVEL SECURITY;

UPDATE admissions.customer_share s
SET expires_at=r.requested_until
FROM admissions.customer_share_request r
WHERE r.tenant_id=s.tenant_id AND r.id=s.request_id AND s.expires_at IS NULL;

ALTER TABLE admissions.customer_share FORCE ROW LEVEL SECURITY;
CREATE INDEX customer_share_expiry
  ON admissions.customer_share(tenant_id,expires_at)
  WHERE revoked_at IS NULL AND expires_at IS NOT NULL;

-- 导入批次留痕：是否启用重复例外与例外原因，便于招生主管回看。
ALTER TABLE admissions.customer_import_batch
  ADD COLUMN duplicate_override boolean NOT NULL DEFAULT false,
  ADD COLUMN duplicate_override_reason varchar(200);
COMMENT ON COLUMN admissions.customer_import_batch.duplicate_override IS
  '本批是否对校内重复手机号按例外创建；例外行在行明细里仍是 CREATED，message 说明原因。';

-- 客户审计动作：统计导出（无单个客户、无请求号）与导入失败行导出（批次请求号）。
DO $$
DECLARE constraint_row record;
BEGIN
  FOR constraint_row IN
    SELECT conname,pg_get_expr(conbin,conrelid) AS expression
    FROM pg_constraint
    WHERE conrelid='audit.customer_event'::regclass
      AND conname IN ('customer_event_action_check','customer_event_check')
  LOOP
    EXECUTE format('ALTER TABLE audit.customer_event DROP CONSTRAINT %I',constraint_row.conname);
    IF constraint_row.conname='customer_event_action_check' THEN
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''STATISTICS_EXPORTED'',''IMPORT_EXPORTED''))',
        constraint_row.conname,constraint_row.expression);
    ELSE
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR (action=''IMPORT_EXPORTED'' AND customer_id IS NULL AND request_id IS NOT NULL) OR (action=''STATISTICS_EXPORTED'' AND customer_id IS NULL AND request_id IS NULL))',
        constraint_row.conname,constraint_row.expression);
    END IF;
  END LOOP;
END $$;
