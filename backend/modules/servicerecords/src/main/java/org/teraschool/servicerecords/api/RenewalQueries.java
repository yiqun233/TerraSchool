package org.teraschool.servicerecords.api;

import java.util.List;
import java.util.UUID;

/** 续费意愿的读取契约。 */
public interface RenewalQueries {
  record RenewalView(
      UUID id,
      UUID schoolId,
      UUID studentId,
      String studentNo,
      String studentName,
      String level,
      String intendedCourse,
      String expectedRenewalOn,
      String note,
      String status,
      UUID createdBy,
      String createdByName,
      String createdAt,
      UUID handoffCustomerId,
      UUID handoffFollowupId,
      String handoffAt,
      long version) {}

  record RenewalPage(List<RenewalView> items, int page, int size, long total) {}

  RenewalPage list(
      UUID schoolId,
      UUID studentId,
      String status,
      String level,
      String dueBefore,
      int page,
      int size);

  RenewalView get(UUID intentId);
}
