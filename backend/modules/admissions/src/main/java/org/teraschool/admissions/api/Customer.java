package org.teraschool.admissions.api;

import java.util.UUID;

/** 列表只返回脱敏电话；effectiveConsultAt 为空表示尚未产生有效咨询。 */
public record Customer(
    UUID id,
    UUID schoolId,
    String name,
    String maskedPhone,
    UUID channelId,
    UUID sourceCategoryId,
    String sourceCategoryName,
    long version,
    String effectiveConsultAt) {

  public Customer(
      UUID id, UUID schoolId, String name, String maskedPhone, UUID channelId, long version) {
    this(id, schoolId, name, maskedPhone, channelId, null, null, version, null);
  }
}
