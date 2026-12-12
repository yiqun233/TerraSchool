package org.teraschool.archive.api;

import java.util.UUID;

/**
 * 一条学员合并记录：原档与主档的关系、操作人、撤销留痕。
 *
 * <p>合并只保留原档编号与姓名快照式读取，档案本身仍按 merged_into_id 指向主档，恢复靠 reversed_at 留痕而不删除记录。
 */
public record StudentMergeHistory(
    UUID mergeId,
    UUID sourceStudentId,
    String sourceStudentNo,
    String sourceName,
    long sourceVersion,
    UUID primaryStudentId,
    String primaryStudentNo,
    String primaryName,
    String operatorName,
    String reason,
    String mergedAt,
    String reversedAt,
    String reversedByName,
    String reverseReason) {}
