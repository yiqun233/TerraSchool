-- 通勤分钟上限统一为一天（1440）：旧系统允许 1440，勾选“超过一天”存 2000，这里不再保留特例。
UPDATE organization.campus_distance SET minutes = 1440 WHERE minutes > 1440;
-- 分钟 0 等价于未配置，库里不留这种行。
DELETE FROM organization.campus_distance WHERE minutes = 0;

ALTER TABLE organization.campus_distance
  DROP CONSTRAINT IF EXISTS campus_distance_minutes_range;
ALTER TABLE organization.campus_distance
  ADD CONSTRAINT campus_distance_minutes_range CHECK (minutes BETWEEN 1 AND 1440);