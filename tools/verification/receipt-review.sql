-- V254 以上。已授权的单租户只读会话执行。缺原始记录、经办冲突及历史自审不得自动补造。
WITH operators AS (
  SELECT tenant_id,school_id,resource_id, count(DISTINCT actor_id) AS people,
         min(actor_id::text)::uuid AS operator_id
  FROM audit.funds_event
  WHERE tenant_id=current_setting('app.tenant_id')::uuid AND action='RECEIPT_CONFIRMED'
  GROUP BY tenant_id,school_id,resource_id
), review AS (
  SELECT r.school_id,r.id,r.occurred_on,r.amount,
    CASE WHEN o.people IS NULL THEN 'MISSING_OPERATOR'
         WHEN o.people>1 THEN 'CONFLICTING_OPERATORS'
         WHEN v.reviewed_by=o.operator_id THEN 'SELF_REVIEW'
         WHEN v.receipt_id IS NULL THEN 'PENDING_REVIEW' END AS issue
  FROM funds.unreversed_receipt r
  LEFT JOIN operators o ON o.tenant_id=r.tenant_id AND o.school_id=r.school_id AND o.resource_id=r.id
  LEFT JOIN funds.receipt_review v ON v.tenant_id=r.tenant_id AND v.receipt_id=r.id AND v.withdrawn_at IS NULL
  WHERE r.tenant_id=current_setting('app.tenant_id')::uuid AND r.status='CONFIRMED'
)
SELECT school_id,issue,id,occurred_on,amount FROM review WHERE issue IS NOT NULL
ORDER BY school_id,occurred_on,id;
