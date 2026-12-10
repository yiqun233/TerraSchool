-- A15-02 第一段：教室长期有效/指定有效期的持久事实。
--
-- 原字段承接依据（旧库 H_Room）：
--   Is_Forever 表示是否长期，Begin_Date/End_Date 表示起止日期，Is_Valid 是旧有效标记。
--   旧 Begin_Date/End_Date 为整型，空值/哨兵和 Is_Valid 的实际含义须按客户样本核对；本迁移不导入、不回填，
--   也不使用本地时钟把旧日期推断成当前有效期。
-- 当前口径：
--   effective_from/effective_to 都为空 = 长期有效；两者都有且开始不晚于结束 = 包含首尾日的期间。
--   active 仍单独表示启停，与有效期正交；容量、编码、校区和既有课次历史不改写。
-- 存量兼容：
--   V128 及更早已有教室新增两列后均为空，按长期有效继续使用；无需更新旧行。
ALTER TABLE organization.room
  ADD COLUMN effective_from date,
  ADD COLUMN effective_to date,
  ADD CONSTRAINT room_effective_period_check CHECK (
    (effective_from IS NULL AND effective_to IS NULL)
    OR (effective_from IS NOT NULL AND effective_to IS NOT NULL AND effective_from <= effective_to)
  );

COMMENT ON COLUMN organization.room.effective_from IS
  '当前有效期开始日（含）；与 effective_to 同时为空表示长期有效。旧库 Is_Forever/Begin_Date 不作自动回填';
COMMENT ON COLUMN organization.room.effective_to IS
  '当前有效期截止日（含）；与 effective_from 同时为空表示长期有效。旧库 End_Date/Is_Valid 不作自动回填';
