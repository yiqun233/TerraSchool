CREATE TABLE teaching.help_ticket (
 tenant_id uuid NOT NULL, school_id uuid NOT NULL, id uuid PRIMARY KEY,
 author_id uuid NOT NULL, assignee_id uuid, message varchar(1000) NOT NULL,
 state text NOT NULL CHECK(state IN ('OPEN','ASSIGNED','RESOLVED','CLOSED')),
 version bigint NOT NULL DEFAULT 0, updated_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE(tenant_id,id)
);
CREATE INDEX help_school ON teaching.help_ticket(tenant_id,school_id,updated_at DESC);
CREATE TABLE teaching.help_event (
 tenant_id uuid NOT NULL, ticket_id uuid NOT NULL, version bigint NOT NULL,
 actor_id uuid NOT NULL, assignee_id uuid, state text NOT NULL, note varchar(1000) NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(tenant_id,ticket_id,version),
 FOREIGN KEY(tenant_id,ticket_id) REFERENCES teaching.help_ticket(tenant_id,id)
);
CREATE TABLE teaching.reschedule_sms (
 tenant_id uuid NOT NULL, school_id uuid NOT NULL, change_id uuid NOT NULL,
 teacher_id uuid NOT NULL, batch_id uuid NOT NULL, created_by uuid NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(), business_day date NOT NULL,
 state text NOT NULL DEFAULT 'BLOCKED' CHECK(state IN ('BLOCKED','EXPIRED')),
 PRIMARY KEY(tenant_id,change_id,teacher_id)
);
DO $$
DECLARE t text;
BEGIN
 FOREACH t IN ARRAY ARRAY['help_ticket','help_event','reschedule_sms'] LOOP
 EXECUTE format('ALTER TABLE teaching.%I ENABLE ROW LEVEL SECURITY',t);
 EXECUTE format('ALTER TABLE teaching.%I FORCE ROW LEVEL SECURITY',t);
 EXECUTE format('CREATE POLICY tenant_scope ON teaching.%I USING (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid) WITH CHECK (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid)',t);
 END LOOP;
END $$;
GRANT SELECT,INSERT,UPDATE ON teaching.help_ticket,teaching.reschedule_sms TO ts_app;
GRANT SELECT,INSERT ON teaching.help_event TO ts_app;
