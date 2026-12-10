package org.teraschool.admissions.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 客户类型、签约与在读状态及其可选项。 */
public record CustomerProfileView(
    UUID customerId,
    long version,
    String customerTypeCode,
    String customerTypeLabel,
    Integer studentStatus,
    String studentStatusLabel,
    String noSignReasonCode,
    String noSignReasonLabel,
    Instant changedAt,
    UUID changedBy,
    String changedByName,
    List<DictionaryOption> types,
    List<DictionaryOption> noSignReasons,
    List<StatusOption> statuses) {

  public CustomerProfileView {
    types = types == null ? List.of() : List.copyOf(types);
    noSignReasons = noSignReasons == null ? List.of() : List.copyOf(noSignReasons);
    statuses = statuses == null ? List.of() : List.copyOf(statuses);
  }
}
