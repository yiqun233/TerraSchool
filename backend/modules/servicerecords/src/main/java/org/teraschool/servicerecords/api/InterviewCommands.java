package org.teraschool.servicerecords.api;

import java.util.UUID;

/** 访谈登记的写入契约。 */
public interface InterviewCommands {
  record Create(
      UUID requestId,
      UUID schoolId,
      UUID studentId,
      UUID classId,
      String method,
      String topic,
      String content,
      String nextFollowUpAt) {}

  record Update(
      long expectedVersion,
      UUID studentId,
      UUID classId,
      String method,
      String topic,
      String content,
      String nextFollowUpAt) {}

  record Revise(long expectedVersion, String topic, String content, String nextFollowUpAt) {}

  InterviewQueries.InterviewView create(Create command);

  InterviewQueries.InterviewView update(UUID interviewId, Update command);

  InterviewQueries.InterviewView submit(UUID interviewId, long expectedVersion);

  InterviewQueries.InterviewView revise(UUID interviewId, Revise command);
}
