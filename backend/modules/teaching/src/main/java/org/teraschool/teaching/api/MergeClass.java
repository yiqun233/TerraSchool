package org.teraschool.teaching.api;

import java.util.UUID;

/** 整班合并：源班学员与未来课次并入目标班；同一 requestId 重放返回首次结果。 */
public record MergeClass(UUID requestId, UUID targetClassId) {}
