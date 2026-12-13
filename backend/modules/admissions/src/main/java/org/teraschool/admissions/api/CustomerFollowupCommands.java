package org.teraschool.admissions.api;

import java.util.UUID;

public interface CustomerFollowupCommands {
  record FollowupCreate(
      UUID requestId,
      String content,
      String occurredOn,
      String nextContactOn,
      String contactOutcome,
      Integer durationSeconds,
      String nextFollowupAt) {
    /** 不携带计划信息的便捷构造：按“清除下次跟进时间”处理。 */
    public FollowupCreate(
        UUID requestId,
        String content,
        String occurredOn,
        String nextContactOn,
        String contactOutcome,
        Integer durationSeconds) {
      this(requestId, content, occurredOn, nextContactOn, contactOutcome, durationSeconds, null);
    }

    public FollowupCreate(UUID requestId, String content, String occurredOn, String nextContactOn) {
      this(requestId, content, occurredOn, nextContactOn, "NOTE_ONLY", null, null);
    }
  }

  /**
   * 由服务记录的“续费意愿转跟进”调用：先按学员解析已关联客户，再创建跟进。
   *
   * <p>调用方必须已经校验 RENEWAL_INTENT_WRITE；本方法只复核学员—客户关联与客户所属学校的读取范围， 不重复客户维护权限。
   */
  record StudentFollowupCreate(
      UUID requestId,
      UUID studentId,
      String content,
      String occurredOn,
      String nextContactOn,
      String contactOutcome,
      Integer durationSeconds,
      String nextFollowupAt) {
    public FollowupCreate followup() {
      return new FollowupCreate(
          requestId,
          content,
          occurredOn,
          nextContactOn,
          contactOutcome,
          durationSeconds,
          nextFollowupAt);
    }
  }

  CustomerFollowupQueries.Followup create(UUID customerId, FollowupCreate command);

  CustomerFollowupQueries.Followup createForStudent(StudentFollowupCreate command);
}
