package org.teraschool.enrollment.api;

import java.util.UUID;

/** 反审核必须说明原因；requestId 作为幂等键，重放同一请求返回同一结果。 */
public record UnapproveEnrollment(UUID requestId, String reason) {}
