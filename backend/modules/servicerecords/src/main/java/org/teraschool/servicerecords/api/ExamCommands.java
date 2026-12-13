package org.teraschool.servicerecords.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** 考试组织、成绩录入与发布的写入契约。 */
public interface ExamCommands {
  record Create(
      UUID requestId,
      UUID schoolId,
      String name,
      String subject,
      BigDecimal fullScore,
      BigDecimal passScore,
      String examAt,
      List<UUID> classIds,
      List<UUID> studentIds) {}

  record Update(
      long expectedVersion,
      String name,
      String subject,
      BigDecimal fullScore,
      BigDecimal passScore,
      String examAt,
      List<UUID> classIds,
      List<UUID> studentIds) {}

  record ResultInput(
      UUID requestId,
      UUID studentId,
      String status,
      BigDecimal score,
      String comment,
      long expectedVersion) {}

  ExamQueries.ExamView create(Create command);

  ExamQueries.ExamView update(UUID examId, Update command);

  ExamQueries.ExamView publish(UUID examId, long expectedVersion);

  ExamQueries.ExamParticipantView recordResult(UUID examId, ResultInput input);

  ExamQueries.ExamView publishResults(UUID examId, long expectedVersion);
}
