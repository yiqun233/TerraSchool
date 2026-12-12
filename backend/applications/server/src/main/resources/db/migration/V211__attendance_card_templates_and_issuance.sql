-- 听课证：学校默认模板 + 校区覆盖模板 + 发布版本快照，按报名签发、作废留痕。
-- 旧系统按报名打印听课证（学员姓名/班级/课程/课时/有效期/校区/编号与学校抬头）；迁移期不做导入，
-- 旧听课证号如需保留，按 enrollment.enrollment_no 与编号规则历史冲突清单（organization.business_number_legacy_conflict）说明，
-- 不在此迁移内回填，避免与新号段 XKQ 冲突。

CREATE TABLE enrollment.attendance_card_template (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  -- 空表示学校默认模板；非空表示该校区覆盖学校默认。
  campus_id uuid,
  name varchar(100) NOT NULL CHECK(length(btrim(name)) BETWEEN 1 AND 100),
  is_default boolean NOT NULL DEFAULT false,
  active boolean NOT NULL DEFAULT true,
  version bigint NOT NULL DEFAULT 1 CHECK(version > 0),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,school_id,id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY(tenant_id,campus_id) REFERENCES organization.unit(tenant_id,id)
);
CREATE INDEX attendance_card_template_school ON enrollment.attendance_card_template(tenant_id,school_id,active,campus_id);
-- 名称在学校默认层与校区层各自唯一，模板身份稳定可读。
CREATE UNIQUE INDEX attendance_card_template_school_name ON enrollment.attendance_card_template(tenant_id,school_id,name) WHERE campus_id IS NULL;
CREATE UNIQUE INDEX attendance_card_template_campus_name ON enrollment.attendance_card_template(tenant_id,school_id,campus_id,name) WHERE campus_id IS NOT NULL;
-- 同一范围只允许一个默认模板：学校默认至多一个，每个校区也至多一个。
CREATE UNIQUE INDEX attendance_card_template_school_default ON enrollment.attendance_card_template(tenant_id,school_id) WHERE is_default AND campus_id IS NULL;
CREATE UNIQUE INDEX attendance_card_template_campus_default ON enrollment.attendance_card_template(tenant_id,school_id,campus_id) WHERE is_default AND campus_id IS NOT NULL;

-- 模板版本：草稿可反复覆盖，发布后冻结；同一模板同时只有一个草稿。
CREATE TABLE enrollment.attendance_card_template_version (
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  template_id uuid NOT NULL,
  revision bigint NOT NULL CHECK(revision > 0),
  title varchar(120) NOT NULL CHECK(length(btrim(title)) BETWEEN 1 AND 120),
  body text NOT NULL CHECK(length(btrim(body)) BETWEEN 1 AND 16000),
  status varchar(12) NOT NULL CHECK(status IN ('DRAFT','PUBLISHED')),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  published_by uuid,
  published_at timestamptz,
  PRIMARY KEY(tenant_id,template_id,revision),
  UNIQUE(tenant_id,school_id,template_id,revision),
  FOREIGN KEY(tenant_id,school_id,template_id) REFERENCES enrollment.attendance_card_template(tenant_id,school_id,id),
  CHECK((status='DRAFT' AND published_by IS NULL AND published_at IS NULL)
    OR (status='PUBLISHED' AND published_by IS NOT NULL AND published_at IS NOT NULL))
);
CREATE UNIQUE INDEX attendance_card_template_single_draft ON enrollment.attendance_card_template_version(tenant_id,template_id) WHERE status='DRAFT';
CREATE INDEX attendance_card_template_published ON enrollment.attendance_card_template_version(tenant_id,school_id,template_id,revision) WHERE status='PUBLISHED';

-- 已签发听课证：固化模板版本、正文与业务数据快照，不随模板/报名后续变更而改变。
CREATE TABLE enrollment.attendance_card (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  student_id uuid NOT NULL,
  campus_id uuid,
  number varchar(64) NOT NULL CHECK(number=upper(number) AND length(btrim(number))>0),
  template_id uuid NOT NULL,
  template_revision bigint NOT NULL CHECK(template_revision > 0),
  template_name_snapshot varchar(100) NOT NULL,
  title_snapshot varchar(120) NOT NULL,
  body_snapshot text NOT NULL,
  student_name_snapshot varchar(100) NOT NULL,
  class_name_snapshot varchar(100) NOT NULL DEFAULT '',
  course_name_snapshot varchar(200) NOT NULL DEFAULT '',
  hours_snapshot numeric(10,2) NOT NULL DEFAULT 0 CHECK(hours_snapshot >= 0),
  valid_from date NOT NULL,
  valid_until date,
  campus_name_snapshot varchar(100) NOT NULL DEFAULT '',
  school_name_snapshot varchar(200) NOT NULL,
  issued_on date NOT NULL,
  generated_key varchar(200) NOT NULL,
  status varchar(12) NOT NULL DEFAULT 'ISSUED' CHECK(status IN ('ISSUED','VOIDED')),
  void_reason varchar(300),
  voided_by uuid,
  voided_at timestamptz,
  request_id uuid NOT NULL,
  request_hash varchar(64) NOT NULL,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,request_id),
  CHECK((status='ISSUED' AND void_reason IS NULL AND voided_by IS NULL AND voided_at IS NULL)
    OR (status='VOIDED' AND length(btrim(coalesce(void_reason,'')))>0 AND voided_by IS NOT NULL AND voided_at IS NOT NULL)),
  FOREIGN KEY(tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id),
  FOREIGN KEY(tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);
-- 编号全局唯一，作废不回收；同一报名同时只允许一张有效证，作废后才可重发。
CREATE UNIQUE INDEX attendance_card_number ON enrollment.attendance_card(tenant_id,number);
CREATE UNIQUE INDEX attendance_card_current ON enrollment.attendance_card(tenant_id,enrollment_id) WHERE status='ISSUED';
CREATE INDEX attendance_card_enrollment ON enrollment.attendance_card(tenant_id,enrollment_id,created_at);

-- 业务编号新增种类：CHECK 约束用 DO 块取旧表达式再 OR 新值，避免静态重写枚举漏掉既有种类。
DO $$
DECLARE
  target record;
  previous text;
BEGIN
  FOR target IN
    SELECT c.conname, c.conrelid::regclass AS table_name, pg_get_expr(c.conbin, c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.contype='c'
      AND c.conrelid IN (
        'organization.business_number_rule'::regclass,
        'organization.business_number_rule_history'::regclass,
        'organization.business_number_counter'::regclass,
        'organization.business_number_issued'::regclass)
      AND pg_get_expr(c.conbin, c.conrelid) LIKE '%''STUDENT''%'
  LOOP
    previous := target.expression;
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', target.table_name, target.conname);
    EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR kind=''ATTENDANCE_CARD'')', target.table_name, target.conname, previous);
  END LOOP;
END $$;

-- 新增动作追加到既有动作枚举：同样先取旧表达式再 OR，避免覆盖其它模块已追加的动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target, c.conname, pg_get_expr(c.conbin, c.conrelid) AS expression
      FROM pg_constraint c
     WHERE (c.conrelid, c.conname) IN (
       ('identity.role_action'::regclass, 'role_action_action_check'),
       ('identity.account_permission'::regclass, 'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rule.target, rule.conname);
    EXECUTE format(
        'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''ATTENDANCE_CARD_READ'', ''ATTENDANCE_CARD_MAINTAIN''))',
        rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;

-- 新表纳入租户隔离：启用并强制 RLS，策略统一按 app.tenant_id 过滤。
DO $$
DECLARE
  table_name text;
BEGIN
  FOREACH table_name IN ARRAY ARRAY[
    'attendance_card_template',
    'attendance_card_template_version',
    'attendance_card']
  LOOP
    EXECUTE format('ALTER TABLE enrollment.%I ENABLE ROW LEVEL SECURITY', table_name);
    EXECUTE format('ALTER TABLE enrollment.%I FORCE ROW LEVEL SECURITY', table_name);
    EXECUTE format('CREATE POLICY tenant_scope ON enrollment.%I USING (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid) WITH CHECK (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)', table_name);
    EXECUTE format('GRANT SELECT, INSERT, UPDATE ON enrollment.%I TO ts_app', table_name);
  END LOOP;
END $$;

COMMENT ON TABLE enrollment.attendance_card_template IS '听课证模板：campus_id 为空即学校默认模板，非空即校区覆盖模板';
COMMENT ON TABLE enrollment.attendance_card IS '已签发听课证：模板版本与业务数据快照，作废留号留痕';
