CREATE TABLE enrollment.admission_policy (
    tenant_id uuid NOT NULL,
    school_id uuid NOT NULL,
    deposit_before_sign boolean NOT NULL,
    tuition_requires_signed boolean NOT NULL,
    receipt_requires_review boolean NOT NULL,
    version bigint NOT NULL DEFAULT 1,
    PRIMARY KEY (tenant_id, school_id),
    FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);

CREATE TABLE enrollment.payment_gate (
    tenant_id uuid NOT NULL,
    school_id uuid NOT NULL,
    class_kind varchar(16) NOT NULL CHECK (class_kind IN ('GROUP','ONE_ON_ONE')),
    checkpoint varchar(12) NOT NULL CHECK (checkpoint IN ('HOLD','JOIN','START')),
    mode varchar(12) NOT NULL CHECK (mode IN ('NONE','PARTIAL','FULL','MINIMUM')),
    minimum numeric(14,2),
    PRIMARY KEY (tenant_id, school_id, class_kind, checkpoint),
    FOREIGN KEY (tenant_id, school_id) REFERENCES enrollment.admission_policy(tenant_id, school_id),
    CHECK ((mode = 'MINIMUM' AND minimum IS NOT NULL AND minimum > 0)
        OR (mode <> 'MINIMUM' AND minimum IS NULL))
);

CREATE TABLE enrollment.contract_template (
    tenant_id uuid NOT NULL,
    school_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    title varchar(120) NOT NULL,
    terms text NOT NULL CHECK (length(terms) BETWEEN 1 AND 16000),
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, school_id, revision),
    FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);

CREATE TABLE enrollment.contract (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    school_id uuid NOT NULL,
    student_id uuid NOT NULL,
    number varchar(48) NOT NULL,
    template_revision bigint,
    generated_key varchar(280),
    signed_key varchar(280),
    signed_hash varchar(64),
    signed_on date,
    external_number varchar(120),
    request_id uuid NOT NULL,
    request_hash varchar(64) NOT NULL,
    created_by uuid NOT NULL,
    signed_by uuid,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, number),
    UNIQUE (tenant_id, request_id),
    FOREIGN KEY (tenant_id, school_id, template_revision)
        REFERENCES enrollment.contract_template(tenant_id, school_id, revision),
    FOREIGN KEY (tenant_id, student_id) REFERENCES archive.student(tenant_id, id),
    FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id),
    CHECK ((signed_key IS NULL AND signed_hash IS NULL AND signed_on IS NULL AND signed_by IS NULL)
        OR (signed_key IS NOT NULL AND signed_hash IS NOT NULL AND signed_on IS NOT NULL AND signed_by IS NOT NULL)),
    CHECK ((template_revision IS NULL AND generated_key IS NULL AND signed_key IS NOT NULL)
        OR (template_revision IS NOT NULL AND generated_key IS NOT NULL))
);

CREATE TABLE enrollment.contract_item (
    tenant_id uuid NOT NULL,
    contract_id uuid NOT NULL,
    enrollment_id uuid NOT NULL,
    product_label varchar(255) NOT NULL,
    amount numeric(14,2) NOT NULL,
    PRIMARY KEY (contract_id, enrollment_id),
    FOREIGN KEY (tenant_id, contract_id) REFERENCES enrollment.contract(tenant_id, id),
    FOREIGN KEY (tenant_id, enrollment_id) REFERENCES enrollment.enrollment(tenant_id, id)
);

CREATE INDEX contract_item_enrollment ON enrollment.contract_item(tenant_id, enrollment_id);

CREATE TABLE enrollment.payment_exception (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    enrollment_id uuid NOT NULL,
    class_kind varchar(16) NOT NULL CHECK (class_kind IN ('GROUP','ONE_ON_ONE')),
    checkpoint varchar(12) NOT NULL CHECK (checkpoint IN ('HOLD','JOIN','START')),
    expires_on date NOT NULL,
    lesson_limit integer CHECK (lesson_limit BETWEEN 1 AND 100),
    reason varchar(500) NOT NULL,
    granted_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at timestamptz,
    revoked_by uuid,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, enrollment_id) REFERENCES enrollment.enrollment(tenant_id, id),
    CHECK (checkpoint <> 'START' OR lesson_limit IS NOT NULL)
);
CREATE UNIQUE INDEX payment_exception_current ON enrollment.payment_exception
    (tenant_id, enrollment_id, class_kind, checkpoint) WHERE revoked_at IS NULL;

CREATE TABLE enrollment.payment_exception_use (
    tenant_id uuid NOT NULL,
    exception_id uuid NOT NULL,
    lesson_id uuid NOT NULL,
    used_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (exception_id, lesson_id),
    FOREIGN KEY (tenant_id, exception_id)
        REFERENCES enrollment.payment_exception(tenant_id, id)
);

CREATE TABLE teaching.seat_hold (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    class_id uuid NOT NULL,
    enrollment_id uuid NOT NULL,
    expires_on date NOT NULL,
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ended_at timestamptz,
    ended_by uuid,
    end_reason varchar(12) CHECK (end_reason IN ('JOINED','RELEASED','EXPIRED')),
    FOREIGN KEY (tenant_id, class_id) REFERENCES teaching.class(tenant_id, id),
    FOREIGN KEY (tenant_id, enrollment_id) REFERENCES enrollment.enrollment(tenant_id, id)
);
CREATE UNIQUE INDEX seat_hold_open ON teaching.seat_hold(tenant_id,class_id,enrollment_id)
    WHERE ended_at IS NULL;
CREATE INDEX seat_hold_class_expires ON teaching.seat_hold(tenant_id,class_id,expires_on)
    WHERE ended_at IS NULL;

ALTER TABLE funds.receipt
    ADD COLUMN purpose varchar(16) NOT NULL DEFAULT 'UNSPECIFIED'
        CHECK (purpose IN ('UNSPECIFIED','DEPOSIT','TUITION')),
    ADD COLUMN intended_enrollment_id uuid,
    ADD COLUMN void_reason varchar(500),
    ADD FOREIGN KEY (tenant_id, intended_enrollment_id)
        REFERENCES enrollment.enrollment(tenant_id, id);
CREATE INDEX receipt_intended_enrollment ON funds.receipt(tenant_id, intended_enrollment_id);

ALTER TABLE funds.cash_refund ADD COLUMN source_receipt_id uuid,
    ADD FOREIGN KEY (tenant_id, source_receipt_id) REFERENCES funds.receipt(tenant_id, id);
CREATE INDEX cash_refund_source_receipt ON funds.cash_refund(tenant_id, source_receipt_id);

CREATE TABLE funds.receipt_review (
    receipt_id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    reviewed_by uuid NOT NULL,
    reviewed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (tenant_id, receipt_id) REFERENCES funds.receipt(tenant_id, id)
);

CREATE TABLE funds.receipt_template (
    tenant_id uuid NOT NULL,
    school_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    title varchar(120) NOT NULL,
    footer varchar(500) NOT NULL,
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, school_id, revision),
    FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id)
);

CREATE TABLE funds.formal_document (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    school_id uuid NOT NULL,
    receipt_id uuid UNIQUE,
    refund_id uuid UNIQUE,
    number varchar(48) NOT NULL,
    template_revision bigint,
    object_key varchar(280) NOT NULL,
    issued_by uuid NOT NULL,
    issued_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (tenant_id, number),
    FOREIGN KEY (tenant_id, receipt_id) REFERENCES funds.receipt(tenant_id, id),
    FOREIGN KEY (tenant_id, refund_id) REFERENCES funds.cash_refund(tenant_id, id),
    FOREIGN KEY (tenant_id, school_id, template_revision)
        REFERENCES funds.receipt_template(tenant_id, school_id, revision),
    CHECK ((receipt_id IS NULL) <> (refund_id IS NULL))
);

CREATE TABLE audit.admission_event (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    school_id uuid NOT NULL,
    actor_id uuid NOT NULL,
    object_id uuid NOT NULL,
    action varchar(40) NOT NULL,
    detail varchar(500) NOT NULL DEFAULT '',
    occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE infra.business_document_number (
    tenant_id uuid NOT NULL,
    kind varchar(6) NOT NULL CHECK (kind IN ('HT','SK','TK')),
    year integer NOT NULL,
    last_number bigint NOT NULL CHECK (last_number > 0),
    PRIMARY KEY (tenant_id, kind, year)
);

DO $$
DECLARE target text;
BEGIN
    FOREACH target IN ARRAY ARRAY[
        'enrollment.admission_policy','enrollment.payment_gate','enrollment.contract_template',
        'enrollment.contract','enrollment.contract_item','enrollment.payment_exception',
        'enrollment.payment_exception_use','audit.admission_event','teaching.seat_hold',
        'funds.receipt_review','funds.receipt_template','funds.formal_document','infra.business_document_number'
    ] LOOP
        EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', target);
        EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', target);
        EXECUTE format('CREATE POLICY tenant_scope ON %s
            USING (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)
            WITH CHECK (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)', target);
        EXECUTE format('GRANT SELECT, INSERT ON %s TO ts_app', target);
    END LOOP;
END $$;

GRANT UPDATE ON enrollment.admission_policy, enrollment.contract, enrollment.payment_exception TO ts_app;
GRANT UPDATE, DELETE ON enrollment.payment_gate TO ts_app;
GRANT UPDATE ON infra.business_document_number TO ts_app;
GRANT UPDATE ON teaching.seat_hold TO ts_app;

-- 按既有约束追加动作，保留旧角色和账号上的权限配置。
DO $$
DECLARE target text;
DECLARE check_name text;
DECLARE allowed text;
BEGIN
    FOREACH target IN ARRAY ARRAY['role_action','account_permission'] LOOP
        check_name := target || '_action_check';
        SELECT pg_get_expr(conbin, conrelid) INTO STRICT allowed
        FROM pg_constraint WHERE conname = check_name
            AND conrelid = to_regclass('identity.' || target);
        EXECUTE format('ALTER TABLE identity.%I DROP CONSTRAINT %I', target, check_name);
        EXECUTE format('ALTER TABLE identity.%I ADD CONSTRAINT %I CHECK ((%s) OR action IN
            (''ADMISSION_POLICY_MANAGE'', ''PAYMENT_EXCEPTION_GRANT'', ''RECEIPT_REVIEW''))',
            target, check_name, allowed);
    END LOOP;
END $$;
