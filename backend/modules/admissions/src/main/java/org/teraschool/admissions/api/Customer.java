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
    String customerTypeCode,
    String customerTypeLabel,
    Integer studentStatus,
    String studentStatusLabel,
    String noSignReasonCode,
    String noSignReasonLabel,
    long version,
    String effectiveConsultAt,
    UUID campaignId,
    String campaignName,
    boolean ownedByMe,
    boolean sharedOnly) {

  public Customer {
    studentStatus = studentStatus == null ? 0 : studentStatus;
  }
}
