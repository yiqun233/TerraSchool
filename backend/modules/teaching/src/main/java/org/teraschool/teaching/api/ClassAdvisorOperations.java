package org.teraschool.teaching.api;

import java.util.UUID;

/** 班级学习顾问分派：把班级负责人指派给某个学习顾问，动作码 ADVISOR_ASSIGN。 */
public interface ClassAdvisorOperations {
  /**
   * 分派结果。
   *
   * <p>同号请求重放返回同一版本与负责人；版本不一致、负责人非本校在职员工或班级已关闭时拒绝。
   */
  record AssignClassAdvisor(
      UUID requestId, Long expectedVersion, UUID advisorAccountId, String reason) {}

  record ClassAdvisorView(UUID classId, UUID advisorAccountId, long version) {}

  ClassAdvisorView assignAdvisor(UUID classId, AssignClassAdvisor command);
}
