package org.teraschool.enrollment.api;

import java.util.UUID;

/** 报名成立时固化的服务费项目及当前可退额。 */
public record ServiceFeeItemView(
    UUID id,
    String name,
    String amount,
    String refundable,
    String refundPolicy,
    UUID policyVersion) {
  public ServiceFeeItemView(UUID id, String name, String amount, String refundable) {
    this(id, name, amount, refundable, "LEGACY", null);
  }
}
