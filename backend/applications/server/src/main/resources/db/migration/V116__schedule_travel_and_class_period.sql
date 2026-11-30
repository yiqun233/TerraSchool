ALTER TABLE teaching.schedule_policy
  ADD COLUMN require_campus_distance boolean NOT NULL DEFAULT false;

ALTER TABLE teaching.creation_request DROP CONSTRAINT creation_request_kind_check;
ALTER TABLE teaching.creation_request ADD CONSTRAINT creation_request_kind_check
  CHECK (kind IN ('CLASS','LESSON','CLASS_TRANSFER','CLASS_WITHDRAWAL','CLASS_CAPACITY','CLASS_PLAN_DATES'));

-- 保留请假、缺勤、课次更正等此前逐次追加的审计动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
      CHECK ((%s) OR action IN (''CLASS_PLAN_DATES_UPDATED'', ''SCHEDULE_DISTANCE_POLICY_UPDATED''))',
      previous);
END $$;
