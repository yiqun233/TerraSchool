package org.teraschool.organization.api;

import java.util.UUID;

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
    UUID areaGroupId) {
  public OrganizationUnit(UUID id, UUID schoolId, String kind, String name, long version) {
    this(id, schoolId, kind, name, version, true);
  }

  public OrganizationUnit(
      UUID id, UUID schoolId, String kind, String name, long version, boolean active) {
    this(id, schoolId, kind, name, version, true, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
  }
}
