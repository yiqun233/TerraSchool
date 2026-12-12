package org.teraschool.organization.api;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 教务模块读取和引用教室时复用组织模块的角色校区范围。 */
public interface RoomTeachingAccess {
  /** 候选教室；{@code priority} 是教务维护的优先序（数值小者优先），候选已按它排序。 */
  record Candidate(
      UUID id,
      String name,
      String code,
      String campusName,
      Integer capacity,
      boolean active,
      LocalDate effectiveFrom,
      LocalDate effectiveTo,
      int priority) {}

  /** 在已设置当前租户的事务内，按 TEACHING_READ 或 TEACHING_MAINTAIN 复核校区范围并读取候选。 */
  List<Candidate> candidates(
      UUID schoolId, UUID campusId, Integer minimumCapacity, int limit, boolean maintenance);

  /** 在事务内返回指定教室中当前教务主体可读/可维护的 ID；维护范围与读取范围相交。 */
  Set<UUID> accessibleRoomIds(UUID schoolId, Collection<UUID> roomIds, boolean maintenance);

  /** 返回当前教务主体可见学校中的可读教室 ID，用于课次详情、列表和导出字段脱敏。 */
  Set<UUID> visibleRoomIds(UUID schoolId, Collection<UUID> roomIds);

  /** 在事务内复核单个教室处于当前教务主体的读取与维护范围。 */
  void requireRoom(UUID schoolId, UUID roomId);

  /** 已配置受限教室维护角色时，阻止用未绑定实体的教室名称绕过范围。 */
  void requireUnlinkedNameAllowed(UUID schoolId, String roomName);

  /** 只在当前学校仍未配置受限教室范围时，历史未绑定实体的名称才可展示。 */
  boolean visibleUnlinkedName(UUID schoolId);
}
