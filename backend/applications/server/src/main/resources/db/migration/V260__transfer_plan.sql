-- 转出沿用已扣减课时口径，禁止作为普通退课冲正。
ALTER TABLE enrollment.hours_cancellation ADD COLUMN transfer_out boolean NOT NULL DEFAULT false;
ALTER TABLE enrollment.hours_cancellation DROP CONSTRAINT hours_cancellation_check,
 ADD CONSTRAINT hours_cancellation_sign CHECK (
  (reversal_of IS NULL AND hours>0 AND (amount>0 OR (transfer_out AND amount=0)))
  OR (NOT transfer_out AND reversal_of IS NOT NULL AND hours<0 AND amount<0));
CREATE TABLE teaching.transfer_plan (
 tenant_id uuid NOT NULL, id uuid NOT NULL, school_id uuid NOT NULL, target_school uuid NOT NULL,
 enrollment_id uuid NOT NULL, target_id uuid, from_class uuid NOT NULL, to_class uuid NOT NULL,
 special_id uuid, debt_terms text, settlement numeric(14,2) NOT NULL CHECK(settlement>=0), price_id uuid, approval_id uuid, target_approval uuid, effective_on date NOT NULL,
 strategy text NOT NULL CHECK(strategy IN ('MOVE','PACKAGE','HOURS','VALUE','GIFT')),
 out_hours numeric(10,2) NOT NULL, in_hours numeric(10,2) NOT NULL,
 credit numeric(14,2) NOT NULL, delta numeric(14,2) NOT NULL,
 debt numeric(14,2) NOT NULL, paid_credit numeric(14,2) NOT NULL,
 releasable numeric(14,2) NOT NULL, internal_amount numeric(14,2) NOT NULL,
 independent boolean NOT NULL, terms text NOT NULL, reason text NOT NULL,
 snapshot text NOT NULL, applicant uuid NOT NULL, reviewer uuid, reviewed_at timestamptz,
 state text NOT NULL CHECK(state IN ('REVIEW','READY','REJECTED','POSTED','SETTLED')),
 transfer_id uuid, settled_by uuid, settled_at timestamptz, reference text,
 created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(tenant_id,id), UNIQUE(tenant_id,transfer_id),
 CHECK(reviewer IS NULL OR reviewer<>applicant),
 FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
 FOREIGN KEY(tenant_id,target_id) REFERENCES enrollment.enrollment(tenant_id,id),
 FOREIGN KEY(tenant_id,transfer_id) REFERENCES teaching.class_transfer(tenant_id,id)
);
CREATE UNIQUE INDEX transfer_target_once ON teaching.transfer_plan(tenant_id,target_id) WHERE transfer_id IS NOT NULL;
ALTER TABLE teaching.transfer_plan ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.transfer_plan FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.transfer_plan USING (tenant_id=current_setting('app.tenant_id',true)::uuid);
GRANT SELECT,INSERT,UPDATE(state,reviewer,reviewed_at,transfer_id,settled_by,settled_at,reference) ON teaching.transfer_plan TO ts_app;
