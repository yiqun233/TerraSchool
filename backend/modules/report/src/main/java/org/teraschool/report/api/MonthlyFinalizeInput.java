package org.teraschool.report.api;

import java.util.UUID;

/** 月度运营报告定稿请求：requestId 为幂等键，重放同一请求返回同一份快照。 */
public record MonthlyFinalizeInput(UUID schoolId, String period, UUID requestId) {}
