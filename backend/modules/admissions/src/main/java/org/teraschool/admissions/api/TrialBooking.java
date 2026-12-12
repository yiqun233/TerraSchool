package org.teraschool.admissions.api;

import java.util.UUID;

/**
 * 试听预约视图。
 *
 * <p>scheduledAt 与 checkedInAt 都是带偏移的 ISO 时间串（Asia/Shanghai 归一后输出）；advisorName 由组织模块解析，查不到时为 null。
 *
 * <p>checkedInAt/checkedInBy 只在到课签到时写入，爽约与取消保持为空；outcomeNote 保存签到或爽约时填写的结果备注。 是否已转化由 enrollmentId
 * 是否为空表示，转化仍走既有转报名接口。
 */
public record TrialBooking(
    UUID id,
    UUID schoolId,
    UUID customerId,
    String customerName,
    long customerVersion,
    UUID trialCourseId,
    String courseName,
    String scheduledAt,
    UUID advisorId,
    String advisorName,
    String status,
    String resultNote,
    String checkedInAt,
    UUID checkedInBy,
    String outcomeNote,
    UUID enrollmentId,
    long version) {}
