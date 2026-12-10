-- 招生 B03-04：客户资源批量导入（旧系统 Excel 导入的在线等价能力；旧客户编号映射属 DEC-046 后续任务，本次只做导入、查重与归属）。
-- 批次表记录一次导入的请求幂等键与行数汇总；行表逐行留存创建/重复/非法结论，便于招生主管回看与追责。

CREATE TABLE admissions.customer_import_batch (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  file_name varchar(200),
  total_rows integer NOT NULL CHECK (total_rows BETWEEN 1 AND 500),
  created_rows integer NOT NULL CHECK (created_rows >= 0),
  duplicate_rows integer NOT NULL CHECK (duplicate_rows >= 0),
  invalid_rows integer NOT NULL CHECK (invalid_rows >= 0),
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint)=64),
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id,actor_id,request_id),
  UNIQUE (tenant_id,id),
  CHECK (created_rows+duplicate_rows+invalid_rows=total_rows),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,actor_id) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE admissions.customer_import_batch IS
  '客户批量导入批次；同一账号同一请求号只落一批，换内容重放报冲突。';

CREATE TABLE admissions.customer_import_row (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  batch_id uuid NOT NULL,
  row_no integer NOT NULL CHECK (row_no BETWEEN 1 AND 500),
  name varchar(80),
  phone varchar(40),
  outcome varchar(12) NOT NULL CHECK (outcome IN ('CREATED','DUPLICATE','INVALID')),
  error_code varchar(40),
  message varchar(200),
  customer_id uuid,
  UNIQUE (batch_id,row_no),
  FOREIGN KEY (tenant_id,batch_id) REFERENCES admissions.customer_import_batch(tenant_id,id)
    ON DELETE CASCADE,
  FOREIGN KEY (tenant_id,customer_id) REFERENCES admissions.customer(tenant_id,id)
);
COMMENT ON TABLE admissions.customer_import_row IS
  '客户批量导入逐行结论；CREATED 行关联已建客户，DUPLICATE/INVALID 行只留错误码与中文说明。';

CREATE INDEX customer_import_batch_recent
  ON admissions.customer_import_batch(tenant_id,school_id,created_at DESC);

ALTER TABLE admissions.customer_import_batch ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.customer_import_batch FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.customer_import_batch
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
ALTER TABLE admissions.customer_import_row ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.customer_import_row FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.customer_import_row
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON admissions.customer_import_batch TO ts_app;
GRANT SELECT,INSERT ON admissions.customer_import_row TO ts_app;

-- 新增动作码要同时进入角色授权与账号授权两处 CHECK，否则授权接口无法保存 CUSTOMER_IMPORT。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target,c.conname,pg_get_expr(c.conbin,c.conrelid) AS expression
    FROM pg_constraint c
    WHERE (c.conrelid,c.conname) IN (
      ('identity.role_action'::regclass,'role_action_action_check'),
      ('identity.account_permission'::regclass,'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',rule.target,rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action=''CUSTOMER_IMPORT'')',
      rule.target,rule.conname,rule.expression);
  END LOOP;
END $$;

-- 批次落库写客户审计动作 IMPORTED：批次级事件没有单个客户，但必须携带请求号。
-- 沿用既有约束表达式追加，避免与并行迁移互相覆盖动作清单。
DO $$
DECLARE constraint_row record;
BEGIN
  FOR constraint_row IN
    SELECT conname,pg_get_expr(conbin,conrelid) AS expression
    FROM pg_constraint
    WHERE conrelid='audit.customer_event'::regclass
      AND conname IN ('customer_event_action_check','customer_event_check')
  LOOP
    EXECUTE format('ALTER TABLE audit.customer_event DROP CONSTRAINT %I',constraint_row.conname);
    IF constraint_row.conname='customer_event_action_check' THEN
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR action=''IMPORTED'')',
        constraint_row.conname,constraint_row.expression);
    ELSE
      EXECUTE format(
        'ALTER TABLE audit.customer_event ADD CONSTRAINT %I CHECK ((%s) OR (action=''IMPORTED'' AND customer_id IS NULL AND request_id IS NOT NULL))',
        constraint_row.conname,constraint_row.expression);
    END IF;
  END LOOP;
END $$;
