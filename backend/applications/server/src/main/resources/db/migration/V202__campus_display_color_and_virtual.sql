-- 校区展示色与虚拟校区（旧库 H_Area.Color、H_Area.Is_Virtual）。
--
-- 设计取舍：
-- 1. display_color 存 #RRGGBB 文本，NULL 表示未配置；颜色格式由应用层校验，库里只约束非空长度，
--    避免把颜色取值规则写进数据库而难以演进。
-- 2. is_virtual 默认 false；虚拟校区只改变展示与统计口径，不改变校区状态机、资源归属或价格范围。
-- 3. 两列都只对校区生效，学校与部门必须保持 NULL/false，和既有的校区档案列同一约束口径。
ALTER TABLE organization.unit
  ADD COLUMN display_color varchar(20),
  ADD COLUMN is_virtual boolean NOT NULL DEFAULT false;

ALTER TABLE organization.unit
  ADD CONSTRAINT unit_campus_display_color_only
    CHECK (kind = 'CAMPUS' OR display_color IS NULL),
  ADD CONSTRAINT unit_campus_is_virtual_only
    CHECK (kind = 'CAMPUS' OR NOT is_virtual),
  ADD CONSTRAINT unit_campus_display_color_length
    CHECK (display_color IS NULL OR length(display_color) BETWEEN 1 AND 20);

GRANT UPDATE(display_color, is_virtual) ON organization.unit TO ts_app;
