-- 重复录入例外审计查询需要读取审计表，补只读授权与按学校时间的索引。
GRANT SELECT ON audit.customer_event TO ts_app;

CREATE INDEX customer_event_duplicate_lookup
 ON audit.customer_event (tenant_id, school_id, action, happened_at DESC);
