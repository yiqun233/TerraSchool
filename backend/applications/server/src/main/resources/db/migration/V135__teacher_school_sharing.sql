-- A09-02：跨校共用稳定教师身份；学校归属不变，目标校课程资格另存。
ALTER TABLE organization.teacher
  ADD CONSTRAINT teacher_tenant_school_id_unique UNIQUE (tenant_id, school_id, id);
ALTER TABLE product.curriculum
  ADD CONSTRAINT curriculum_tenant_school_id_unique UNIQUE (tenant_id, school_id, id);

CREATE TABLE organization.teacher_school_share (
  tenant_id uuid NOT NULL,
  owner_school_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  target_school_id uuid NOT NULL,
  target_school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (target_school_kind='SCHOOL'),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version bigint NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, teacher_id, target_school_id),
  CHECK (owner_school_id <> target_school_id),
  FOREIGN KEY (tenant_id, owner_school_id, teacher_id)
    REFERENCES organization.teacher(tenant_id, school_id, id),
  FOREIGN KEY (tenant_id, target_school_id, target_school_kind)
    REFERENCES organization.unit(tenant_id, id, kind),
  FOREIGN KEY (tenant_id, created_by) REFERENCES identity.account(tenant_id, id)
);
CREATE INDEX teacher_school_share_target
  ON organization.teacher_school_share(tenant_id, target_school_id, teacher_id);

CREATE TABLE organization.teacher_school_curriculum (
  tenant_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  target_school_id uuid NOT NULL,
  curriculum_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, teacher_id, target_school_id, curriculum_id),
  FOREIGN KEY (tenant_id, teacher_id, target_school_id)
    REFERENCES organization.teacher_school_share(tenant_id, teacher_id, target_school_id) ON DELETE CASCADE,
  FOREIGN KEY (tenant_id, target_school_id, curriculum_id)
    REFERENCES product.curriculum(tenant_id, school_id, id)
);

CREATE TABLE organization.teacher_share_change_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  owner_school_id uuid NOT NULL,
  target_school_id uuid NOT NULL,
  operation varchar(8) NOT NULL CHECK (operation IN ('SHARE','REVOKE')),
  fingerprint varchar(64) NOT NULL,
  result_json jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id),
  FOREIGN KEY (tenant_id, owner_school_id, teacher_id)
    REFERENCES organization.teacher(tenant_id, school_id, id),
  FOREIGN KEY (tenant_id, owner_school_id) REFERENCES organization.unit(tenant_id, id),
  FOREIGN KEY (tenant_id, target_school_id) REFERENCES organization.unit(tenant_id, id)
);

DO $$
DECLARE tab text;
BEGIN
  FOREACH tab IN ARRAY ARRAY['teacher_school_share','teacher_school_curriculum','teacher_share_change_request'] LOOP
    EXECUTE format('ALTER TABLE organization.%I ENABLE ROW LEVEL SECURITY', tab);
    EXECUTE format('ALTER TABLE organization.%I FORCE ROW LEVEL SECURITY', tab);
    EXECUTE format('CREATE POLICY tenant_scope ON organization.%I USING (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid) WITH CHECK (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)', tab);
  END LOOP;
END $$;
GRANT SELECT, INSERT, UPDATE, DELETE ON organization.teacher_school_share TO ts_app;
GRANT SELECT, INSERT, DELETE ON organization.teacher_school_curriculum TO ts_app;
GRANT SELECT, INSERT ON organization.teacher_share_change_request TO ts_app;

DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='operation_failure_action_check' AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format(
    'ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check CHECK ((%s) OR action = ''ORGANIZATION_TEACHER_SHARE'')',
    previous);
END $$;
