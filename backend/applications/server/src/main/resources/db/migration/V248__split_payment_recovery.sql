ALTER TABLE funds.payment_recovery DROP CONSTRAINT payment_recovery_pkey,
 ADD PRIMARY KEY(tenant_id,refund_id,receipt_id);
