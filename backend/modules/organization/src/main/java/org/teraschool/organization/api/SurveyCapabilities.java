package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/** 问卷页面的学校/班级选项：maintainable 决定能否新建或改草稿。 */
public record SurveyCapabilities(List<SchoolOption> schools) {
  public record SchoolOption(
      UUID id, String name, boolean active, boolean maintainable, List<ClassOption> classes) {}

  public record ClassOption(UUID id, String name, String status) {}
}
