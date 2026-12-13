package org.teraschool.servicerecords.api;

import java.util.List;
import java.util.UUID;

/** 服务记录表单需要的班级选项。 */
public interface ServiceRecordDirectory {
  record ClassOption(UUID id, String name, String status) {}

  List<ClassOption> classes(UUID schoolId);
}
