package org.teraschool.organization.api;

import java.util.UUID;

/**
 * 组织节点。
 *
 * <p>学校与校区共用的 {@code shortName}、{@code code} 已经进入本批；校区档案还带有旧库补齐的工商、许可与合同模板字段。 {@code managerName}
 * 是负责人原姓名快照，{@code managerEmployeeId}/{@code managerEmployeeName} 是可选员工关联。员工停用或改名后原姓名仍保留。
 *
 * <p>{@code parentId} 只对部门有意义：为空表示学校直属部门；校区与部门平行，校区不会返回父级。部门更完整的编码、备注、 负责人和旧库映射字段由 {@link
 * DepartmentView} 提供，避免把所有部门档案塞进学校/校区共用 DTO。
 *
 * <p>{@code displayColor} 是校区展示色（形如 {@code #RRGGBB}），{@code isVirtual} 表示虚拟校区；两者只在校区上有值，学校与部门固定为
 * null/false。
 */
public record OrganizationUnit(
    UUID id,
    UUID schoolId,
    String kind,
    String name,
    long version,
    boolean active,
    String shortName,
    String address,
    String postalCode,
    String busRoutes,
    String managerName,
    String longitude,
    String latitude,
    String schoolLicenseNumber,
    String code,
    String taxpayerName,
    String approvalAuthority,
    String registrationAuthority,
    String phone,
    String fax,
    String schoolLicenseValidFrom,
    String schoolLicenseValidTo,
    String icpRecordNumber,
    String unifiedSocialCreditCode,
    String businessLicenseValidFrom,
    String businessLicenseValidTo,
    String businessHours,
    String district,
    String contractTemplateType,
    String contactPhone,
    UUID managerEmployeeId,
    String managerEmployeeName,
    UUID parentId,
    String displayColor,
    boolean isVirtual) {
  public OrganizationUnit(UUID id, UUID schoolId, String kind, String name, long version) {
    this(
        id, schoolId, kind, name, version, true, null, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
        null, null, null, null, null, false);
  }

  public OrganizationUnit(
      UUID id, UUID schoolId, String kind, String name, long version, boolean active) {
    this(
        id, schoolId, kind, name, version, active, null, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
        null, null, null, null, null, false);
  }

  public OrganizationUnit(
      UUID id,
      UUID schoolId,
      String kind,
      String name,
      long version,
      boolean active,
      String shortName,
      String address,
      String postalCode,
      String busRoutes,
      String managerName,
      String longitude,
      String latitude,
      String schoolLicenseNumber) {
    this(
        id,
        schoolId,
        kind,
        name,
        version,
        active,
        shortName,
        address,
        postalCode,
        busRoutes,
        managerName,
        longitude,
        latitude,
        schoolLicenseNumber,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        false);
  }

  /** 兼容只提供学校/校区字段的既有调用；部门父级由 {@link DepartmentView} 或新构造器提供。 */
  public OrganizationUnit(
      UUID id,
      UUID schoolId,
      String kind,
      String name,
      long version,
      boolean active,
      String shortName,
      String address,
      String postalCode,
      String busRoutes,
      String managerName,
      String longitude,
      String latitude,
      String schoolLicenseNumber,
      String code,
      String contactPhone,
      UUID managerEmployeeId,
      String managerEmployeeName) {
    this(
        id,
        schoolId,
        kind,
        name,
        version,
        active,
        shortName,
        address,
        postalCode,
        busRoutes,
        managerName,
        longitude,
        latitude,
        schoolLicenseNumber,
        code,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        contactPhone,
        managerEmployeeId,
        managerEmployeeName,
        null,
        null,
        false);
  }
}
