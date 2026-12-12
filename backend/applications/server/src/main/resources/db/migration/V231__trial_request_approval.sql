-- 第七批流 B（L09-01 试听申请审批）：
-- 1) 试听申请单：客户/课程/期望时间/备注，状态镜像审批结果，转换后回填预约；
-- 2) 审批单支持“无报名”的试听申请：trial_request_id 二选一、金额可空、动作 TRIAL_REQUEST；
-- 3) 试听审计扩展申请动作，并记录关联的试听申请。
-- 同一客户同一课程只保留一张待审批申请（未指定课程视为同一档）；一张试听申请最多关联一张审批单。

CREATE TABLE admissions.trial_request (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  trial_course_id uuid,
  preferred_date date NOT NULL,
  preferred_time_note varchar(100),
  note varchar(200),
  status varchar(16) NOT NULL DEFAULT 'PENDING'
    CHECK(status IN ('PENDING','APPROVED','REJECTED','CANCELED')),
  approval_id uuid,
  booking_id uuid,
  requested_by uuid NOT NULL,
  convert_request_id uuid,
  convert_fingerprint varchar(64) CHECK(length(convert_fingerprint)=64),
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT current_timestamp,
  updated_at timestamptz NOT NULL DEFAULT current_timestamp,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK(length(fingerprint)=64),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,approval_id),
  UNIQUE(tenant_id,requested_by,request_id),
  CHECK(status IN ('PENDING','CANCELED') OR approval_id IS NOT NULL),
  CHECK(booking_id IS NULL OR status='APPROVED'),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY(tenant_id,customer_id) REFERENCES admissions.customer(tenant_id,id),
  FOREIGN KEY(tenant_id,trial_course_id) REFERENCES admissions.trial_course(tenant_id,id),
  FOREIGN KEY(tenant_id,approval_id) REFERENCES approval.request(tenant_id,id),
  FOREIGN KEY(tenant_id,booking_id) REFERENCES admissions.trial_booking(tenant_id,id),
  FOREIGN KEY(tenant_id,requested_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE admissions.trial_request IS '试听申请表：先建申请并联审批单，审批通过后才能转预约。';
COMMENT ON COLUMN admissions.trial_request.status IS '申请状态镜像审批结果；撤回/失效记为 CANCELED。';
COMMENT ON COLUMN admissions.trial_request.approval_id IS '关联审批单；申请创建后同事务回填。';
COMMENT ON COLUMN admissions.trial_request.booking_id IS '转预约后的试听预约；审批通过且转化成功才非空。';
COMMENT ON COLUMN admissions.trial_request.convert_request_id IS '转预约请求号，用于同一请求重放。';
COMMENT ON COLUMN admissions.trial_request.convert_fingerprint IS '转预约请求指纹，防止同请求号换参数。';

CREATE UNIQUE INDEX trial_request_pending
  ON admissions.trial_request(
    tenant_id,school_id,customer_id,
    coalesce(trial_course_id,'00000000-0000-0000-0000-000000000000'::uuid))
  WHERE status='PENDING';
CREATE INDEX trial_request_school
  ON admissions.trial_request(tenant_id,school_id,status,created_at DESC,id);
CREATE INDEX trial_request_history
  ON admissions.trial_request(tenant_id,customer_id,created_at DESC);

ALTER TABLE admissions.trial_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.trial_request FORCE ROW LEVEL SECURITY;
CREATE POLICY trial_request_tenant_scope ON admissions.trial_request
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON admissions.trial_request TO ts_app;

-- ------------------------------------------------------------------
-- 二、审批单关联试听申请
-- ------------------------------------------------------------------
-- 试听申请没有报名单，审批金额也天然为空；其余审批动作仍要求正金额。
ALTER TABLE approval.request ALTER COLUMN enrollment_id DROP NOT NULL;
ALTER TABLE approval.request ALTER COLUMN amount DROP NOT NULL;
ALTER TABLE approval.request ADD COLUMN trial_request_id uuid;
COMMENT ON COLUMN approval.request.trial_request_id IS '试听申请审批关联；与 enrollment_id 二选一。';
ALTER TABLE approval.request DROP CONSTRAINT request_action_check;
ALTER TABLE approval.request ADD CONSTRAINT request_action_check CHECK(action IN (
  'REFUND_HOURS','CASH_REFUND','ENROLLMENT_DISCOUNT','SERVICE_FEE_REFUND','SERVICE_FEE_REVERSAL',
  'ENROLLMENT_TRANSFER','ENROLLMENT_WITHDRAWAL','ENROLLMENT_DEFER','ENROLLMENT_REDUCTION',
  'SERVICE_FEE_REDUCTION','PROMOTION_REDEMPTION','TRIAL_REQUEST'
));
ALTER TABLE approval.policy DROP CONSTRAINT policy_action_check;
ALTER TABLE approval.policy ADD CONSTRAINT policy_action_check CHECK(action IN (
  'REFUND_HOURS','CASH_REFUND','ENROLLMENT_DISCOUNT','SERVICE_FEE_REFUND','SERVICE_FEE_REVERSAL',
  'ENROLLMENT_TRANSFER','ENROLLMENT_WITHDRAWAL','ENROLLMENT_DEFER','ENROLLMENT_REDUCTION',
  'SERVICE_FEE_REDUCTION','PROMOTION_REDEMPTION','TRIAL_REQUEST'
));
ALTER TABLE approval.request DROP CONSTRAINT request_amount_action_check;
ALTER TABLE approval.request ADD CONSTRAINT request_amount_action_check CHECK(
  (action='TRIAL_REQUEST' AND amount IS NULL)
  OR (action<>'TRIAL_REQUEST'
      AND (amount > 0
           OR action IN ('ENROLLMENT_TRANSFER','ENROLLMENT_WITHDRAWAL','ENROLLMENT_DEFER')))
);
ALTER TABLE approval.request ADD CONSTRAINT request_subject_check CHECK(
  (enrollment_id IS NULL) <> (trial_request_id IS NULL)
);
CREATE INDEX approval_request_trial_lookup
  ON approval.request(tenant_id,trial_request_id)
  WHERE trial_request_id IS NOT NULL;
CREATE UNIQUE INDEX approval_request_trial
  ON approval.request(tenant_id,trial_request_id)
  WHERE status='PENDING';

-- ------------------------------------------------------------------
-- 三、试听审计：申请动作与关联申请
-- ------------------------------------------------------------------
ALTER TABLE audit.trial_event ALTER COLUMN action TYPE varchar(32);
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='trial_event_action_check' AND conrelid='audit.trial_event'::regclass;
  ALTER TABLE audit.trial_event DROP CONSTRAINT trial_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.trial_event ADD CONSTRAINT trial_event_action_check CHECK ((%s) OR action IN ('
    '''TRIAL_REQUEST_CREATED'',''TRIAL_REQUEST_APPROVED'',''TRIAL_REQUEST_REJECTED'','
    '''TRIAL_REQUEST_CANCELED'',''TRIAL_REQUEST_EXPIRED'',''TRIAL_REQUEST_CONVERTED''))',
    previous);
END $$;
ALTER TABLE audit.trial_event ADD COLUMN trial_request_id uuid;
COMMENT ON COLUMN audit.trial_event.trial_request_id IS '试听申请相关动作关联的申请；预约动作保持为空。';
CREATE INDEX trial_event_request
  ON audit.trial_event(tenant_id,trial_request_id,happened_at DESC)
  WHERE trial_request_id IS NOT NULL;
