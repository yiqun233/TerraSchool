package org.teraschool.teaching.api;

import java.util.UUID;

/** 未进班报名的建议匹配班级：同课程、同校区、未结班，按剩余容量倒序。 */
public record SuggestedClassView(UUID classId, String className, Integer remainingCapacity) {}
