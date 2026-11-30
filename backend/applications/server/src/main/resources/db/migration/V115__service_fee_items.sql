-- 产品价格可配置费用明细，报名时复制成独立可退款账项。
ALTER TABLE product.price_version ADD COLUMN service_fee_plan jsonb;
ALTER TABLE product.price_version ADD CHECK (service_fee_plan IS NULL OR jsonb_typeof(service_fee_plan)='array');
ALTER TABLE organization.unit ADD COLUMN block_consumed_service_fee_refund boolean NOT NULL DEFAULT false;
ALTER TABLE organization.unit ADD CHECK (kind='SCHOOL' OR NOT block_consumed_service_fee_refund);
GRANT UPDATE(block_consumed_service_fee_refund) ON organization.unit TO ts_app;

CREATE TABLE enrollment.service_fee_item (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  name varchar(80) NOT NULL,
  amount numeric(14,2) NOT NULL CHECK (amount>0),
  UNIQUE (tenant_id,enrollment_id,id),
  FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
CREATE INDEX service_fee_item_enrollment ON enrollment.service_fee_item(tenant_id,enrollment_id);
ALTER TABLE enrollment.service_fee_refund ADD COLUMN item_id uuid;
ALTER TABLE enrollment.service_fee_refund ADD FOREIGN KEY (tenant_id,enrollment_id,item_id)
  REFERENCES enrollment.service_fee_item(tenant_id,enrollment_id,id);

-- V114 之前只存报名级总额，保留为一项并将原退费关联到它。
ALTER TABLE enrollment.enrollment NO FORCE ROW LEVEL SECURITY;
ALTER TABLE enrollment.service_fee_refund NO FORCE ROW LEVEL SECURITY;
INSERT INTO enrollment.service_fee_item(id,tenant_id,enrollment_id,name,amount)
SELECT id,tenant_id,id,'原报名服务费',service_fee FROM enrollment.enrollment WHERE service_fee>0;
UPDATE enrollment.service_fee_refund r SET item_id=r.enrollment_id
WHERE EXISTS (SELECT 1 FROM enrollment.service_fee_item i WHERE i.id=r.enrollment_id AND i.tenant_id=r.tenant_id);
ALTER TABLE enrollment.enrollment FORCE ROW LEVEL SECURITY;
ALTER TABLE enrollment.service_fee_refund FORCE ROW LEVEL SECURITY;
ALTER TABLE enrollment.service_fee_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.service_fee_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.service_fee_item
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON enrollment.service_fee_item TO ts_app;
