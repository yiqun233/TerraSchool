-- 老单即使重算过也仅余一版，统一从 0 记录，不推断已被删除的旧明细。
ALTER TABLE enrollment.group_training_payment
 ADD COLUMN revision bigint NOT NULL DEFAULT 0,
 ADD COLUMN contracting_party varchar(120), ADD COLUMN cost_bearer varchar(120);
ALTER TABLE teaching.class_transfer DROP CONSTRAINT class_transfer_check,
 ADD COLUMN group_replacement boolean NOT NULL DEFAULT false,
 ADD CHECK((from_class_id=to_class_id)=group_replacement);
ALTER TABLE teaching.transfer_plan DROP CONSTRAINT transfer_plan_strategy_check,
 ADD CHECK(strategy IN ('MOVE','PACKAGE','HOURS','VALUE','GIFT','REPLACE'));
ALTER TABLE enrollment.group_training_allocation
 DROP CONSTRAINT group_training_allocation_member_unique,
 DROP CONSTRAINT group_training_allocation_method_check,
 ADD COLUMN revision bigint NOT NULL DEFAULT 0,
 ADD COLUMN locked_amount numeric(14,2) NOT NULL DEFAULT 0,
 ADD COLUMN consumed_base numeric(12,2) NOT NULL DEFAULT 0,
 ADD COLUMN remaining_base numeric(12,2),
 ADD COLUMN operator_id uuid,
 ADD UNIQUE(tenant_id,payment_id,revision,enrollment_id),
 ADD CHECK(method IN ('HEADCOUNT','HOURS','AGREED','CONTRACT'));
REVOKE UPDATE,DELETE ON enrollment.group_training_allocation FROM ts_app;
