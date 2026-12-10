ALTER TABLE teaching.attendance
  ADD COLUMN reason_code varchar(64),
  ADD COLUMN reason_label_snapshot varchar(200),
  ADD CONSTRAINT attendance_reason_snapshot_pair
    CHECK ((reason_code IS NULL) = (reason_label_snapshot IS NULL)),
  ADD CONSTRAINT attendance_reason_status
    CHECK (reason_code IS NULL OR status IN ('ABSENT', 'LEAVE'));

CREATE OR REPLACE VIEW teaching.effective_attendance WITH (security_invoker=true) AS
  SELECT a.tenant_id,
    a.lesson_id,
    a.enrollment_id,
    coalesce(latest.after_status, a.status) AS status,
    CASE WHEN latest.id IS NULL THEN a.attended_minutes ELSE latest.after_minutes END AS attended_minutes,
    coalesce(latest.reviewed_at, a.recorded_at) AS recorded_at,
    CASE
      WHEN latest.id IS NULL OR latest.after_status = a.status THEN a.reason_code
      ELSE NULL
    END AS reason_code,
    CASE
      WHEN latest.id IS NULL OR latest.after_status = a.status THEN a.reason_label_snapshot
      ELSE NULL
    END AS reason_label_snapshot
  FROM teaching.attendance a
  LEFT JOIN LATERAL (
    SELECT c.id, c.after_status, c.after_minutes, c.reviewed_at
    FROM teaching.lesson_correction c
    WHERE c.tenant_id = a.tenant_id
      AND c.lesson_id = a.lesson_id
      AND c.enrollment_id = a.enrollment_id
      AND c.status = 'APPLIED'
    ORDER BY c.reviewed_at DESC, c.id DESC
    LIMIT 1
  ) latest ON true;

GRANT SELECT ON teaching.effective_attendance TO ts_app;
