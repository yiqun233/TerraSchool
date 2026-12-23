ALTER TABLE enrollment.service_fee_item ADD COLUMN policy_version uuid,
 ADD COLUMN refund_policy varchar(24) NOT NULL DEFAULT 'LEGACY'
 CHECK(refund_policy IN ('LEGACY','STANDARD','GOODS','THIRD_PARTY','NON_REFUNDABLE','EXTERNAL'));
ALTER TABLE approval.request ADD COLUMN fee_exception boolean NOT NULL DEFAULT false;
