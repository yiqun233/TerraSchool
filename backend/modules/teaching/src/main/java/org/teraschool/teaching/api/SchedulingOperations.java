package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/** 排课及资源占用的公开应用契约。 */
public interface SchedulingOperations {
  ScheduleBatchPreview previewBatch(ScheduleBatchRequest request);

  ScheduleBatchResult confirmBatch(ScheduleBatchRequest request);

  SchedulePreview preview(UUID classId, ScheduleRule rule);

  ScheduleResult confirm(UUID classId, ScheduleRule rule);

  ResourceBlockPreview previewBlock(ResourceBlock command);

  ResourceBlockView createBlock(ResourceBlock command);

  /** 默认只返回未撤销记录；includeRevoked=true 供审计/历史核对。 */
  default List<ResourceBlockView> blocks(UUID schoolId, String from, String to) {
    return blocks(schoolId, from, to, false);
  }

  List<ResourceBlockView> blocks(UUID schoolId, String from, String to, boolean includeRevoked);

  SchedulePolicyView policyOf(UUID schoolId);

  SchedulePolicyView savePolicy(UUID schoolId, SchedulePolicy command);

  boolean deleteBlock(UUID id);

  SchoolClosureView createSchoolClosure(CreateSchoolClosure command);

  List<SchoolClosureView> schoolClosures(UUID schoolId, String from, String to);

  SchoolClosureView cancelSchoolClosure(UUID id, Long expectedVersion);
}
