-- 合同限额按班级、个人报名、付款来源分别核定，合同变更只追加。
CREATE TABLE enrollment.group_return_limit (
 id uuid PRIMARY KEY DEFAULT uuidv7(), tenant_id uuid NOT NULL, payment_id uuid NOT NULL,
 enrollment_id uuid NOT NULL, revision bigint NOT NULL, maximum numeric(14,2) NOT NULL CHECK(maximum>=0),
 evidence varchar(180) NOT NULL CHECK(length(trim(evidence))>0), reviewer uuid NOT NULL,
 created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, UNIQUE(tenant_id,id),
 FOREIGN KEY(tenant_id,payment_id,revision,enrollment_id) REFERENCES enrollment.group_training_allocation(tenant_id,payment_id,revision,enrollment_id)
);
CREATE TABLE enrollment.group_return (
 tenant_id uuid NOT NULL, refund_id uuid NOT NULL, payment_id uuid NOT NULL, enrollment_id uuid NOT NULL,
 limit_id uuid NOT NULL, amount numeric(14,2) NOT NULL CHECK(amount>0), state text NOT NULL CHECK(state IN ('ACTIVE','RELEASED','SETTLED')),
 created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, resolved_at timestamptz,
 PRIMARY KEY(tenant_id,refund_id),
 FOREIGN KEY(tenant_id,limit_id) REFERENCES enrollment.group_return_limit(tenant_id,id),
 FOREIGN KEY(tenant_id,refund_id) REFERENCES funds.cash_refund(tenant_id,id) DEFERRABLE INITIALLY DEFERRED
);
CREATE INDEX group_return_source ON enrollment.group_return(tenant_id,payment_id,enrollment_id,state);
ALTER TABLE enrollment.group_return_limit ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.group_return_limit FORCE ROW LEVEL SECURITY;
ALTER TABLE enrollment.group_return ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.group_return FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.group_return_limit USING (tenant_id=current_setting('app.tenant_id',true)::uuid);
CREATE POLICY tenant_scope ON enrollment.group_return USING (tenant_id=current_setting('app.tenant_id',true)::uuid);
GRANT SELECT,INSERT ON enrollment.group_return_limit TO ts_app;
GRANT SELECT,INSERT,UPDATE(state,resolved_at) ON enrollment.group_return TO ts_app;
ALTER TABLE funds.cash_refund ADD COLUMN group_payment_id uuid,
 ADD FOREIGN KEY(tenant_id,group_payment_id) REFERENCES enrollment.group_training_payment(tenant_id,id),
 ADD UNIQUE(tenant_id,approval_id,group_payment_id);
ALTER TABLE funds.reservation ADD COLUMN group_only boolean NOT NULL DEFAULT false;
