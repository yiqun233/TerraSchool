ALTER TABLE infra.export_task
  ADD COLUMN export_columns text NOT NULL DEFAULT '',
  ADD COLUMN student_search text NOT NULL DEFAULT '',
  ADD COLUMN student_status varchar(16) NOT NULL DEFAULT ''
    CHECK (student_status IN ('','ACTIVE','INACTIVE')),
  ADD COLUMN selected_student_ids text NOT NULL DEFAULT '',
  ADD COLUMN snapshot_at timestamptz;
