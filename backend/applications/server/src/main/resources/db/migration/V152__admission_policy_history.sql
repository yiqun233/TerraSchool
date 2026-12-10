CREATE TABLE enrollment.admission_policy_history (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  scope_kind varchar(12) NOT NULL CHECK (scope_kind IN ('TENANT','SCHOOL')),
  scope_id uuid NOT NULL,
  version bigint NOT NULL CHECK (version > 0),
  action varchar(24) NOT NULL,
  snapshot jsonb NOT NULL CHECK (jsonb_typeof(snapshot) = 'object'),
  restored_from uuid REFERENCES enrollment.admission_policy_history(id),
  actor_id uuid,
  occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id, scope_kind, scope_id, version),
  FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id),
  CHECK ((scope_kind = 'TENANT' AND scope_id = tenant_id)
      OR (scope_kind = 'SCHOOL' AND scope_id <> tenant_id))
);

CREATE INDEX admission_policy_history_scope
  ON enrollment.admission_policy_history(tenant_id, scope_kind, scope_id, version DESC);

ALTER TABLE enrollment.admission_policy_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.admission_policy_history FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.admission_policy_history
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON enrollment.admission_policy_history TO ts_app;

-- 升级前的学校收费规则作为可恢复基线，保留原有覆盖值和门槛。
INSERT INTO enrollment.admission_policy_history
  (id, tenant_id, scope_kind, scope_id, version, action, snapshot, actor_id)
SELECT uuidv7(), p.tenant_id, 'SCHOOL', p.school_id, p.version, 'MIGRATION_BASELINE',
       jsonb_build_object(
         'depositBeforeSign', p.deposit_before_sign,
         'tuitionRequiresSigned', p.tuition_requires_signed,
         'receiptRequiresReview', p.receipt_requires_review,
         'inheritTenantDefault', p.inherit_tenant_default,
         'blockConsumedServiceFeeRefund', u.block_consumed_service_fee_refund,
         'serviceFeeOverride', u.block_consumed_service_fee_refund_override,
         'gates', coalesce((
           SELECT jsonb_agg(jsonb_build_object(
             'classKind', g.class_kind,
             'checkpoint', g.checkpoint,
             'mode', g.mode,
             'minimum', CASE WHEN g.minimum IS NULL THEN NULL ELSE g.minimum::text END
           ) ORDER BY g.class_kind, g.checkpoint)
           FROM enrollment.payment_gate g
           WHERE g.tenant_id = p.tenant_id AND g.school_id = p.school_id
         ), '[]'::jsonb)),
       NULL
  FROM enrollment.admission_policy p
  JOIN organization.unit u ON u.tenant_id = p.tenant_id AND u.id = p.school_id;
