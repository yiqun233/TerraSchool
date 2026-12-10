ALTER TABLE audit.business_event
  ALTER COLUMN school_id DROP NOT NULL;

COMMENT ON COLUMN audit.business_event.school_id IS
  '学校范围事件记录学校；租户默认配置事件留空，避免伪造学校归属。';
