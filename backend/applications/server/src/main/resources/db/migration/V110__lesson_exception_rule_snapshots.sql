CREATE TABLE teaching.lesson_exception_rule (
    tenant_id uuid NOT NULL,
    school_id uuid NOT NULL,
    id uuid PRIMARY KEY,
    class_kind varchar(16) NOT NULL CHECK (class_kind IN ('GROUP','ONE_ON_ONE')),
    revision bigint NOT NULL CHECK (revision > 0),
    notice_minutes integer NOT NULL CHECK (notice_minutes >= 0),
    published_by uuid NOT NULL,
    published_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (tenant_id,id),
    UNIQUE (tenant_id,school_id,class_kind,revision),
    FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);

CREATE TABLE teaching.lesson_exception_rule_outcome (
    tenant_id uuid NOT NULL,
    rule_id uuid NOT NULL,
    event_kind varchar(20) NOT NULL CHECK (event_kind IN
        ('LEARNER_TIMELY','LEARNER_LATE','SCHOOL_CANCEL','TEACHER_CANCEL','ABSENT','LEAVE')),
    charge_percent integer NOT NULL CHECK (charge_percent BETWEEN 0 AND 100),
    makeup_allowed boolean NOT NULL,
    PRIMARY KEY (rule_id,event_kind),
    FOREIGN KEY (tenant_id,rule_id) REFERENCES teaching.lesson_exception_rule(tenant_id,id)
);

ALTER TABLE teaching.lesson ADD COLUMN exception_rule_id uuid;
ALTER TABLE teaching.lesson ADD FOREIGN KEY (tenant_id,exception_rule_id)
    REFERENCES teaching.lesson_exception_rule(tenant_id,id);
ALTER TABLE teaching.lesson DROP CONSTRAINT lesson_status_check;
ALTER TABLE teaching.lesson ADD CONSTRAINT lesson_status_check
    CHECK (status IN ('DRAFT','PUBLISHED','CONFIRMED','CLOSED','CANCELLED'));

COMMENT ON COLUMN teaching.lesson.exception_rule_id IS
    '首次发布绑定的不可变规则。空值表示沿用旧有口径，后续校规不追溯。';

CREATE TABLE teaching.lesson_cancellation (
    tenant_id uuid NOT NULL,
    lesson_id uuid PRIMARY KEY,
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    cause varchar(16) NOT NULL CHECK (cause IN ('LEARNER','SCHOOL','TEACHER')),
    reason varchar(200) NOT NULL CHECK (length(trim(reason))>0),
    preview_token varchar(64) NOT NULL,
    cancelled_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (tenant_id,actor_id,request_id),
    FOREIGN KEY (tenant_id,lesson_id) REFERENCES teaching.lesson(tenant_id,id)
);

CREATE TABLE teaching.lesson_exception_impact (
    tenant_id uuid NOT NULL,
    lesson_id uuid NOT NULL,
    enrollment_id uuid NOT NULL,
    event_kind varchar(20) NOT NULL CHECK (event_kind IN
        ('LEARNER_TIMELY','LEARNER_LATE','SCHOOL_CANCEL','TEACHER_CANCEL','ABSENT','LEAVE')),
    charge_hours numeric(10,2) NOT NULL CHECK (charge_hours>=0),
    makeup_allowed boolean NOT NULL,
    PRIMARY KEY (lesson_id,enrollment_id),
    FOREIGN KEY (tenant_id,lesson_id) REFERENCES teaching.lesson(tenant_id,id),
    FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);

-- 冲突计算只读取仍占时段的课次，原课次和取消事实仍可正常查询。
CREATE VIEW teaching.occupied_lesson WITH (security_invoker=true) AS
    SELECT * FROM teaching.lesson WHERE status<>'CANCELLED';
GRANT SELECT ON teaching.occupied_lesson TO ts_app;

DO $$
DECLARE target text;
DECLARE allowed text;
BEGIN
    FOREACH target IN ARRAY ARRAY['lesson_exception_rule','lesson_exception_rule_outcome',
        'lesson_cancellation','lesson_exception_impact'] LOOP
        EXECUTE format('ALTER TABLE teaching.%I ENABLE ROW LEVEL SECURITY', target);
        EXECUTE format('ALTER TABLE teaching.%I FORCE ROW LEVEL SECURITY', target);
        EXECUTE format('CREATE POLICY tenant_scope ON teaching.%I
            USING (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)
            WITH CHECK (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)', target);
        EXECUTE format('GRANT SELECT, INSERT ON teaching.%I TO ts_app', target);
    END LOOP;
    SELECT pg_get_expr(conbin,conrelid) INTO STRICT allowed FROM pg_constraint
        WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
    ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
    EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
        CHECK ((%s) OR action IN (''LESSON_EXCEPTION_RULE_PUBLISHED'',''LESSON_CANCELLED''))',allowed);
END $$;
