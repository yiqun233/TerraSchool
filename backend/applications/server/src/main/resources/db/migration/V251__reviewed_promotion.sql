-- 既有活动没有独立复核凭证，保留其历史，发券和新核销前须复核。
ALTER TABLE enrollment.promotion_campaign
 ADD COLUMN edited_by uuid, ADD COLUMN reviewed_by uuid,
 ADD COLUMN predecessor uuid, ADD COLUMN predecessor_version integer,
 ADD COLUMN issue_limit integer CHECK(issue_limit BETWEEN 0 AND 100000),
 ADD CONSTRAINT promotion_prior FOREIGN KEY(tenant_id,predecessor) REFERENCES enrollment.promotion_campaign(tenant_id,id),
 ADD CHECK(predecessor IS DISTINCT FROM id),
 ADD CHECK(reviewed_by IS NULL OR reviewed_by<>coalesce(edited_by,created_by));
CREATE TABLE enrollment.promotion_review (
 tenant_id uuid NOT NULL,campaign_id uuid NOT NULL,version integer NOT NULL,
 reviewer uuid NOT NULL,terms jsonb NOT NULL, reviewed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(tenant_id,campaign_id,version),
 FOREIGN KEY(tenant_id,campaign_id) REFERENCES enrollment.promotion_campaign(tenant_id,id)
);
ALTER TABLE enrollment.promotion_review ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.promotion_review FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.promotion_review USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON enrollment.promotion_review TO ts_app;
ALTER TABLE enrollment.promotion_redemption ADD COLUMN campaign_version integer, ADD COLUMN authorization_id uuid;
