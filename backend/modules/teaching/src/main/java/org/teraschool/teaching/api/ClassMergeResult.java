package org.teraschool.teaching.api;

import java.util.UUID;

/** 整班合并结果；迁移数量用于界面回执与幂等重放。 */
public record ClassMergeResult(
    UUID sourceClassId,
    UUID targetClassId,
    int migratedMembers,
    int migratedLessons,
    String sourceStatus,
    String targetStatus) {}
