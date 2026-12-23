-- V250 后只读清点。由已授权的单租户会话运行。没有租户上下文时直接报错。
-- 按学校、问题类型返回原单号和金额，避免导出人员、账户和凭证明文。
WITH scope AS (
  SELECT current_setting('app.tenant_id')::uuid AS tenant_id
), review AS (
  SELECT f.tenant_id, f.school_id, f.id, f.amount,
    CASE WHEN f.phase='LEGACY' THEN 'LEGACY_PAYMENT'
         WHEN f.status='PREPARED' AND (r.id IS NULL OR r.status<>'ACTIVE'
           OR f.student_id<>r.student_id OR f.amount<>r.amount OR f.id<>r.refund_id)
           THEN 'CHECK_RESERVATION'
         WHEN f.status<>'PREPARED' AND r.status='ACTIVE' THEN 'CHECK_RELEASE'
         WHEN f.status='PREPARED' AND f.phase='UNKNOWN' THEN 'PAYMENT_UNKNOWN'
         WHEN f.status='PREPARED' AND f.phase='EXECUTING' THEN 'EXECUTION_UNCONFIRMED'
         WHEN f.status='PREPARED' AND f.phase='FAILED' THEN 'FAILED_HOLD'
    END AS issue
  FROM funds.cash_refund f
  LEFT JOIN funds.reservation r ON r.tenant_id=f.tenant_id AND r.id=f.reservation_id
  UNION ALL
  -- 仅统计有关联的追回单。普通已付退款不能被误判为应追回。
  SELECT f.tenant_id,f.school_id,f.id,abs(f.amount-sum(r.amount)),
         CASE WHEN bool_or(r.status<>'CONFIRMED' OR r.student_id<>f.student_id OR r.school_id<>f.school_id)
                OR f.status<>'PAID' THEN 'CHECK_RECOVERY_SOURCE'
              WHEN sum(r.amount)>f.amount THEN 'EXCESS_RECOVERY'
              ELSE 'PARTIAL_RECOVERY' END
    FROM funds.cash_refund f
    JOIN funds.payment_recovery p ON p.tenant_id=f.tenant_id AND p.refund_id=f.id
    JOIN funds.receipt r ON r.tenant_id=p.tenant_id AND r.id=p.receipt_id
    GROUP BY f.tenant_id,f.school_id,f.id,f.amount,f.status
    HAVING sum(r.amount)<>f.amount OR f.status<>'PAID'
        OR bool_or(r.status<>'CONFIRMED' OR r.student_id<>f.student_id OR r.school_id<>f.school_id)
  UNION ALL
  SELECT c.tenant_id,e.school_id,c.id,c.amount,'MISSING_HOURS_SOURCE'
    FROM enrollment.hours_cancellation c
    JOIN enrollment.enrollment e ON e.tenant_id=c.tenant_id AND e.id=c.enrollment_id
    WHERE c.reversal_of IS NULL AND NOT EXISTS (
      SELECT 1 FROM funds.hours_return h WHERE h.tenant_id=c.tenant_id AND h.hours_id=c.id)
  UNION ALL
  SELECT c.tenant_id,e.school_id,c.id,c.amount,'MISSING_SERVICE_SOURCE'
    FROM enrollment.service_fee_refund c
    JOIN enrollment.enrollment e ON e.tenant_id=c.tenant_id AND e.id=c.enrollment_id
    WHERE NOT EXISTS (SELECT 1 FROM funds.hours_return h
      WHERE h.tenant_id=c.tenant_id AND h.service_id=c.id)
    AND NOT EXISTS (SELECT 1 FROM enrollment.service_fee_refund_reversal v
      WHERE v.tenant_id=c.tenant_id AND v.refund_id=c.id)
  UNION ALL
  SELECT a.tenant_id,a.school_id,a.id,a.amount,'REAPPLY_WITH_SNAPSHOT'
    FROM approval.request a
    WHERE a.action IN ('REFUND_HOURS','SERVICE_FEE_REFUND','ENROLLMENT_DISCOUNT')
      AND a.status IN ('PENDING','APPROVED') AND a.used_at IS NULL AND a.benefit_snapshot IS NULL
)
SELECT school_id,issue,id AS original_id,amount
FROM review JOIN scope USING (tenant_id)
WHERE issue IS NOT NULL
ORDER BY school_id,issue,id;
