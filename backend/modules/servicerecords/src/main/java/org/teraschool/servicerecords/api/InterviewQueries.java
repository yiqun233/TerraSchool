package org.teraschool.servicerecords.api;

import java.util.List;
import java.util.UUID;

/** 访谈登记的读取契约。 */
public interface InterviewQueries {
  record InterviewView(
      UUID id,
      UUID schoolId,
      UUID studentId,
      String studentName,
      String studentNo,
      UUID classId,
      String className,
      String targetType,
      String method,
      String topic,
      String content,
      String nextFollowUpAt,
      String status,
      UUID createdBy,
      String createdByName,
      String createdAt,
      String submittedAt,
      UUID lastRevisedBy,
      String lastRevisedAt,
      long version) {}

  record InterviewRevisionView(
      int revisionNo,
      String beforeTopic,
      String afterTopic,
      String beforeContent,
      String afterContent,
      String beforeNextFollowUpAt,
      String afterNextFollowUpAt,
      UUID changedBy,
      String changedByName,
      String changedAt) {}

  record InterviewPage(List<InterviewView> items, int page, int size, long total) {}

  InterviewPage list(
      UUID schoolId,
      UUID studentId,
      UUID classId,
      String from,
      String to,
      UUID createdBy,
      String status,
      int page,
      int size);

  InterviewView get(UUID interviewId);

  List<InterviewRevisionView> revisions(UUID interviewId);
}
