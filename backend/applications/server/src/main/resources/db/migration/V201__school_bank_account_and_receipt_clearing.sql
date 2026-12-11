-- E09-01 学校银行账号目录与收款清账。
-- 1. funds.school_bank_account：同校账号唯一、同校唯一默认、仅 CNY；
-- 2. funds.receipt 增加银行账号、银行流水号、到账日期、清账日期；
-- 3. 幂等 kind、资金审计动作与身份权限动作 CHECK 扩容。

CREATE TABLE funds.school_bank_account (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  school_kind varchar(16) NOT NULL DEFAULT 'SCHOOL' CHECK (school_kind = 'SCHOOL'),
  account_name varchar(100) NOT NULL,
  bank_name varchar(100) NOT NULL,
  branch_name varchar(120),
  account_number varchar(40) NOT NULL,
  currency char(3) NOT NULL DEFAULT 'CNY' CHECK (currency = 'CNY'),
  is_default boolean NOT NULL DEFAULT false,
  status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'INACTIVE')),
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT school_bank_account_tenant_id_id_key UNIQUE (tenant_id, id),
  CONSTRAINT school_bank_account_school_fk FOREIGN KEY (tenant_id, school_id, school_kind)
    REFERENCES organization.unit (tenant_id, id, kind)
);

COMMENT ON TABLE funds.school_bank_account IS '学校收款银行账号目录';
COMMENT ON COLUMN funds.school_bank_account.account_name IS '开户名';
COMMENT ON COLUMN funds.school_bank_account.is_default IS '同校唯一默认账号';
COMMENT ON COLUMN funds.school_bank_account.status IS 'ACTIVE 可用于收款；INACTIVE 停用后不可再选';

CREATE UNIQUE INDEX school_bank_account_number_key
    ON funds.school_bank_account (tenant_id, school_id, account_number);
CREATE UNIQUE INDEX school_bank_account_default_key
    ON funds.school_bank_account (tenant_id, school_id) WHERE is_default;
CREATE INDEX school_bank_account_school_idx
    ON funds.school_bank_account (tenant_id, school_id, status, id);

ALTER TABLE funds.school_bank_account ENABLE ROW LEVEL SECURITY;
ALTER TABLE funds.school_bank_account FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON funds.school_bank_account
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT USAGE ON SCHEMA funds TO ts_app;
GRANT SELECT, INSERT, UPDATE ON funds.school_bank_account TO ts_app;

ALTER TABLE funds.receipt
  ADD COLUMN bank_account_id uuid,
  ADD COLUMN bank_reference varchar(64),
  ADD COLUMN value_date date,
  ADD COLUMN cleared_on date;

ALTER TABLE funds.receipt
  ADD CONSTRAINT receipt_bank_account_fk FOREIGN KEY (tenant_id, bank_account_id)
    REFERENCES funds.school_bank_account (tenant_id, id);

CREATE INDEX receipt_bank_account_idx
    ON funds.receipt (tenant_id, bank_account_id) WHERE bank_account_id IS NOT NULL;
CREATE INDEX receipt_cleared_idx
    ON funds.receipt (tenant_id, school_id, cleared_on) WHERE cleared_on IS NOT NULL;

COMMENT ON COLUMN funds.receipt.bank_account_id IS 'BANK 收款的学校银行账号';
COMMENT ON COLUMN funds.receipt.bank_reference IS '银行流水号，清账时登记';
COMMENT ON COLUMN funds.receipt.value_date IS '银行到账日期';
COMMENT ON COLUMN funds.receipt.cleared_on IS '清账日期；空表示未清账';

-- 幂等请求 kind 扩容。
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
   WHERE conname = 'creation_request_kind_check'
     AND conrelid = 'funds.creation_request'::regclass;
  ALTER TABLE funds.creation_request DROP CONSTRAINT creation_request_kind_check;
  EXECUTE format(
      'ALTER TABLE funds.creation_request ADD CONSTRAINT creation_request_kind_check CHECK ((%s) OR kind IN (''BANK_ACCOUNT'', ''RECEIPT_CLEAR''))',
      previous);
END $$;

-- 资金审计动作扩容。
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
   WHERE conname = 'funds_event_action_check'
     AND conrelid = 'audit.funds_event'::regclass;
  ALTER TABLE audit.funds_event DROP CONSTRAINT funds_event_action_check;
  EXECUTE format(
      'ALTER TABLE audit.funds_event ADD CONSTRAINT funds_event_action_check CHECK ((%s) OR action IN (''BANK_ACCOUNT_CREATED'', ''BANK_ACCOUNT_UPDATED'', ''BANK_ACCOUNT_DEFAULT_CHANGED'', ''RECEIPT_CLEARED''))',
      previous);
END $$;

-- 权限动作校验扩容（角色模板与账号授权两张表）。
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
        'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''BANK_ACCOUNT_READ'', ''BANK_ACCOUNT_MAINTAIN''))',
        rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
