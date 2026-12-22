-- 退课和项目共用原资金追溯，保留 V246 已有记录。
ALTER TABLE funds.hours_return
 DROP CONSTRAINT hours_return_tenant_id_id_fkey,
 ADD COLUMN kind text NOT NULL DEFAULT 'HOURS' CHECK(kind IN ('HOURS','SERVICE')),
 ADD COLUMN hours_id uuid GENERATED ALWAYS AS (CASE WHEN kind='HOURS' THEN id END) STORED,
 ADD COLUMN service_id uuid GENERATED ALWAYS AS (CASE WHEN kind='SERVICE' THEN id END) STORED,
 ADD FOREIGN KEY(tenant_id,hours_id) REFERENCES enrollment.hours_cancellation(tenant_id,id),
 ADD FOREIGN KEY(tenant_id,service_id) REFERENCES enrollment.service_fee_refund(tenant_id,id);

ALTER TABLE funds.hours_step
 DROP CONSTRAINT hours_step_pkey,
 DROP CONSTRAINT hours_step_tenant_id_cancellation_id_actor_id_key,
 ADD COLUMN attempt integer NOT NULL DEFAULT 1,
 ADD PRIMARY KEY(tenant_id,cancellation_id,attempt,stage),
 ADD UNIQUE(tenant_id,cancellation_id,attempt,actor_id);
CREATE TABLE funds.correction_closed(
 tenant_id uuid NOT NULL,cancellation_id uuid NOT NULL,attempt integer NOT NULL,
 outcome text NOT NULL CHECK(outcome IN ('REJECT','WITHDRAW')),actor_id uuid NOT NULL,
 reason varchar(200) NOT NULL,created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(tenant_id,cancellation_id,attempt),
 FOREIGN KEY(tenant_id,cancellation_id) REFERENCES funds.hours_return(tenant_id,id));
CREATE TABLE funds.payment_recovery(
 tenant_id uuid NOT NULL,refund_id uuid NOT NULL,receipt_id uuid NOT NULL,
 reviewer uuid NOT NULL,proof varchar(200) NOT NULL,created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(tenant_id,refund_id), UNIQUE(tenant_id,receipt_id),
 FOREIGN KEY(tenant_id,refund_id) REFERENCES funds.cash_refund(tenant_id,id),
 FOREIGN KEY(tenant_id,receipt_id) REFERENCES funds.receipt(tenant_id,id));

ALTER TABLE funds.payment_recovery ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.payment_recovery FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.payment_recovery USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.payment_recovery TO ts_app;

ALTER TABLE funds.correction_closed ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.correction_closed FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.correction_closed USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.correction_closed TO ts_app;

ALTER TABLE approval.policy ADD COLUMN discount_terms jsonb;
ALTER TABLE approval.request ADD COLUMN benefit_snapshot jsonb;
