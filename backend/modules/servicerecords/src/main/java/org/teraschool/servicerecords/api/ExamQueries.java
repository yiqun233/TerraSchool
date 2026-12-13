package org.teraschool.servicerecords.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** 考试与成绩的读取契约。 */
public interface ExamQueries {
  record ExamView(
      UUID id,
      UUID schoolId,
      String name,
      String subject,
      BigDecimal fullScore,
      BigDecimal passScore,
      String examAt,
      String status,
      UUID createdBy,
      String createdByName,
      String createdAt,
      String publishedAt,
      String resultsPublishedAt,
      long version,
      List<UUID> classIds) {}

  record ExamParticipantView(
      UUID studentId,
      String studentNo,
      String studentName,
      UUID classId,
      String className,
      String status,
      BigDecimal score,
      String comment,
      UUID recordedBy,
      String recordedAt,
      long version) {}

  record ExamStats(
      int participants,
      int recorded,
      int absent,
      int pending,
      BigDecimal averageScore,
      BigDecimal highestScore,
      BigDecimal lowestScore,
      BigDecimal passRate) {}

  record ExamDetail(ExamView exam, List<ExamParticipantView> participants, ExamStats stats) {}

  record ExamPage(List<ExamView> items, int page, int size, long total) {}

  ExamPage list(UUID schoolId, String status, String from, String to, int page, int size);

  ExamDetail detail(UUID examId);

  ExamStats stats(UUID examId);
}
