-- M07-01/M07-02 登录日志：员工与学员共用一张事实表，subject_type 区分主体。
-- 员工登录由服务端表单认证写入；学员端尚未开通（N02-01），写入点预留给后续学员端认证复用同一服务。
-- 日志只追加不修改：不提供 UPDATE/DELETE 接口，账号被删除后仍保留登录名与结果便于追溯。
CREATE TABLE identity.login_event (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  subject_type varchar(16) NOT NULL,
  account_id uuid,
  login varchar(150) NOT NULL,
  succeeded boolean NOT NULL,
  failure_code varchar(64),
  ip varchar(64),
  user_agent varchar(300),
  occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT login_event_subject_check CHECK (subject_type IN ('EMPLOYEE','STUDENT')),
  -- 成功与失败的原因必须自洽：成功没有失败码，失败必须写明原因。
  CONSTRAINT login_event_result_check CHECK (
    (succeeded AND failure_code IS NULL)
    OR (NOT succeeded AND failure_code IS NOT NULL)),
  CONSTRAINT login_event_account_fk
    FOREIGN KEY (tenant_id, account_id) REFERENCES identity.account(tenant_id, id)
);

-- 列表按时间倒序分页；再补两个常用过滤组合的索引，避免审计页全表扫描。
CREATE INDEX login_event_occurred ON identity.login_event(tenant_id, occurred_at DESC);
CREATE INDEX login_event_subject_occurred ON identity.login_event(tenant_id, subject_type, occurred_at DESC);
CREATE INDEX login_event_login ON identity.login_event(tenant_id, login);
ALTER TABLE identity.login_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.login_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.login_event
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON identity.login_event TO ts_app;

COMMENT ON TABLE identity.login_event IS
  '登录事件：员工端与学员端共用，记录每次登录尝试的结果、失败原因与来源地址。';
COMMENT ON COLUMN identity.login_event.subject_type IS '登录主体类型：EMPLOYEE 员工、STUDENT 学员。';
COMMENT ON COLUMN identity.login_event.account_id IS
  '命中的账号；登录名不存在时为空，仅保留提交的登录名用于排查。';
COMMENT ON COLUMN identity.login_event.login IS '提交的登录名（账号名），不是密码，也不记录密码散列。';
COMMENT ON COLUMN identity.login_event.succeeded IS '本次登录尝试是否成功。';
COMMENT ON COLUMN identity.login_event.failure_code IS
  '失败原因码：AUTHENTICATION_FAILED 账号或密码错误、PASSWORD_CHANGE_REQUIRED 需先改密、ACCOUNT_DISABLED 等；成功时为空。';
COMMENT ON COLUMN identity.login_event.ip IS '来源 IP（取 TCP 远端地址，不信任可伪造的转发头）。';
COMMENT ON COLUMN identity.login_event.user_agent IS '浏览器标识（截断到 300 字符）。';

-- M04-02 课次外部回写日志：DEC-038 决定不接入外部系统，这里只记录“外部同步未配置”这一事实，
-- 不保存任何外部请求体或证书，避免敏感信息进入日志。
CREATE TABLE teaching.external_writeback_log (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  lesson_id uuid NOT NULL,
  class_id uuid,
  target_system varchar(32) NOT NULL,
  operation varchar(32) NOT NULL,
  status varchar(24) NOT NULL,
  request_summary varchar(500),
  response_summary varchar(500),
  actor_id uuid,
  occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT external_writeback_target_check
    CHECK (target_system IN ('CLASSIN','ZWWL','GENERIC')),
  CONSTRAINT external_writeback_operation_check
    CHECK (operation IN ('PUBLISH','RESCHEDULE','ROOM_CHANGE','CANCEL','ATTENDANCE')),
  CONSTRAINT external_writeback_status_check
    CHECK (status IN ('NOT_CONFIGURED','SKIPPED','SUCCESS','FAILED')),
  CONSTRAINT external_writeback_school_fk
    FOREIGN KEY (tenant_id, school_id) REFERENCES organization.unit(tenant_id, id),
  CONSTRAINT external_writeback_actor_fk
    FOREIGN KEY (tenant_id, actor_id) REFERENCES identity.account(tenant_id, id)
);
CREATE INDEX external_writeback_lesson ON teaching.external_writeback_log(tenant_id, lesson_id, occurred_at DESC);
CREATE INDEX external_writeback_school ON teaching.external_writeback_log(tenant_id, school_id, occurred_at DESC);
ALTER TABLE teaching.external_writeback_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.external_writeback_log FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.external_writeback_log
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON teaching.external_writeback_log TO ts_app;

COMMENT ON TABLE teaching.external_writeback_log IS
  '课次外部回写日志：记录发布、调课、换教室、取消、考勤确认时对外部系统的回写尝试；外部系统未接入时记录未配置事实。';
COMMENT ON COLUMN teaching.external_writeback_log.target_system IS
  '目标系统：CLASSIN、ZWWL 或 GENERIC（未指定外部系统）。';
COMMENT ON COLUMN teaching.external_writeback_log.operation IS
  '触发回写的业务操作：PUBLISH 发布、RESCHEDULE 调课、ROOM_CHANGE 换教室、CANCEL 取消、ATTENDANCE 考勤确认。';
COMMENT ON COLUMN teaching.external_writeback_log.status IS
  '回写结果：NOT_CONFIGURED 未配置外部同步、SKIPPED 跳过、SUCCESS 成功、FAILED 失败。';
COMMENT ON COLUMN teaching.external_writeback_log.request_summary IS
  '请求摘要：只放课次号、时间等业务标识，不含姓名、手机号、证书等敏感信息。';
