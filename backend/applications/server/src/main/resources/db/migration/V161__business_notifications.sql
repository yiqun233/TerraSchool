ALTER TABLE teaching.notification
  ADD COLUMN recipient_account_id uuid,
  ADD COLUMN event_key varchar(200),
  ADD COLUMN business_url varchar(500),
  ADD COLUMN template_version integer,
  ADD COLUMN todo_key varchar(200),
  ADD COLUMN todo_status varchar(16) CHECK(todo_status IS NULL OR todo_status IN ('OPEN','CLOSED')),
  ADD CONSTRAINT notification_recipient_fk
    FOREIGN KEY(tenant_id,recipient_account_id) REFERENCES identity.account(tenant_id,id);

CREATE UNIQUE INDEX notification_event_recipient_once
  ON teaching.notification(tenant_id,event_key,recipient_account_id)
  WHERE event_key IS NOT NULL AND recipient_account_id IS NOT NULL;
CREATE INDEX notification_inbox_order
  ON teaching.notification(tenant_id,recipient_account_id,created_at DESC,id);
CREATE INDEX notification_todo
  ON teaching.notification(tenant_id,todo_key,todo_status)
  WHERE todo_key IS NOT NULL;

CREATE TABLE teaching.notification_template (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  kind varchar(40) NOT NULL,
  title_template varchar(120) NOT NULL,
  body_template varchar(500) NOT NULL,
  version integer NOT NULL DEFAULT 1 CHECK(version > 0),
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,school_id,kind),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY(tenant_id,updated_by) REFERENCES identity.account(tenant_id,id),
  CHECK(length(trim(title_template)) > 0),
  CHECK(length(trim(body_template)) > 0)
);

CREATE TABLE teaching.notification_recipient_rule (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  kind varchar(40) NOT NULL,
  target_role_id uuid,
  target_account_id uuid,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE NULLS NOT DISTINCT(tenant_id,school_id,kind,target_role_id,target_account_id),
  CHECK ((target_role_id IS NULL) <> (target_account_id IS NULL)),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY(tenant_id,target_role_id) REFERENCES identity.permission_role(tenant_id,id),
  FOREIGN KEY(tenant_id,target_account_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,created_by) REFERENCES identity.account(tenant_id,id)
);

CREATE INDEX notification_rule_school_kind
  ON teaching.notification_recipient_rule(tenant_id,school_id,kind);

CREATE TABLE audit.business_notification_event (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  school_id uuid NOT NULL,
  event_key varchar(200) NOT NULL,
  kind varchar(40) NOT NULL,
  ref_type varchar(20),
  ref_id uuid,
  trace_id uuid,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,event_key),
  FOREIGN KEY(tenant_id,actor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);

ALTER TABLE audit.business_notification_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.business_notification_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON audit.business_notification_event
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE teaching.notification_template ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.notification_template FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.notification_template
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

ALTER TABLE teaching.notification_recipient_rule ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.notification_recipient_rule FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.notification_recipient_rule
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE ON teaching.notification TO ts_app;
GRANT SELECT,INSERT,UPDATE,DELETE ON teaching.notification_template TO ts_app;
GRANT SELECT,INSERT,DELETE ON teaching.notification_recipient_rule TO ts_app;
GRANT SELECT,INSERT ON audit.business_notification_event TO ts_app;
