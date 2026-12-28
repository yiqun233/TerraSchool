-- 按登录时的账号身份写入。历史事件没有身份快照，避免用今天的账号状态倒推。
ALTER TABLE identity.login_event DROP CONSTRAINT login_event_subject_check,
  ADD CONSTRAINT login_event_subject_check CHECK (subject_type IN ('EMPLOYEE','STUDENT','GUARDIAN'));
COMMENT ON COLUMN identity.login_event.subject_type IS '登录主体类型：EMPLOYEE 员工、STUDENT 学员、GUARDIAN 家长。';
