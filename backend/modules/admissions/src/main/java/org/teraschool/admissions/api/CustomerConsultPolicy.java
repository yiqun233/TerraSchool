package org.teraschool.admissions.api;

import java.util.UUID;

/** 学校级有效咨询阈值；未配置时按 30 秒判定。 */
public record CustomerConsultPolicy(UUID schoolId, int effectiveSeconds, long version) {}
