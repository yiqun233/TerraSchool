-- 资金 E12-01 发票登记、E04-01 收款审核台与审核日期更正。
-- 发票与收款分账：一笔发票可关联多笔已确认收款，关联金额合计必须等于发票金额；
-- 红冲不修改原票金额，而是新增一张负数红字票并回写原票状态。
CREATE TABLE funds.invoice (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(20) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind='SCHOOL'),
  title_type varchar(16) NOT NULL CHECK (title_type IN ('PERSON','COMPANY')),
  title varchar(200) NOT NULL CHECK (length(btrim(title)) > 0),
  tax_number varchar(64),
  bank_name varchar(200),
  bank_account varchar(64),
  address_phone varchar(300),
  invoice_number varchar(64),
  issued_on date,
  -- 正常发票为正数，红字票为负数；正负由是否红冲决定，不允许绕过。
  amount numeric(14,2) NOT NULL CHECK (
    (red_flush_of IS NULL AND amount > 0) OR (red_flush_of IS NOT NULL AND amount < 0)),
  status varchar(16) NOT NULL DEFAULT 'NOT_ISSUED'
    CHECK (status IN ('NOT_ISSUED','ISSUED','VOIDED','RED_FLUSHED')),
  -- 作废与红冲都必须填写原因，共用一列保留可追溯的说明。
  void_reason varchar(500),
  red_flush_of uuid,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version integer NOT NULL DEFAULT 0 CHECK (version >= 0),
  UNIQUE (tenant_id,id),
  CHECK (title_type <> 'COMPANY' OR (tax_number IS NOT NULL AND length(btrim(tax_number)) > 0)),
  CHECK (status = 'NOT_ISSUED' OR (invoice_number IS NOT NULL AND issued_on IS NOT NULL)),
  CHECK (status NOT IN ('VOIDED','RED_FLUSHED')
    OR (void_reason IS NOT NULL AND length(btrim(void_reason)) > 0)),
  FOREIGN KEY (tenant_id,school_id,school_kind) REFERENCES organization.unit(tenant_id,id,kind),
  FOREIGN KEY (tenant_id,red_flush_of) REFERENCES funds.invoice(tenant_id,id)
);
COMMENT ON TABLE funds.invoice IS '发票登记：NOT_ISSUED 已登记待开票、ISSUED 已开、VOIDED 已作废、RED_FLUSHED 已红冲；红字票以负数金额和 red_flush_of 关联原票。';
CREATE UNIQUE INDEX invoice_number_unique ON funds.invoice(tenant_id,invoice_number)
  WHERE invoice_number IS NOT NULL;
CREATE UNIQUE INDEX invoice_red_flush_unique ON funds.invoice(tenant_id,red_flush_of)
  WHERE red_flush_of IS NOT NULL;
CREATE INDEX invoice_list ON funds.invoice(tenant_id,school_id,issued_on DESC,id);

CREATE TABLE funds.invoice_receipt (
  tenant_id uuid NOT NULL,
  invoice_id uuid NOT NULL,
  receipt_id uuid NOT NULL,
  amount numeric(14,2) NOT NULL CHECK (amount > 0),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (invoice_id,receipt_id),
  FOREIGN KEY (tenant_id,invoice_id) REFERENCES funds.invoice(tenant_id,id),
  FOREIGN KEY (tenant_id,receipt_id) REFERENCES funds.receipt(tenant_id,id)
);
COMMENT ON TABLE funds.invoice_receipt IS '发票与收款关联：一笔发票可关联多笔已确认收款，金额为关联时的收款金额快照。';
CREATE INDEX invoice_receipt_receipt ON funds.invoice_receipt(tenant_id,receipt_id);

CREATE TABLE funds.invoice_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  kind varchar(20) NOT NULL
    CHECK (kind IN ('INVOICE','INVOICE_UPDATE','INVOICE_VOID','INVOICE_RED_FLUSH')),
  resource_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,actor_id,request_id)
);
COMMENT ON TABLE funds.invoice_request IS '发票写入的请求身份：同 request_id 且指纹相同返回原结果，指纹不同返回 409。';

CREATE TABLE funds.receipt_review_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  kind varchar(20) NOT NULL CHECK (kind IN ('RECEIPT_REVIEW_BATCH','RECEIPT_REVIEW_DATE')),
  resource_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id,actor_id,request_id)
);
COMMENT ON TABLE funds.receipt_review_request IS '收款审核写入的请求身份：批量确认与审核日期更正共用。';

-- 审核日期可更正（DEC-036）：只改审核日期，不重建审核记录；前值/后值与原因写审计。
ALTER TABLE funds.receipt_review ADD COLUMN reviewed_on date;
-- funds.receipt_review 是 FORCE ROW LEVEL SECURITY：迁移连接没有 app.tenant_id，策略对表 owner
-- 同样过滤，回填写入会命中 0 行。回填期间临时关闭 FORCE，结束后立即恢复（同 V113/V114/V115）。
ALTER TABLE funds.receipt_review NO FORCE ROW LEVEL SECURITY;

UPDATE funds.receipt_review
  SET reviewed_on = (reviewed_at AT TIME ZONE 'Asia/Shanghai')::date
  WHERE reviewed_on IS NULL;

ALTER TABLE funds.receipt_review FORCE ROW LEVEL SECURITY;
ALTER TABLE funds.receipt_review
  ALTER COLUMN reviewed_on SET DEFAULT ((CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Shanghai')::date);
ALTER TABLE funds.receipt_review ALTER COLUMN reviewed_on SET NOT NULL;
-- 审核日期更正需要更新既有审核行；V109 只授予了 SELECT/INSERT。
GRANT UPDATE ON funds.receipt_review TO ts_app;

ALTER TABLE funds.invoice ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.invoice FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.invoice
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,UPDATE ON funds.invoice TO ts_app;

ALTER TABLE funds.invoice_receipt ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.invoice_receipt FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.invoice_receipt
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,DELETE ON funds.invoice_receipt TO ts_app;

ALTER TABLE funds.invoice_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.invoice_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.invoice_request
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.invoice_request TO ts_app;

ALTER TABLE funds.receipt_review_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.receipt_review_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.receipt_review_request
  USING (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON funds.receipt_review_request TO ts_app;

-- 审批动作清单沿用读旧表达式追加的方式，避免重建整条清单漏掉历史动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conname, pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE c.conrelid = 'audit.funds_event'::regclass AND c.conname = 'funds_event_action_check'
  LOOP
    EXECUTE format('ALTER TABLE audit.funds_event DROP CONSTRAINT %I', rule.conname);
    EXECUTE format('ALTER TABLE audit.funds_event ADD CONSTRAINT %I CHECK ((%s) OR action IN (''INVOICE_CREATED'',''INVOICE_UPDATED'',''INVOICE_VOIDED'',''INVOICE_RED_FLUSHED'',''RECEIPT_REVIEWED'',''RECEIPT_REVIEW_DATE_CORRECTED'',''RECEIPT_REVIEWS_EXPORTED'',''COLLECTION_SUMMARY_EXPORTED''))', rule.conname, rule.expression);
  END LOOP;
END $$;

-- 权限动作清单同样追加，保留旧角色与账号上的授权。
DO $$
DECLARE target text;
DECLARE check_name text;
DECLARE allowed text;
BEGIN
  FOREACH target IN ARRAY ARRAY['role_action','account_permission'] LOOP
    check_name := target || '_action_check';
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT allowed
    FROM pg_constraint WHERE conname = check_name
      AND conrelid = to_regclass('identity.' || target);
    EXECUTE format('ALTER TABLE identity.%I DROP CONSTRAINT %I', target, check_name);
    EXECUTE format('ALTER TABLE identity.%I ADD CONSTRAINT %I CHECK ((%s) OR action IN
      (''INVOICE_READ'',''INVOICE_MAINTAIN'',''RECEIPT_REVIEW_DATE_CORRECT''))',
      target, check_name, allowed);
  END LOOP;
END $$;
