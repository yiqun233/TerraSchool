package org.teraschool.admissions.api;

import java.time.LocalDate;
import java.util.UUID;

/** 试听申请：客户与期望时间必填，课程可后补；提交后同事务生成一张试听审批单。 */
public record CreateTrialRequest(
    UUID requestId,
    UUID schoolId,
    UUID customerId,
    UUID trialCourseId,
    LocalDate preferredDate,
    String preferredTimeNote,
    String note) {}
