-- 跟进计划：客户级「下次跟进时间」独立于单条跟进记录，便于按时间窗汇总待跟进。
ALTER TABLE admissions.customer ADD COLUMN next_followup_at timestamptz;
COMMENT ON COLUMN admissions.customer.next_followup_at IS '客户计划中的下次跟进时间；由最近一次填写该字段的跟进命令覆盖，空表示不再计划。';

-- 待跟进视图按学校与时间排序，只索引已设置计划的客户。
CREATE INDEX customer_next_followup ON admissions.customer(tenant_id,school_id,next_followup_at)
  WHERE next_followup_at IS NOT NULL;

-- 客户表的更新授权按列授予：跟进命令写计划时间需要显式补这一列。
GRANT UPDATE (next_followup_at) ON admissions.customer TO ts_app;
