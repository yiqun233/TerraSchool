-- 第二批 2A 补充：校区批量启停的持久请求身份与逐项成功结果。
--
-- 设计取舍：
-- 1. 请求身份按租户+操作账号+requestId 唯一；同一请求的筛选/所选范围、目标状态和确认数量生成参数指纹，
--    换参数重放直接拒绝，不能借旧请求号执行另一次操作。
-- 2. 第一次解析出的校区范围持久化，后续重试沿用原范围；操作人改筛选或成功项退出筛选都不再重新解析，
--    避免把“响应丢失后的重试”误判成范围变化。
-- 3. 成功项单独记录当时的版本与状态，重放时直接返回历史结果，不再次写入；失败项不落成功记录，重试只续办
--    这些未成功项。每项仍在自己的事务里执行，不把整批合并成一个大事务。
-- 4. 两张表都带租户 RLS；应用只追加请求和成功结果，不更新/删除历史。

CREATE TABLE organization.campus_batch_request (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  mode varchar(16) NOT NULL CHECK (mode IN ('SELECTED','FILTERED')),
  target_active boolean NOT NULL,
  scope_ids uuid[] NOT NULL,
  scope_label varchar(120) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id),
  CHECK (cardinality(scope_ids) <= 500)
);

CREATE TABLE organization.campus_batch_item (
  tenant_id uuid NOT NULL,
  actor_id uuid NOT NULL,
  request_id uuid NOT NULL,
  campus_id uuid NOT NULL,
  version bigint NOT NULL CHECK (version >= 0),
  active boolean NOT NULL,
  completed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tenant_id, actor_id, request_id, campus_id),
  FOREIGN KEY (tenant_id, actor_id, request_id)
    REFERENCES organization.campus_batch_request(tenant_id, actor_id, request_id),
  FOREIGN KEY (tenant_id, campus_id) REFERENCES organization.unit(tenant_id, id)
);

ALTER TABLE organization.campus_batch_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.campus_batch_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.campus_batch_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE organization.campus_batch_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization.campus_batch_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON organization.campus_batch_item
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT ON organization.campus_batch_request TO ts_app;
GRANT SELECT, INSERT ON organization.campus_batch_item TO ts_app;
