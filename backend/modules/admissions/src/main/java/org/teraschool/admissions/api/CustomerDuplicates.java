package org.teraschool.admissions.api;

import java.util.UUID;

/** 客户手机号判重：只返回命中范围枚举，不返回对方客户身份。 */
public interface CustomerDuplicates {
  record DuplicateCheck(DuplicateScope scope) {}

  /** 按学校与手机号判重；调用方须在该学校具备客户维护与完整电话查看权限。 */
  DuplicateCheck check(UUID schoolId, String phone);
}
