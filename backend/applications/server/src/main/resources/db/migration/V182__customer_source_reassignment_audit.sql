-- Preserve the source-reassignment audit action when later migrations extend customer events.
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin,conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='customer_event_action_check' AND conrelid='audit.customer_event'::regclass;
  ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_action_check CHECK ((%s) OR action=''SOURCE_REASSIGNED'')',
    previous);

  SELECT pg_get_expr(conbin,conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='customer_event_check' AND conrelid='audit.customer_event'::regclass;
  ALTER TABLE audit.customer_event DROP CONSTRAINT customer_event_check;
  EXECUTE format(
    'ALTER TABLE audit.customer_event ADD CONSTRAINT customer_event_check CHECK ((%s) OR (action=''SOURCE_REASSIGNED'' AND customer_id IS NOT NULL AND request_id IS NOT NULL))',
    previous);
END $$;
