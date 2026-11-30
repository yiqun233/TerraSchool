-- 借班补课只给具体课次加入一名补课学员，原班和接收班的长期成员关系不变。
CREATE TABLE teaching.lesson_makeup_guest (
    tenant_id uuid NOT NULL,
    source_lesson_id uuid NOT NULL,
    target_lesson_id uuid NOT NULL,
    enrollment_id uuid NOT NULL,
    requested_by uuid NOT NULL,
    request_id uuid NOT NULL,
    reason varchar(200) NOT NULL CHECK (length(trim(reason))>0),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (source_lesson_id<>target_lesson_id),
    PRIMARY KEY (target_lesson_id,enrollment_id),
    UNIQUE (tenant_id,requested_by,request_id),
    FOREIGN KEY (tenant_id,source_lesson_id) REFERENCES teaching.lesson(tenant_id,id),
    FOREIGN KEY (tenant_id,target_lesson_id) REFERENCES teaching.lesson(tenant_id,id),
    FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
CREATE INDEX lesson_makeup_guest_source ON teaching.lesson_makeup_guest(tenant_id,source_lesson_id,enrollment_id);
ALTER TABLE teaching.lesson_makeup_guest ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.lesson_makeup_guest FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.lesson_makeup_guest
    USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
    WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.lesson_makeup_guest TO ts_app;

CREATE VIEW teaching.lesson_makeup_assignment WITH (security_invoker=true) AS
    SELECT tenant_id,source_lesson_id,makeup_lesson_id AS target_lesson_id,NULL::uuid AS enrollment_id
    FROM teaching.lesson_makeup
    UNION ALL
    SELECT tenant_id,source_lesson_id,target_lesson_id,enrollment_id FROM teaching.lesson_makeup_guest;
GRANT SELECT ON teaching.lesson_makeup_assignment TO ts_app;

-- 报名退班后仍可追溯该学员的借班预约。确认时另行检查补课资格是否仍然有效。
CREATE VIEW teaching.attendance_roster WITH (security_invoker=true) AS
    SELECT l.tenant_id,l.id AS lesson_id,ec.enrollment_id
    FROM teaching.lesson l
    JOIN teaching.enrollment_class ec ON ec.tenant_id=l.tenant_id AND ec.class_id=l.class_id AND ec.active
    UNION
    SELECT tenant_id,target_lesson_id,enrollment_id FROM teaching.lesson_makeup_guest;
GRANT SELECT ON teaching.attendance_roster TO ts_app;
