package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/**
 * 一所学校的通勤距离矩阵：行与列都是同校校区，只返回已配置的格子。
 *
 * <p>未出现的格子表示未配置（旧系统口径：未配置 = 不校验）；分钟数上限 1440（一天）。
 */
public record CampusDistanceMatrix(UUID schoolId, List<Campus> campuses, List<Entry> entries) {
  public record Campus(UUID id, String name, String shortName) {}

  public record Entry(UUID fromCampusId, UUID toCampusId, int minutes) {}

  public CampusDistanceMatrix {
    campuses = campuses == null ? List.of() : List.copyOf(campuses);
    entries = entries == null ? List.of() : List.copyOf(entries);
  }
}