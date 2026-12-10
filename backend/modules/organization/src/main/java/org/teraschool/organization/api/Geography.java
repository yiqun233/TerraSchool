package org.teraschool.organization.api;

import java.util.List;

/**
 * 租户级城市/大区最小字典。
 *
 * <p>本批只服务学校档案的“城市—大区”展示和选择：城市 code 是稳定业务代码，名称可改；大区码/名称随城市保存。 它不是通用配置平台，也不承担校区分组；校区分组仍由 A05-01
 * 的独立业务承接。
 */
public interface Geography {
  /**
   * 城市视图。
   *
   * <p>{@code active=false} 的历史城市仍会返回给学校档案展示，但不再作为新关联的默认选项。
   */
  record CityView(
      String code,
      String name,
      String provinceCode,
      String provinceName,
      String largeZoneCode,
      String largeZoneName,
      boolean active,
      long version) {}

  /**
   * 新增或更新城市。
   *
   * <p>{@code expectedVersion} 为 null 表示新增；已有城市必须带读取到的版本。code 创建后不可改。
   */
  record UpdateCity(
      Long expectedVersion,
      String code,
      String name,
      String provinceCode,
      String provinceName,
      String largeZoneCode,
      String largeZoneName,
      Boolean active) {}

  List<CityView> cities(boolean includeInactive);

  CityView updateCity(UpdateCity input);

  /** 用于学校档案写入时确认城市关联是否可用；返回 null 表示不存在。 */
  CityView city(String code);
}
