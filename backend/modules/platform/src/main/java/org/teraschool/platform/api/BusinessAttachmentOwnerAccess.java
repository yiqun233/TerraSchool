package org.teraschool.platform.api;

import java.util.UUID;

/** 各业务模块只暴露附件归属所需的本校记录身份；文件层不直接查询其他模块的业务表。 */
public interface BusinessAttachmentOwnerAccess {
  enum Kind {
    CONTRACT,
    RECEIPT,
    CASH_REFUND,
    SERVICE_FEE_REFUND,
    PERSONNEL
  }

  record Owner(UUID schoolId) {}

  boolean supports(Kind kind);

  /** 调用方须在已绑定当前租户的只读事务内调用；无记录返回 null。 */
  Owner resolve(Kind kind, UUID ownerId);

  /** 需要业务资源自身读写权限的归属类型可在此处追加检查；普通业务域只负责返回学校身份。 */
  default Owner resolve(Kind kind, UUID ownerId, boolean write) {
    return resolve(kind, ownerId);
  }
}
