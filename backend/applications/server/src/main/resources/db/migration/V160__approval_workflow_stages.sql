ALTER TABLE approval.request
  ADD COLUMN current_stage integer NOT NULL DEFAULT 1 CHECK(current_stage > 0),
  ADD COLUMN stage_count integer NOT NULL DEFAULT 1 CHECK(stage_count > 0 AND current_stage <= stage_count),
  ADD COLUMN policy_id uuid,
  ADD COLUMN policy_version bigint CHECK(policy_version IS NULL OR policy_version >= 0),
  ADD CONSTRAINT approval_request_policy_fk
    FOREIGN KEY(tenant_id,policy_id) REFERENCES approval.policy(tenant_id,id),
  ADD CONSTRAINT approval_request_policy_version_pair
    CHECK ((policy_id IS NULL) = (policy_version IS NULL));

CREATE TABLE approval.policy_stage (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  policy_id uuid NOT NULL,
  stage_number integer NOT NULL CHECK(stage_number > 0),
  target_role_id uuid,
  target_account_id uuid,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,policy_id,stage_number),
  CHECK(target_role_id IS NULL OR target_account_id IS NULL),
  FOREIGN KEY(tenant_id,policy_id) REFERENCES approval.policy(tenant_id,id) ON DELETE CASCADE,
  FOREIGN KEY(tenant_id,target_role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY(tenant_id,target_account_id) REFERENCES identity.account(tenant_id,id)
);

CREATE TABLE approval.request_stage (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  request_id uuid NOT NULL,
  stage_number integer NOT NULL CHECK(stage_number > 0),
  target_role_id uuid,
  target_account_id uuid,
  status varchar(16) NOT NULL DEFAULT 'PENDING'
    CHECK(status IN ('PENDING','APPROVED','REJECTED','WITHDRAWN','EXPIRED','SKIPPED')),
  decided_by uuid,
  decision_note varchar(200),
  decided_at timestamptz,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id,stage_number),
  CHECK(target_role_id IS NULL OR target_account_id IS NULL),
  FOREIGN KEY(tenant_id,request_id) REFERENCES approval.request(tenant_id,id) ON DELETE CASCADE,
  FOREIGN KEY(tenant_id,target_role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY(tenant_id,target_account_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,decided_by) REFERENCES identity.account(tenant_id,id)
);

CREATE TABLE approval.request_stage_handoff (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  request_id uuid NOT NULL,
  stage_number integer NOT NULL CHECK(stage_number > 0),
  previous_role_id uuid,
  previous_account_id uuid,
  next_role_id uuid,
  next_account_id uuid,
  actor_id uuid NOT NULL,
  reason varchar(200) NOT NULL CHECK(length(trim(reason)) > 0),
  happened_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CHECK(previous_role_id IS NULL OR previous_account_id IS NULL),
  CHECK(next_role_id IS NULL OR next_account_id IS NULL),
  FOREIGN KEY(tenant_id,request_id) REFERENCES approval.request(tenant_id,id) ON DELETE CASCADE,
  FOREIGN KEY(tenant_id,previous_role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY(tenant_id,previous_account_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,next_role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY(tenant_id,next_account_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,actor_id) REFERENCES identity.account(tenant_id,id)
);

INSERT INTO approval.request_stage(tenant_id,request_id,stage_number,status,decided_by,decision_note,decided_at)
SELECT tenant_id,id,1,status,
  decided_by,decision_note,decided_at
FROM approval.request;

CREATE INDEX approval_policy_stage_order ON approval.policy_stage(tenant_id,policy_id,stage_number);
CREATE INDEX approval_request_stage_order ON approval.request_stage(tenant_id,request_id,stage_number);
CREATE INDEX approval_request_stage_role ON approval.request_stage(tenant_id,target_role_id,status,request_id);
CREATE INDEX approval_request_stage_account ON approval.request_stage(tenant_id,target_account_id,status,request_id);
CREATE INDEX approval_request_stage_handoff ON approval.request_stage_handoff(tenant_id,request_id,stage_number,happened_at);

ALTER TABLE approval.policy_stage ENABLE ROW LEVEL SECURITY;
ALTER TABLE approval.policy_stage FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON approval.policy_stage
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE approval.request_stage ENABLE ROW LEVEL SECURITY;
ALTER TABLE approval.request_stage FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON approval.request_stage
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE approval.request_stage_handoff ENABLE ROW LEVEL SECURITY;
ALTER TABLE approval.request_stage_handoff FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON approval.request_stage_handoff
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE audit.approval_event DROP CONSTRAINT approval_event_action_check;
ALTER TABLE audit.approval_event ADD CHECK(action IN (
  'POLICY_UPDATED','REQUESTED','APPROVED','REJECTED','CONSUMED','WITHDRAWN','EXPIRED',
  'APPROVER_REASSIGNED'
));

GRANT SELECT,INSERT,DELETE ON approval.policy_stage TO ts_app;
GRANT SELECT,INSERT,UPDATE ON approval.request_stage TO ts_app;
GRANT SELECT,INSERT ON approval.request_stage_handoff TO ts_app;
