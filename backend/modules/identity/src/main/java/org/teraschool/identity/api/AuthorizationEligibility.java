package org.teraschool.identity.api;

import java.util.UUID;

/** 供业务模块在配置指定审批人时，按身份模块的权威算法核验账号的学校动作权限。 */
public interface AuthorizationEligibility {
  boolean hasActionAtSchool(UUID accountId, String action, UUID schoolId);
}
