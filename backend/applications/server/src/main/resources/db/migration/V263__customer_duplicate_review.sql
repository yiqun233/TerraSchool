-- 请求沿用原查重令牌，令牌只用于申请；决定和最终录入分开留痕。
CREATE TABLE admissions.duplicate_review(
 tenant_id uuid NOT NULL, id uuid NOT NULL, school_id uuid NOT NULL, applicant uuid NOT NULL,
 request_id uuid NOT NULL, fingerprint text NOT NULL, matches text NOT NULL,
 name text NOT NULL, phone text, masked_phone text NOT NULL, channel_id uuid, category_id uuid, campaign_id uuid,
 reason varchar(300) NOT NULL, status text NOT NULL DEFAULT 'PENDING',
 reviewer uuid, decision_note varchar(300), decided_at timestamptz, created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 customer_id uuid, finished_at timestamptz, batch_id uuid,row_no integer,owner_id uuid,
 PRIMARY KEY(tenant_id,id), UNIQUE(tenant_id,applicant,request_id), UNIQUE(tenant_id,batch_id,row_no),
 FOREIGN KEY(tenant_id,applicant) REFERENCES identity.account(tenant_id,id),
 FOREIGN KEY(tenant_id,reviewer) REFERENCES identity.account(tenant_id,id),
 FOREIGN KEY(tenant_id,batch_id) REFERENCES admissions.customer_import_batch(tenant_id,id) DEFERRABLE INITIALLY DEFERRED,
 CHECK(status IN ('PENDING','APPROVED','REJECTED','CANCELLED','CREATED')),
 CHECK((status IN ('PENDING','APPROVED'))=(phone IS NOT NULL)),
 CHECK(reviewer IS NULL OR reviewer<>applicant),
 CHECK(status NOT IN ('APPROVED','CREATED','REJECTED') OR (reviewer IS NOT NULL AND decided_at IS NOT NULL AND decision_note IS NOT NULL)),
 CHECK((status='CREATED')=(customer_id IS NOT NULL))
);
CREATE INDEX duplicate_review_school ON admissions.duplicate_review(tenant_id,school_id,status,created_at);
ALTER TABLE admissions.duplicate_review ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.duplicate_review FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.duplicate_review USING (tenant_id=current_setting('app.tenant_id',true)::uuid);
GRANT SELECT,INSERT,UPDATE(status,reviewer,decision_note,decided_at,customer_id,finished_at,phone,batch_id,row_no,owner_id) ON admissions.duplicate_review TO ts_app;
