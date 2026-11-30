package org.teraschool.admissions.api;

import java.util.UUID;

/** 学校招生渠道的普通视图。联系方式由授权后的独立操作提供。 */
public record Channel(
    UUID id, UUID schoolId, String name, boolean active, long version, String contactName) {
  public Channel(UUID id, UUID schoolId, String name, boolean active, long version) {
    this(id, schoolId, name, active, version, null);
  }
}
