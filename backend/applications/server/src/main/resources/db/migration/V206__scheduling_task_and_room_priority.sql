-- 教室优先序与排课任务 V206：教室按 priority 升序参与自动选室（1 最高，默认 100 保持既有按名称序的观感）；
-- 新表保存排课任务的请求快照、预览快照与失败解释摘要，支持重跑与按快照确认。

ALTER TABLE organization.room ADD COLUMN priority integer NOT NULL DEFAULT 100;
ALTER TABLE organization.room ADD CONSTRAINT room_priority_check CHECK (priority BETWEEN 1 AND 9999);
COMMENT ON COLUMN organization.room.priority IS
  '教室优先序：数值小者优先，默认 100；由教务的批量优先序命令维护，重跑排课按此升序选室。';
GRANT UPDATE (priority) ON organization.room TO ts_app;

CREATE TABLE teaching.scheduling_task (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  request_id uuid NOT NULL,
  kind varchar(8) NOT NULL CHECK (kind IN ('SINGLE','BATCH')),
  request_json jsonb NOT NULL,
  preview_json jsonb NOT NULL,
  summary_json jsonb NOT NULL,
  status varchar(10) NOT NULL DEFAULT 'PREVIEW'
    CHECK (status IN ('PREVIEW','CONFIRMED','FAILED','STALE')),
  fingerprint varchar(200) NOT NULL,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  confirmed_at timestamptz,
  confirm_request_id uuid,
  confirm_fingerprint varchar(200),
  rerun_of uuid,
  version bigint NOT NULL DEFAULT 0,
  CONSTRAINT scheduling_task_tenant_unique UNIQUE (tenant_id, id),
  CONSTRAINT scheduling_task_request_unique UNIQUE (tenant_id, created_by, request_id),
  CONSTRAINT scheduling_task_school_fk FOREIGN KEY (tenant_id, school_id)
    REFERENCES organization.unit (tenant_id, id),
  CONSTRAINT scheduling_task_rerun_fk FOREIGN KEY (tenant_id, rerun_of)
    REFERENCES teaching.scheduling_task (tenant_id, id),
  CONSTRAINT scheduling_task_confirm_pair CHECK
    ((confirm_request_id IS NULL) = (confirm_fingerprint IS NULL))
);
COMMENT ON TABLE teaching.scheduling_task IS
  '排课任务：一次保存的排课请求（request_json）、当时的预览快照（preview_json）与失败解释摘要（summary_json）。';
COMMENT ON COLUMN teaching.scheduling_task.status IS
  'PREVIEW 已保存待确认、CONFIRMED 已确认、FAILED 预览即失败、STALE 已被重跑取代。';
CREATE INDEX scheduling_task_school_page
  ON teaching.scheduling_task (tenant_id, school_id, created_at DESC, id);

ALTER TABLE teaching.scheduling_task ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.scheduling_task FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.scheduling_task
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT, UPDATE ON teaching.scheduling_task TO ts_app;

-- 教室优先序沿用请求号幂等：新增 kind 前先把既有约束表达式原样保留，再 OR 新值。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname = 'creation_request_kind_check'
      AND conrelid = 'teaching.creation_request'::regclass;
  ALTER TABLE teaching.creation_request DROP CONSTRAINT creation_request_kind_check;
  EXECUTE format('ALTER TABLE teaching.creation_request ADD CONSTRAINT
      creation_request_kind_check CHECK ((%s) OR kind IN (''ROOM_PRIORITY''))', previous);
END $$;

-- 成功审计动作：保留既有全部取值，只追加排课任务与教室优先序动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname = 'teaching_event_action_check'
      AND conrelid = 'audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
      CHECK ((%s) OR action IN (''SCHEDULING_TASK_SAVED'',''SCHEDULING_TASK_RERUN'',
      ''SCHEDULING_TASK_CONFIRMED'',''ROOM_PRIORITY_UPDATED''))', previous);
END $$;
