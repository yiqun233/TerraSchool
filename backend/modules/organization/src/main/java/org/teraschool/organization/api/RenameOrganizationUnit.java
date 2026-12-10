package org.teraschool.organization.api;

import java.util.UUID;

/** 版本来自最近读取结果，避免覆盖其他员工已经提交的内容；字段为 null 表示不改。 */
public record RenameOrganizationUnit(
    Long expectedVersion,
    String name,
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
    Boolean clearManagerEmployee) {
  public RenameOrganizationUnit(Long expectedVersion, String name) {
    this(
        expectedVersion, name, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null,
        null, null, null, null);
  }

  public RenameOrganizationUnit(
      Long expectedVersion,
      String name,
      String shortName,
      String address,
      String postalCode,
      String busRoutes) {
    this(
        expectedVersion, name, shortName, address, postalCode, busRoutes, null, null,
        null, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null,
        null, null, null, null);
  }

  public RenameOrganizationUnit(
      Long expectedVersion,
      String name,
      String shortName,
      String address,
      String postalCode,
      String busRoutes,
      String managerName,
      String longitude,
      String latitude,
      String schoolLicenseNumber) {
    this(
        expectedVersion, name, shortName, address, postalCode, busRoutes, managerName, longitude,
        latitude, schoolLicenseNumber, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null,
        null, null, null, null);
  }

  public RenameOrganizationUnit(
      Long expectedVersion,
      String name,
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
      Boolean clearManagerEmployee) {
    this(
        expectedVersion, name, shortName, address, postalCode, busRoutes, managerName, longitude,
        latitude, schoolLicenseNumber, code, null, null, null, null, null, null, null, null, null,
        null, null, null, null, null, contactPhone, managerEmployeeId, clearManagerEmployee);
  }
}
