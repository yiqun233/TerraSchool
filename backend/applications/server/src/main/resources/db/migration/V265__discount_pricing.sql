-- 不重算存量成交价。仅对新优惠记录收费归属和累计分摊。
ALTER TABLE enrollment.discount ADD COLUMN service_share numeric(14,2),
 ADD COLUMN pricing_snapshot jsonb,
 ADD CONSTRAINT discount_service_share_check CHECK(service_share IS NULL OR (service_share>=0 AND service_share<=amount));
ALTER TABLE approval.request ADD COLUMN discount_correction jsonb;
ALTER TABLE enrollment.price_correction ADD COLUMN approval_id uuid;
