package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/**
 * 学校内的校区分组维护与成员归组。
 *
 * <p>这里的分组是校区业务分组，不是城市字典派生出的地理大区。旧系统 {@code H_Area.Group_Code} 是单值字段，
 * 因此本契约采用“一个校区最多属于一个分组”的模型：{@code groupId} 为空表示未分组。分组停用只改变分组自身
 * 状态，不级联修改校区状态，也不清空既有成员；旧分组、成员和后续价格映射继续引用同一分组身份。
 *
 * <p>批量归组按成员逐项提交并返回逐项结果。目标分组为空表示移出分组；成功项写入后版本加一，失败项不改变 任何成员。若成员已经处于目标分组，接口按幂等成功返回当前版本，不重复递增版本。
 */
public interface CampusGroups {
  /** 分组及其当前成员校区；成员按校区名称、id 稳定排序。 */
  record CampusGroupView(
      UUID id, UUID schoolId, String name, boolean active, long version, List<UUID> campusIds) {
    public CampusGroupView {
      campusIds = List.copyOf(campusIds == null ? List.of() : campusIds);
    }
  }

  /** 新建分组。requestId 是客户端生成的请求身份，同一身份和参数重放返回最初创建结果。 */
  record CampusGroupCreate(UUID requestId, String name) {}

  /** 改名使用最近一次读取到的版本；分组所属学校和成员关系不随之改变。 */
  record CampusGroupUpdate(Long expectedVersion, String name) {}

  /** 停用或恢复分组；停用不会改变校区自身 active、成员关系或历史价格关联。 */
  record CampusGroupStatus(Long expectedVersion, Boolean active) {}

  /** 一个待归组校区及操作人确认时看到的版本；版本不一致时该项失败，避免覆盖并发归组。 */
  record CampusGroupMember(UUID campusId, Long expectedVersion) {}

  /**
   * 批量归组输入。
   *
   * <p>{@code action} 只能是 JOIN、ADJUST 或 REMOVE，用于表达页面上的加入/调整/移出，并校验目标分组： REMOVE 必须不传
   * groupId，JOIN/ADJUST 必须传一个同校且可用的分组。成员 1–500 个，不能重复。
   */
  record CampusGroupAssignment(String action, List<CampusGroupMember> members, UUID groupId) {}

  /** 单项结果；失败项返回稳定业务码，不返回数据库或权限细节。 */
  record CampusGroupAssignmentItem(
      UUID campusId, boolean ok, String code, Long version, UUID groupId) {}

  /** 批量结果；各成员独立事务提交，已有成功项不会因后续失败而回滚。 */
  record CampusGroupAssignmentResult(
      int total, int succeeded, int failed, UUID groupId, List<CampusGroupAssignmentItem> items) {
    public CampusGroupAssignmentResult {
      items = List.copyOf(items == null ? List.of() : items);
    }
  }

  /** 当前账号可读学校内的分组；管理页面可同时读取停用分组以恢复或查看历史成员。 */
  List<CampusGroupView> list(UUID schoolId, boolean includeInactive);

  CampusGroupView create(UUID schoolId, CampusGroupCreate input);

  CampusGroupView rename(UUID groupId, CampusGroupUpdate input);

  CampusGroupView changeStatus(UUID groupId, CampusGroupStatus input);

  CampusGroupAssignmentResult assign(UUID schoolId, CampusGroupAssignment input);
}
