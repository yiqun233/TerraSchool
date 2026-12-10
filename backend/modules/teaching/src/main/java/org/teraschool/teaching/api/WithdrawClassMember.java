package org.teraschool.teaching.api;

import java.util.UUID;

/** 退班仅结束指定班级关系；配置原因用稳定代码提交并由服务端把当时名称固化到 reason。 */
public record WithdrawClassMember(
    UUID requestId, UUID classId, UUID approvalId, String reason, String reasonCode) {
  public WithdrawClassMember(UUID requestId, UUID classId, UUID approvalId, String reason) {
    this(requestId, classId, approvalId, reason, null);
  }
}
