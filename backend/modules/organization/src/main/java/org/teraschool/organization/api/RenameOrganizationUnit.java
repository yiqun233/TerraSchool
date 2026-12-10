package org.teraschool.organization.api;

import java.util.UUID;

/** 版本来自最近读取结果，避免覆盖其他员工已经提交的名称。 */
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
    String contactPhone,
    UUID managerEmployeeId,
    Boolean clearManagerEmployee) {
  public RenameOrganizationUnit(Long expectedVersion, String name) {
    this(expectedVersion, name, null, null, null, null);
  }

  public RenameOrganizationUnit(
      Long expectedVersion,
      String name,
      String shortName,
      String address,
      String postalCode,
      String busRoutes) {
    this(expectedVersion, name, shortName, address, postalCode, busRoutes, null, null, null, null);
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
        expectedVersion,
        name,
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
        null);
  }
}
