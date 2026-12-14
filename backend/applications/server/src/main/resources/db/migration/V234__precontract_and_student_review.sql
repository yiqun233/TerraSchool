-- 第八批 W2 合同档案：D08-01 预合同与套打、EX13-01 学员档案审核状态。
-- 预合同复用 enrollment.contract，用 kind 区分并记录转化来源，不占正式合同号段；
-- 学员审核把结论放在 archive.student，审核请求单独建幂等表。

-- 一、预合同：合同增加 kind（PRE/FORMAL）与 converted_from（来源预合同）。
ALTER TABLE enrollment.contract
  ADD COLUMN kind varchar(16) NOT NULL DEFAULT 'FORMAL',
  ADD COLUMN converted_from uuid;

ALTER TABLE enrollment.contract
  ADD CONSTRAINT contract_kind_check CHECK (kind IN ('PRE','FORMAL')),
  ADD CONSTRAINT contract_converted_from_ref
    FOREIGN KEY (tenant_id, converted_from) REFERENCES enrollment.contract(tenant_id, id);

-- 一份预合同只能转出一份正式合同；已有合同 converted_from 为空，不受影响。
CREATE UNIQUE INDEX contract_converted_from_once
  ON enrollment.contract(tenant_id, converted_from) WHERE converted_from IS NOT NULL;

-- 合同档案按学校与生成时间倒序翻页。
CREATE INDEX contract_school_created_at
  ON enrollment.contract(tenant_id, school_id, created_at DESC);

-- 二、学员档案审核状态。默认 APPROVED 让既有数据与既有建库脚本保持一致，
-- 新建档案由应用显式写 PENDING，因此“新档待审”不依赖数据库默认值。
ALTER TABLE archive.student
  ADD COLUMN review_status varchar(16) NOT NULL DEFAULT 'APPROVED',
  ADD COLUMN reviewed_at timestamptz,
  ADD COLUMN reviewed_by uuid,
  ADD COLUMN invalid_reason varchar(500),
  ADD COLUMN review_version bigint NOT NULL DEFAULT 0;

ALTER TABLE archive.student
  ADD CONSTRAINT student_review_status_check
    CHECK (review_status IN ('PENDING','APPROVED','INVALID')),
  ADD CONSTRAINT student_review_reason_check
    CHECK ((review_status = 'INVALID' AND invalid_reason IS NOT NULL)
      OR (review_status <> 'INVALID' AND invalid_reason IS NULL));

-- 存量学员一律视为已审核通过：他们已有的报名事实不能被新规则推翻。
-- archive.student 是 FORCE ROW LEVEL SECURITY：迁移连接没有 app.tenant_id，策略对表 owner
-- 同样过滤，回填写入会命中 0 行。回填期间临时关闭 FORCE，结束后立即恢复（同 V113/V114/V115）。
ALTER TABLE archive.student NO FORCE ROW LEVEL SECURITY;

UPDATE archive.student SET review_status = 'APPROVED' WHERE review_status <> 'APPROVED';

ALTER TABLE archive.student FORCE ROW LEVEL SECURITY;

-- 三、审核请求幂等表：POST 以 (tenant_id, request_id) 唯一约束保证重放只落一次。
CREATE TABLE archive.student_review_request (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  request_id uuid NOT NULL,
  student_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT current_timestamp,
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, request_id),
  FOREIGN KEY (tenant_id, student_id) REFERENCES archive.student(tenant_id, id)
);

ALTER TABLE archive.student_review_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE archive.student_review_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON archive.student_review_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT ON archive.student_review_request TO ts_app;

-- 四、权限动作：合同档案查看、预合同与转正式、学员档案审核。
-- 约束一律“旧表达式并集”，不删已有取值，避免与同批其它流的新动作互相覆盖。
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
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''CONTRACT_ARCHIVE_READ'',''CONTRACT_PRECONTRACT_USE'',''STUDENT_REVIEW''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;

-- 五、审计动作：学员审核写 audit.student_event，预合同生成与转正式写 audit.enrollment_event。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='student_event_action_check' AND conrelid='audit.student_event'::regclass;
  ALTER TABLE audit.student_event DROP CONSTRAINT student_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.student_event ADD CONSTRAINT student_event_action_check CHECK ((%s) OR action IN (''STUDENT_REVIEWED''))',
    previous);
END $$;

DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='enrollment_event_action_check' AND conrelid='audit.enrollment_event'::regclass;
  ALTER TABLE audit.enrollment_event DROP CONSTRAINT enrollment_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.enrollment_event ADD CONSTRAINT enrollment_event_action_check CHECK ((%s) OR action IN (''CONTRACT_PRECONTRACT_CREATED'',''CONTRACT_CONVERTED''))',
    previous);
END $$;
