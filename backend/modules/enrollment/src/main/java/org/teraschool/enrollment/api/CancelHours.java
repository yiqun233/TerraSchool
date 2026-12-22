package org.teraschool.enrollment.api;

import java.util.UUID;

/** 资金域已核价的退课指令。 */
public record CancelHours(
    String hours,
    String reason,
    UUID curriculumId,
    String amount,
    java.math.BigDecimal calculated,
    UUID approvalId,
    UUID approvedBy) {}
