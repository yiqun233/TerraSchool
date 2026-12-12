-- M10-01 统一审计查询与 M01-01/M08-01 字段级变更明细：
-- 1) 客户/学员审计表补“变更字段前后值”列（jsonb，只存发生变化的字段）；
-- 2) 统一审计查询需要跨域读取审计表，补只读授权与按学校/时间的索引；
-- 3) 审计中心导出留痕表 audit.query_event，记录“谁在什么时间导出了哪个业务域”。

-- 变更明细只存发生变化字段的前后值；手机号、证件号等敏感值由查询接口按 CUSTOMER_PHONE_READ
-- 与学员敏感范围决定是否返回明文，脱敏判断不落在写入侧，避免历史数据被改写。
ALTER TABLE audit.customer_event ADD COLUMN change_detail jsonb;
COMMENT ON COLUMN audit.customer_event.change_detail IS
  '客户资料变更的字段级前后值（仅发生变化的字段）；手机号等敏感值在查询侧按权限脱敏。';

ALTER TABLE audit.student_event ADD COLUMN detail jsonb;
COMMENT ON COLUMN audit.student_event.detail IS
  '学员档案变更的字段级前后值（仅发生变化的字段）；证件号/手机号在查询侧按权限脱敏。';

-- DEC-037：联系方式查看与验重审计保留 3 年，本期只提供查询与索引，不做自动清理任务。
COMMENT ON TABLE audit.customer_event IS
  '客户变更与联系方式查看审计；PHONE_VIEWED/DUPLICATE_DETECTED 按 DEC-037 保留 3 年，不返回电话正文以外的明文。';

-- 只加读授权，不动表结构、RLS 与策略（照 V194/V209 先例）。
GRANT SELECT ON audit.student_event TO ts_app;
GRANT SELECT ON audit.enrollment_event TO ts_app;
GRANT SELECT ON audit.funds_event TO ts_app;
GRANT SELECT ON audit.approval_event TO ts_app;
GRANT SELECT ON audit.period_event TO ts_app;
GRANT SELECT ON audit.business_event TO ts_app;
GRANT SELECT ON audit.authorization_event TO ts_app;
GRANT SELECT ON audit.account_lifecycle_event TO ts_app;
GRANT SELECT ON audit.trial_event TO ts_app;

-- 统一审计查询按“租户 + 学校 + 时间窗口”取一页，索引列与查询条件保持一致。
CREATE INDEX student_event_query ON audit.student_event (tenant_id, school_id, happened_at DESC, id DESC);
CREATE INDEX enrollment_event_query ON audit.enrollment_event (tenant_id, school_id, happened_at DESC, id DESC);
CREATE INDEX funds_event_query ON audit.funds_event (tenant_id, school_id, happened_at DESC, id DESC);
CREATE INDEX approval_event_query ON audit.approval_event (tenant_id, school_id, happened_at DESC, id DESC);
CREATE INDEX period_event_query ON audit.period_event (tenant_id, school_id, happened_at DESC, id DESC);
CREATE INDEX business_event_query ON audit.business_event (tenant_id, school_id, happened_at DESC, id DESC);
CREATE INDEX authorization_event_query ON audit.authorization_event (tenant_id, happened_at DESC, id DESC);
CREATE INDEX account_lifecycle_event_query ON audit.account_lifecycle_event (tenant_id, happened_at DESC, id DESC);
CREATE INDEX trial_event_query ON audit.trial_event (tenant_id, school_id, happened_at DESC, id DESC);

-- 课次操作日志按课次（resource_id）取一条时间线，单列索引避免整表扫描。
CREATE INDEX teaching_event_resource ON audit.teaching_event (tenant_id, resource_id, happened_at DESC, id DESC);
CREATE INDEX customer_event_customer ON audit.customer_event (tenant_id, customer_id, happened_at DESC, id DESC);

-- 审计导出留痕：审计中心每次导出写一条，供管理员回看“谁导出了什么范围”。
CREATE TABLE audit.query_event (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  actor_id uuid NOT NULL,
  -- 按单所学校导出时记录学校；跨学校导出留空。
  school_id uuid,
  action varchar(40) NOT NULL CHECK (action IN ('AUDIT_EXPORTED')),
  domain varchar(24),
  row_count integer NOT NULL DEFAULT 0 CHECK (row_count >= 0),
  range_from timestamptz,
  range_to timestamptz,
  trace_id uuid NOT NULL,
  happened_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE audit.query_event IS
  '审计中心导出留痕：动作、业务域、行数与查询区间；只追加，不保存被导出的内容。';
ALTER TABLE audit.query_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.query_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON audit.query_event
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON audit.query_event TO ts_app;
CREATE INDEX query_event_school ON audit.query_event (tenant_id, school_id, happened_at DESC, id DESC);
