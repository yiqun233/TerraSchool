-- 关课时保留计价依据，零扣课也有可追溯依据。
CREATE TABLE teaching.lesson_settlement_basis (
    tenant_id uuid NOT NULL,
    lesson_id uuid NOT NULL,
    enrollment_id uuid NOT NULL,
    settlement_mode smallint NOT NULL CHECK (settlement_mode BETWEEN 1 AND 5),
    price_snapshot numeric(14,2) NOT NULL CHECK (price_snapshot>=0),
    hours_snapshot numeric(10,2) NOT NULL CHECK (hours_snapshot>0),
    curriculum_id uuid,
    PRIMARY KEY (lesson_id,enrollment_id),
    FOREIGN KEY (tenant_id,lesson_id) REFERENCES teaching.lesson(tenant_id,id),
    FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);

CREATE TABLE teaching.lesson_correction (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    lesson_id uuid NOT NULL,
    enrollment_id uuid NOT NULL,
    requested_by uuid NOT NULL,
    request_id uuid NOT NULL,
    request_reason varchar(200) NOT NULL CHECK (length(trim(request_reason))>0),
    preview_token varchar(64) NOT NULL,
    status varchar(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPLIED','REJECTED')),
    before_status varchar(16) NOT NULL CHECK (before_status IN ('PRESENT','PARTIAL','ABSENT','LEAVE','CANCELLED')),
    after_status varchar(16) NOT NULL CHECK (after_status IN ('PRESENT','PARTIAL','ABSENT','LEAVE','CANCELLED')),
    before_minutes integer CHECK (before_minutes>0),
    after_minutes integer CHECK (after_minutes>0),
    before_hours numeric(10,2) NOT NULL CHECK (before_hours>=0),
    after_hours numeric(10,2) NOT NULL CHECK (after_hours>=0),
    before_amount numeric(14,2) NOT NULL CHECK (before_amount>=0),
    after_amount numeric(14,2) NOT NULL CHECK (after_amount>=0),
    before_makeup boolean NOT NULL,
    after_makeup boolean NOT NULL,
    rule_revision bigint NOT NULL CHECK (rule_revision>=0),
    pricing_source varchar(20) NOT NULL CHECK (pricing_source IN ('AT_CLOSE','ORIGINAL_CHARGE','CURRENT_ENROLLMENT')),
    submitted_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reviewed_by uuid,
    review_reason varchar(200),
    reviewed_at timestamptz,
    CHECK ((reviewed_by IS NULL AND review_reason IS NULL AND reviewed_at IS NULL AND status='PENDING')
        OR (reviewed_by IS NOT NULL AND reviewed_by<>requested_by AND reviewed_at IS NOT NULL AND review_reason IS NOT NULL
            AND length(trim(review_reason))>0 AND status<>'PENDING')),
    CHECK ((before_status='PARTIAL')=(before_minutes IS NOT NULL)),
    CHECK ((after_status='PARTIAL')=(after_minutes IS NOT NULL)),
    UNIQUE (tenant_id,id),
    UNIQUE (tenant_id,requested_by,request_id),
    FOREIGN KEY (tenant_id,lesson_id) REFERENCES teaching.lesson(tenant_id,id),
    FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);

CREATE UNIQUE INDEX lesson_one_pending_correction ON teaching.lesson_correction(tenant_id,lesson_id)
    WHERE status='PENDING';
CREATE INDEX lesson_correction_history ON teaching.lesson_correction(tenant_id,lesson_id,submitted_at DESC,id);
CREATE INDEX lesson_correction_effective ON teaching.lesson_correction(tenant_id,lesson_id,enrollment_id,reviewed_at DESC,id)
    WHERE status='APPLIED';

ALTER TABLE teaching.consumption ADD COLUMN correction_id uuid;
ALTER TABLE teaching.consumption ADD FOREIGN KEY (tenant_id,correction_id)
    REFERENCES teaching.lesson_correction(tenant_id,id);
ALTER TABLE teaching.consumption DROP CONSTRAINT consumption_source_check;
ALTER TABLE teaching.consumption DROP CONSTRAINT consumption_hours_check;
ALTER TABLE teaching.consumption DROP CONSTRAINT consumption_amount_check;
-- 历史导入可能用默认来源记录未关联课次的正向消费，升级保留这类早期记录。
ALTER TABLE teaching.consumption ADD CONSTRAINT consumption_fact_shape CHECK (
    (source IN ('LESSON','OPENING') AND correction_id IS NULL AND hours>0 AND amount>=0)
    OR (source='CORRECTION' AND lesson_id IS NOT NULL AND correction_id IS NOT NULL AND (hours<>0 OR amount<>0))
);
CREATE UNIQUE INDEX consumption_correction_once ON teaching.consumption(tenant_id,correction_id)
    WHERE correction_id IS NOT NULL;

-- 原考勤作为结算时的凭证保留。报表和补课资格读取财务复核后的有效记录。
CREATE VIEW teaching.effective_attendance WITH (security_invoker=true) AS
    SELECT a.tenant_id,a.lesson_id,a.enrollment_id,
        coalesce(latest.after_status,a.status) AS status,
        CASE WHEN latest.id IS NULL THEN a.attended_minutes ELSE latest.after_minutes END AS attended_minutes,
        coalesce(latest.reviewed_at,a.recorded_at) AS recorded_at
    FROM teaching.attendance a
    LEFT JOIN LATERAL (
        SELECT c.id,c.after_status,c.after_minutes,c.reviewed_at
        FROM teaching.lesson_correction c
        WHERE c.tenant_id=a.tenant_id AND c.lesson_id=a.lesson_id AND c.enrollment_id=a.enrollment_id
            AND c.status='APPLIED'
        ORDER BY c.reviewed_at DESC,c.id DESC LIMIT 1
    ) latest ON true;
GRANT SELECT ON teaching.effective_attendance TO ts_app;

DO $$
DECLARE table_name text;
DECLARE allowed text;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['lesson_settlement_basis','lesson_correction'] LOOP
        EXECUTE format('ALTER TABLE teaching.%I ENABLE ROW LEVEL SECURITY',table_name);
        EXECUTE format('ALTER TABLE teaching.%I FORCE ROW LEVEL SECURITY',table_name);
        EXECUTE format('CREATE POLICY tenant_scope ON teaching.%I
            USING (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid)
            WITH CHECK (tenant_id=nullif(current_setting(''app.tenant_id'',true),'''')::uuid)',table_name);
        EXECUTE format('GRANT SELECT,INSERT ON teaching.%I TO ts_app',table_name);
    END LOOP;
    SELECT pg_get_expr(conbin,conrelid) INTO STRICT allowed FROM pg_constraint
        WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
    ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
    EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
        CHECK ((%s) OR action IN (''LESSON_CORRECTION_REQUESTED'',''LESSON_CORRECTION_APPLIED'',
        ''LESSON_CORRECTION_REJECTED''))',allowed);
END $$;
GRANT UPDATE (status,reviewed_by,review_reason,reviewed_at) ON teaching.lesson_correction TO ts_app;
