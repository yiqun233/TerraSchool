package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/** 学校主体档案、城市大区展示和启停状态。 */
public interface SchoolManagement {
  record CreateSchool(UUID requestId, String name) {}

  /**
   * 学校档案。
   *
   * <p>{@code k12} 为 null 表示未维护，不能当作 false；{@code cityMaintained=false} 表示只保留了旧城市原值、 尚未关联租户城市字典，此时
   * {@code largeZoneName} 也为 null。停用城市仍返回原名称和大区。
   */
  record SchoolView(
      UUID id,
      String name,
      boolean active,
      long version,
      String code,
      String shortName,
      String fullName,
      String city,
      String cityCode,
      boolean cityMaintained,
      String cityName,
      String largeZoneCode,
      String largeZoneName,
      boolean cityActive,
      String schoolmaster,
      Boolean k12,
      String legacyCodeB) {
    public SchoolView(UUID id, String name, boolean active, long version) {
      this(
          id, name, active, version, null, null, null, null, null, false, null, null, null, true,
          null, null, null);
    }
  }

  /**
   * 档案更新：名称仍必填；其他字段 null 表示不修改，空串表示清空。
   *
   * <p>{@code k12} 使用 TRUE/FALSE/UNKNOWN 三态，UNKNOWN 显式恢复为未维护；不能用普通 Boolean 的缺省值 把旧数据一律写成
   * false。状态启停走独立动作，避免“保存档案”顺手复活已停用子项。
   */
  record UpdateSchool(
      Long expectedVersion,
      String name,
      Boolean active,
      String code,
      String shortName,
      String fullName,
      String city,
      String cityCode,
      String schoolmaster,
      String k12,
      String legacyCodeB) {
    public UpdateSchool(Long expectedVersion, String name, Boolean active) {
      this(expectedVersion, name, active, null, null, null, null, null, null, null, null);
    }
  }

  /** 独立状态动作；expectedVersion 防止覆盖同时发生的档案修改。 */
  record UpdateSchoolStatus(Long expectedVersion, Boolean active) {}

  record Blockers(List<OrganizationStateCheck.Blocker> items) {
    public Blockers {
      items = List.copyOf(items);
    }
  }

  boolean canCreate();

  OrganizationUnit createSchool(CreateSchool input);

  SchoolView getSchool(UUID id);

  SchoolView updateSchool(UUID id, UpdateSchool input);

  /** 停用前预览：只返回当前账号可维护学校的未结事项。 */
  Blockers blockers(UUID id);

  /** 停用/恢复学校；停用前在同一机构锁内复检阻断，恢复不改变校区和账号状态。 */
  SchoolView updateStatus(UUID id, UpdateSchoolStatus input);
}
