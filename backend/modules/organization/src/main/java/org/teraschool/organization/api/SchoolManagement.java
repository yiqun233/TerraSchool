package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/** 学校主体档案、城市大区展示和启停状态。 */
public interface SchoolManagement {
  /**
   * 开通学校请求。
   *
   * <p>{@code code} 可在建校时直接填写，留空表示编码未维护、之后在学校档案里补录；租户内已占用时返回 {@code SCHOOL_CODE_EXISTS}。
   */
  record CreateSchool(UUID requestId, String name, String code) {
    /** 不带编码建校。 */
    public CreateSchool(UUID requestId, String name) {
      this(requestId, name, null);
    }
  }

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
      String legacyCodeB,
      String updatedBy,
      String updatedAt) {
    public SchoolView(UUID id, String name, boolean active, long version) {
      this(
          id, name, active, version, null, null, null, null, null, false, null, null, null, true,
          null, null, null, null, null);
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

  /**
   * 删除阻断明细：分类、稳定原因码、面向操作人的摘要和计数。
   *
   * <p>只列非零项；列表为空即“可以删除”。删除阻断不复用启停阻断，因为停用允许存在在读学员， 而删除要求没有任何业务数据。
   */
  record DeletionBlocker(String category, String code, String summary, long count) {}

  /** 删除前预览：可删性、当前版本、学校名称与阻断明细；列表为空时 deletable 为 true。 */
  record DeletionPreview(
      boolean deletable, long version, String name, List<DeletionBlocker> blockers) {
    public DeletionPreview {
      blockers = List.copyOf(blockers);
    }
  }

  /** 删除请求：原因必填，expectedVersion 防止覆盖并发修改。 */
  record DeleteSchool(Long expectedVersion, String reason) {}

  /** 恢复请求：expectedVersion 取回收站条目上的版本。 */
  record RestoreSchool(Long expectedVersion) {}

  /** 回收站条目；只含已删除学校，恢复需要该版本号。 */
  record DeletedSchool(
      UUID id,
      String name,
      String code,
      String deleteReason,
      java.time.OffsetDateTime deletedAt,
      long version) {}

  /** 回收站响应：显式 items 字段，避免前端把空数组当异常。 */
  record DeletedSchools(List<DeletedSchool> items) {
    public DeletedSchools {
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

  /** 删除前预览：学校仍存在时返回各业务对象计数，有任一条即不可删。 */
  DeletionPreview deletionPreview(UUID id);

  /** 删除误建且无业务数据的学校：软删除，已删除再删直接返回当前视图。 */
  SchoolView deleteSchool(UUID id, DeleteSchool input);

  /** 恢复已删除学校：清空删除标记，未删除再恢复直接返回当前视图。 */
  SchoolView restoreSchool(UUID id, RestoreSchool input);

  /** 回收站：当前账号可维护的已删除学校，按删除时间倒序。 */
  List<DeletedSchool> deletedSchools();
}
