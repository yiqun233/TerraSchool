package org.teraschool.server;

import java.util.UUID;
import org.teraschool.admissions.api.TrialBooking;

/** 试听转报名结果：更新后的预约（状态 CONVERTED 且带报名关联）+ 新学员与报名标识。 */
public record TrialConversionResult(
    TrialBooking booking, UUID studentId, UUID enrollmentId, String enrollmentNo) {}
