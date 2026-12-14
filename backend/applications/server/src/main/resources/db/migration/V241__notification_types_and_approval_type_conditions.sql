-- 第九批 W4（A23-01 消息模板与接收人、A24-01 审批类型与节点条件）：
-- 1) 站内消息类型启停目录：按校记录每个消息类型的启用状态与版本；
-- 2) 消息接收人规则支持“相关人”：投递给消息关联账号，不受业务查看权限过滤；
-- 3) 审批动作类型目录：显示名、说明、业务域与启停状态，按学校维护；
-- 4) 审批节点条件：金额阈值（>= / <=）与部门范围；申请时只把命中节点冻结进审批单；
-- 5) 审计动作扩展：通知配置与审批类型维护各自记入既有审计流。

-- ------------------------------------------------------------------
-- 一、站内消息类型启停
-- ------------------------------------------------------------------
CREATE TABLE teaching.notification_type (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  kind varchar(40) NOT NULL,
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 0 CHECK(version >= 0),
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,school_id,kind),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY(tenant_id,updated_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE teaching.notification_type IS '站内消息类型启停目录：缺行视为内置默认启用。';
COMMENT ON COLUMN teaching.notification_type.version IS '配置版本，保存需带 expectedVersion。';

CREATE TABLE teaching.notification_type_command (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint char(64) NOT NULL,
  school_id uuid NOT NULL,
  kind varchar(40) NOT NULL,
  active boolean NOT NULL,
  version bigint NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,actor_id,request_id),
  FOREIGN KEY(tenant_id,actor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);
COMMENT ON TABLE teaching.notification_type_command IS '消息类型启停请求账本：同请求号重放返回首次结果。';

ALTER TABLE teaching.notification_type ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.notification_type FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.notification_type
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE teaching.notification_type_command ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.notification_type_command FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.notification_type_command
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON teaching.notification_type TO ts_app;
GRANT SELECT,INSERT ON teaching.notification_type_command TO ts_app;
CREATE TABLE teaching.notification_config_command (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint char(64) NOT NULL,
  school_id uuid NOT NULL,
  kind varchar(40) NOT NULL,
  config varchar(20) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,actor_id,request_id),
  FOREIGN KEY(tenant_id,actor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  CHECK(config IN ('TEMPLATE','RECIPIENT'))
);
COMMENT ON TABLE teaching.notification_config_command IS '消息模板与接收人写请求账本：同请求号重放返回当前配置。';
ALTER TABLE teaching.notification_config_command ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.notification_config_command FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.notification_config_command
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON teaching.notification_config_command TO ts_app;

-- 模板占位符统一为“美元符号 + 花括号”变量：把既有的 {{变量}} 存量行一次性改写，之后只认一种语法。
-- teaching.notification_template 是 FORCE ROW LEVEL SECURITY：迁移连接没有 app.tenant_id，策略对表 owner
-- 同样过滤，回填写入会命中 0 行。回填期间临时关闭 FORCE，结束后立即恢复（同 V113/V114/V115）。
ALTER TABLE teaching.notification_template NO FORCE ROW LEVEL SECURITY;

UPDATE teaching.notification_template
   SET title_template = regexp_replace(title_template, '\{\{([a-z0-9_]+)\}\}', chr(36)||'{'||'\1'||'}', 'g'),
       body_template  = regexp_replace(body_template,  '\{\{([a-z0-9_]+)\}\}', chr(36)||'{'||'\1'||'}', 'g')
 WHERE title_template LIKE '%{{%' OR body_template LIKE '%{{%';

ALTER TABLE teaching.notification_template FORCE ROW LEVEL SECURITY;

-- ------------------------------------------------------------------
-- 二、接收人“相关人”规则
-- ------------------------------------------------------------------
ALTER TABLE teaching.notification_recipient_rule ADD COLUMN target_related boolean NOT NULL DEFAULT false;
COMMENT ON COLUMN teaching.notification_recipient_rule.target_related IS '相关人规则：投递给消息关联账号，忽略业务查看权限过滤。';
ALTER TABLE teaching.notification_recipient_rule DROP CONSTRAINT notification_recipient_rule_check;
ALTER TABLE teaching.notification_recipient_rule ADD CONSTRAINT notification_recipient_rule_target_check CHECK(
  target_related
  OR ((target_role_id IS NULL) <> (target_account_id IS NULL))
);
ALTER TABLE teaching.notification_recipient_rule ADD CONSTRAINT notification_recipient_rule_related_check CHECK(
  NOT target_related OR (target_role_id IS NULL AND target_account_id IS NULL)
);

-- ------------------------------------------------------------------
-- 三、审批动作类型目录
-- ------------------------------------------------------------------
CREATE TABLE approval.action_type (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  action varchar(40) NOT NULL,
  name varchar(60) NOT NULL,
  description varchar(200) NOT NULL DEFAULT '',
  domain varchar(20) NOT NULL,
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 0 CHECK(version >= 0),
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,school_id,action),
  FOREIGN KEY(tenant_id,updated_by) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  CHECK(action IN (
    'REFUND_HOURS','CASH_REFUND','ENROLLMENT_DISCOUNT','SERVICE_FEE_REFUND','SERVICE_FEE_REVERSAL',
    'ENROLLMENT_TRANSFER','ENROLLMENT_WITHDRAWAL','ENROLLMENT_DEFER','ENROLLMENT_REDUCTION',
    'SERVICE_FEE_REDUCTION','PROMOTION_REDEMPTION','TRIAL_REQUEST')),
  CHECK(domain IN ('FINANCE','SETTLEMENT','ENROLLMENT')),
  CHECK(length(trim(name)) > 0)
);
COMMENT ON TABLE approval.action_type IS '审批动作类型目录：显示名、说明、业务域与启停；缺行取内置默认。';
COMMENT ON COLUMN approval.action_type.domain IS '业务域：FINANCE 财务、SETTLEMENT 结算、ENROLLMENT 招生。';

CREATE TABLE approval.action_type_command (
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint char(64) NOT NULL,
  action varchar(40) NOT NULL,
  type_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(tenant_id,actor_id,request_id),
  FOREIGN KEY(tenant_id,actor_id) REFERENCES identity.account(tenant_id,id),
  FOREIGN KEY(tenant_id,type_id) REFERENCES approval.action_type(tenant_id,id)
);
COMMENT ON TABLE approval.action_type_command IS '审批类型维护请求账本：同请求号重放返回首次结果。';

ALTER TABLE approval.action_type ENABLE ROW LEVEL SECURITY;
ALTER TABLE approval.action_type FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON approval.action_type
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE approval.action_type_command ENABLE ROW LEVEL SECURITY;
ALTER TABLE approval.action_type_command FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON approval.action_type_command
  USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON approval.action_type TO ts_app;
GRANT SELECT,INSERT ON approval.action_type_command TO ts_app;

-- ------------------------------------------------------------------
-- 四、审批节点条件（策略与审批单快照）
-- ------------------------------------------------------------------
ALTER TABLE approval.policy_stage
  ADD COLUMN condition_operator varchar(8) NOT NULL DEFAULT 'NONE',
  ADD COLUMN condition_amount numeric(14,2),
  ADD COLUMN department_ids uuid[];
COMMENT ON COLUMN approval.policy_stage.condition_operator IS '节点条件：NONE 无条件、GTE 金额不小于、LTE 金额不大于。';
COMMENT ON COLUMN approval.policy_stage.condition_amount IS '金额阈值，单位元；条件为 NONE 时为空。';
COMMENT ON COLUMN approval.policy_stage.department_ids IS '部门范围；申请人不属于任一部门时该节点不命中。';
ALTER TABLE approval.policy_stage ADD CONSTRAINT policy_stage_condition_check CHECK(
  (condition_operator='NONE' AND condition_amount IS NULL)
  OR (condition_operator IN ('GTE','LTE') AND condition_amount IS NOT NULL AND condition_amount >= 0)
);

ALTER TABLE approval.request_stage
  ADD COLUMN condition_operator varchar(8) NOT NULL DEFAULT 'NONE',
  ADD COLUMN condition_amount numeric(14,2),
  ADD COLUMN department_ids uuid[];
COMMENT ON COLUMN approval.request_stage.condition_operator IS '申请时冻结的节点条件，便于回溯命中依据。';
ALTER TABLE approval.request_stage ADD CONSTRAINT request_stage_condition_check CHECK(
  (condition_operator='NONE' AND condition_amount IS NULL)
  OR (condition_operator IN ('GTE','LTE') AND condition_amount IS NOT NULL AND condition_amount >= 0)
);

-- ------------------------------------------------------------------
-- 五、权限动作登记：消息模板配置与审批配置（学校级）
-- ------------------------------------------------------------------
DO $$
DECLARE
  rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,
      c.conname,
      pg_get_expr(c.conbin, c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid, c.conname) IN (
      ('identity.role_action'::regclass, 'role_action_action_check'),
      ('identity.account_permission'::regclass, 'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rule.target, rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN ('
      '''NOTIFICATION_TEMPLATE_READ'',''NOTIFICATION_TEMPLATE_MANAGE'','
      '''APPROVAL_CONFIG_READ'',''APPROVAL_CONFIG_MANAGE'',''APPROVAL_CONFIG_PREVIEW''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;

-- ------------------------------------------------------------------
-- 六、审计动作扩展
-- ------------------------------------------------------------------
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='approval_event_action_check' AND conrelid='audit.approval_event'::regclass;
  ALTER TABLE audit.approval_event DROP CONSTRAINT approval_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.approval_event ADD CONSTRAINT approval_event_action_check CHECK ((%s) OR action IN (''TYPE_UPDATED''))',
    previous);
END $$;

DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check CHECK ((%s) OR action IN (''NOTIFICATION_TEMPLATE_UPDATED'',''NOTIFICATION_TYPE_UPDATED'',''NOTIFICATION_RECIPIENT_ADDED'',''NOTIFICATION_RECIPIENT_REMOVED''))',
    previous);
END $$;
