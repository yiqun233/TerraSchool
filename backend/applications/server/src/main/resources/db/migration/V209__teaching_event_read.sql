-- 课次处理轨迹需要读取审计动作（创建、发布、改派、关闭、班级级变更等），补只读授权。
-- 照 V194 给 audit.customer_event 加 SELECT 的先例：只加授权，不动表结构、RLS 与策略。
GRANT SELECT ON audit.teaching_event TO ts_app;
