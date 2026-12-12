-- 第五批组 1：按班独立报名批次、转班差价与差额来源、合同版式与打印留痕、报名轨迹导出审计。

-- D04-01 一次选多个班：每班一条独立报名，批次记录与逐班映射单独留档，不改现有同一报名原子加多类产品。
CREATE TABLE enrollment.class_batch (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  student_id uuid NOT NULL,
  campus_id uuid,
  consultant_id uuid,
  enrolled_on date NOT NULL,
  class_count smallint NOT NULL CHECK (class_count BETWEEN 2 AND 10),
  request_id varchar(80) NOT NULL CHECK (length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  actor_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,request_id),
  FOREIGN KEY (tenant_id,student_id) REFERENCES archive.student(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id)
);
COMMENT ON TABLE enrollment.class_batch IS '按班独立报名批次：一次选多个班，每班一条独立报名，逐班收费互不影响。';
CREATE INDEX class_batch_school ON enrollment.class_batch(tenant_id,school_id,created_at DESC);

CREATE TABLE enrollment.class_batch_item (
  tenant_id uuid NOT NULL,
  batch_id uuid NOT NULL,
  class_id uuid NOT NULL,
  enrollment_id uuid NOT NULL,
  position smallint NOT NULL CHECK (position >= 0),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (batch_id,class_id),
  UNIQUE (tenant_id,enrollment_id),
  FOREIGN KEY (tenant_id,batch_id) REFERENCES enrollment.class_batch(tenant_id,id),
  FOREIGN KEY (tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY (tenant_id,enrollment_id) REFERENCES enrollment.enrollment(tenant_id,id)
);
COMMENT ON TABLE enrollment.class_batch_item IS '按班报名明细：班级与本次生成的独立报名一一对应。';

ALTER TABLE enrollment.class_batch ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.class_batch FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.class_batch USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE enrollment.class_batch_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.class_batch_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.class_batch_item USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON enrollment.class_batch TO ts_app;
GRANT SELECT,INSERT ON enrollment.class_batch_item TO ts_app;

-- D13-01 转班：记录转出/转入学校与课程、目标价格版本、差价方向与金额，差价走差额台账。
ALTER TABLE teaching.class_transfer
  ADD COLUMN from_school_id uuid,
  ADD COLUMN to_school_id uuid,
  ADD COLUMN from_curriculum_id uuid,
  ADD COLUMN to_curriculum_id uuid,
  ADD COLUMN to_price_version_id uuid,
  ADD COLUMN fee_delta numeric(14,2) NOT NULL DEFAULT 0,
  ADD COLUMN settlement_direction varchar(16) NOT NULL DEFAULT 'NONE',
  ADD COLUMN difference_id uuid,
  ADD COLUMN approval_amount numeric(14,2) NOT NULL DEFAULT 0;
ALTER TABLE teaching.class_transfer
  ADD CONSTRAINT class_transfer_settlement_direction_check
    CHECK (settlement_direction IN ('NONE','CHARGE','REFUND'));
ALTER TABLE teaching.class_transfer
  ADD CONSTRAINT class_transfer_fee_delta_check
    CHECK ((settlement_direction = 'NONE' AND fee_delta = 0 AND approval_amount = 0)
        OR (settlement_direction = 'CHARGE' AND fee_delta > 0 AND approval_amount = fee_delta)
        OR (settlement_direction = 'REFUND' AND fee_delta < 0 AND approval_amount = -fee_delta));
-- 回填受 RLS 限制，按租户逐一切换 app.tenant_id 后再补学校与课程快照。
DO $$
DECLARE t uuid;
BEGIN
  FOR t IN SELECT id FROM identity.tenant LOOP
    PERFORM set_config('app.tenant_id', t::text, true);
    UPDATE teaching.class_transfer ct
       SET from_school_id = c1.school_id,
           from_curriculum_id = c1.curriculum_id,
           to_school_id = c2.school_id,
           to_curriculum_id = c2.curriculum_id
      FROM teaching.class c1, teaching.class c2
     WHERE c1.id = ct.from_class_id AND c2.id = ct.to_class_id AND ct.tenant_id = t;
  END LOOP;
  PERFORM set_config('app.tenant_id', '', true);
END $$;
CREATE INDEX class_transfer_to_school ON teaching.class_transfer(tenant_id,to_school_id,created_at DESC);
GRANT UPDATE(from_school_id,to_school_id,from_curriculum_id,to_curriculum_id,to_price_version_id,fee_delta,settlement_direction,difference_id,approval_amount) ON teaching.class_transfer TO ts_app;

-- 差额台账新增转班差价来源，服务于跨课程/跨校转班的补收与退差。
ALTER TABLE finance.difference_ledger DROP CONSTRAINT difference_ledger_source_type_check;
ALTER TABLE finance.difference_ledger ADD CONSTRAINT difference_ledger_source_type_check
  CHECK (source_type IN ('LESSON_CORRECTION','SERVICE_FEE','CLASS_TRANSFER'));
CREATE INDEX difference_ledger_class ON finance.difference_ledger(tenant_id,class_id,created_at DESC);

-- D15-02 合同版式：标准版、正式交付版与套打版；套打记录单独留痕。
ALTER TABLE enrollment.contract_template_version
  ADD COLUMN layout varchar(16) NOT NULL DEFAULT 'STANDARD';
ALTER TABLE enrollment.contract_template_version
  ADD CONSTRAINT contract_template_version_layout_check
    CHECK (layout IN ('STANDARD','FORMAL','OVERLAY'));
ALTER TABLE enrollment.contract
  ADD COLUMN layout varchar(16) NOT NULL DEFAULT 'STANDARD',
  ADD COLUMN print_count integer NOT NULL DEFAULT 0 CHECK (print_count >= 0),
  ADD COLUMN last_printed_at timestamptz;
ALTER TABLE enrollment.contract
  ADD CONSTRAINT contract_layout_check CHECK (layout IN ('STANDARD','FORMAL','OVERLAY'));
GRANT UPDATE(layout,print_count,last_printed_at) ON enrollment.contract TO ts_app;

CREATE TABLE enrollment.contract_print (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  contract_id uuid NOT NULL,
  layout varchar(16) NOT NULL CHECK (layout IN ('STANDARD','FORMAL','OVERLAY')),
  copies smallint NOT NULL CHECK (copies BETWEEN 1 AND 20),
  purpose varchar(200) NOT NULL CHECK (length(trim(purpose)) > 0),
  request_id varchar(80) NOT NULL CHECK (length(trim(request_id)) > 0),
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  actor_id uuid NOT NULL,
  printed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,id),
  UNIQUE (tenant_id,request_id),
  FOREIGN KEY (tenant_id,contract_id) REFERENCES enrollment.contract(tenant_id,id)
);
COMMENT ON TABLE enrollment.contract_print IS '合同打印/套打留痕：每次打印记录份数、用途与操作人，便于交付追溯。';
CREATE INDEX contract_print_contract ON enrollment.contract_print(tenant_id,contract_id,printed_at DESC);
ALTER TABLE enrollment.contract_print ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment.contract_print FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON enrollment.contract_print USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid) WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON enrollment.contract_print TO ts_app;

-- 审计动作清单在既有 CHECK 上追加，不重建历史清单。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.enrollment_event'::regclass AND c.conname = 'enrollment_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.enrollment_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.enrollment_event ADD CONSTRAINT %I CHECK ((%s) OR action=''ENROLLMENT_CLASS_BATCH_CREATED'' OR action=''ENROLLMENT_FEE_BREAKDOWN_EXPORTED'' OR action=''ENROLLMENT_TRACE_EXPORTED'')', rule.conname, rule.expression);
  END LOOP;
END $$;