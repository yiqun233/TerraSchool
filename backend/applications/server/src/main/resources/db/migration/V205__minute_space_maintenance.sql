-- 学校上课时段模板维护：为模板行补充备注与最后修改人，并新增整表替换的请求号幂等记录。
ALTER TABLE teaching.school_minute_space ADD COLUMN IF NOT EXISTS note varchar(200);
ALTER TABLE teaching.school_minute_space ADD COLUMN IF NOT EXISTS updated_at timestamptz;
ALTER TABLE teaching.school_minute_space ADD COLUMN IF NOT EXISTS updated_by uuid;

-- 清空模板后行表没有记录，备注与版本只能落在请求记录上，因此请求记录保存整表快照的备注与版本号。
CREATE TABLE teaching.minute_space_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  school_id uuid NOT NULL,
  payload_hash varchar(64) NOT NULL,
  note varchar(200),
  version bigint NOT NULL CHECK(version>0),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,actor_id,request_id),
  FOREIGN KEY(tenant_id,actor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);
CREATE INDEX minute_space_request_school ON teaching.minute_space_request(tenant_id,school_id,version DESC);
ALTER TABLE teaching.minute_space_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.minute_space_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.minute_space_request
 USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.minute_space_request TO ts_app;

-- 成功审计动作：保留既有全部取值，只追加时段模板维护动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
      CHECK ((%s) OR action IN (''MINUTE_SPACES_UPDATED''))',
      previous);
END $$;
