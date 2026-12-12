package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/**
 * 部门维护：编码、名称、备注、上下级、负责人和启停。
 *
 * <p>部门与校区平行直属学校：{@code parentId} 为空表示学校直属部门，非空时必须是同校且可用的部门，不能是校区，
 * 也不能形成自指或循环。所有写入都在学校级组织锁内重新检查权限、学校状态、版本和父级；并发修改不能拿旧版本
 * 静默覆盖，冲突返回稳定业务码。停用只改自身状态，不级联下级、成员或历史关系。删除是软删，只在部门已无下级、 无员工归属、无角色部门范围引用时允许，删除原因必填并写审计；不做物理删除。
 *
 * <p>新建使用持久请求身份：同一账号同一 requestId 只创建一次，换参数重放拒绝；结果未确认时可原样重试并返回
 * 首次创建结果。负责人优先关联同校员工并保存姓名快照；未匹配的历史姓名仍保留在快照字段中，供迁移对照和展示。
 *
 * <p>批量调整上级/启停同样绑定持久 requestId、请求学校、目标上级/状态和每项确认版本：响应丢失后原样重试会返回
 * 已成功项的历史结果并只续办未成功项；换目标或换部门直接拒绝。每项仍独立事务、独立版本检查并逐项返回结果。
 */
public interface DepartmentManagement {
  /** 新建部门；parentId 为空表示学校直属部门，code/remark/负责人均可选。 */
  record CreateDepartment(
      UUID requestId,
      UUID schoolId,
      UUID parentId,
      String code,
      String name,
      String remark,
      UUID leaderEmployeeId,
      String leaderName) {}

  /**
   * 修改部门资料（不含上级，上级走独立动作）。
   *
   * <p>字段为 null 表示不修改，空串表示清空；负责人关联为空且 clearLeaderEmployee=true 时解除关联，但默认保留
   * 原姓名快照。重复保存同一负责人关联时保留已存快照，只有新建立或换关联才用员工当前姓名更新。name 为 null 表示只改其他字段。版本来自最近一次读取结果。
   */
  record UpdateDepartment(
      Long expectedVersion,
      String name,
      String code,
      String remark,
      UUID leaderEmployeeId,
      String leaderName,
      Boolean clearLeaderEmployee) {}

  /** 调整上级；parentId 为空表示移回学校直属。上级必须同校、为可用部门且不形成循环。 */
  record MoveDepartment(Long expectedVersion, UUID parentId) {}

  /** 删除部门（软删）：只打删除标记，不物理删除；reason 必填，用于审计与事后追溯。 */
  record DeleteDepartment(Long expectedVersion, String reason) {}

  /** 停用/恢复；停用前在机构锁内复检活跃下级与在职成员，恢复要求父级仍可用。 */
  record UpdateDepartmentStatus(Long expectedVersion, Boolean active) {}

  /** 批量操作中的单个部门及操作人确认时看到的版本。 */
  record DepartmentMember(UUID departmentId, Long expectedVersion) {}

  /** 批量调整上级；每项独立事务、独立版本检查并逐项返回结果。 */
  record BatchDepartmentParent(
      UUID requestId, UUID schoolId, UUID parentId, List<DepartmentMember> members) {
    public BatchDepartmentParent {
      members = List.copyOf(members == null ? List.of() : members);
    }
  }

  /** 批量停用/恢复；每项独立复查阻断和版本，已有成功项不因后续失败回滚。 */
  record BatchDepartmentStatus(
      UUID requestId, UUID schoolId, Boolean targetActive, List<DepartmentMember> members) {
    public BatchDepartmentStatus {
      members = List.copyOf(members == null ? List.of() : members);
    }
  }

  /** 单项结果；失败项返回稳定业务码，active 未知时为 null，不猜测当前状态。 */
  record DepartmentItem(
      UUID departmentId,
      boolean ok,
      String code,
      Long version,
      UUID parentId,
      Boolean active,
      List<OrganizationStateCheck.Blocker> blockers) {
    public DepartmentItem {
      blockers = List.copyOf(blockers == null ? List.of() : blockers);
    }
  }

  /** 批量结果；parentId 与 active 分别对应本次调整目标。 */
  record DepartmentBatchResult(
      int total,
      int succeeded,
      int failed,
      UUID parentId,
      Boolean active,
      List<DepartmentItem> items) {
    public DepartmentBatchResult {
      items = List.copyOf(items == null ? List.of() : items);
    }
  }

  /**
   * 尚未接入本批的停用检查来源。
   *
   * <p>明确列出而不是伪造“已全部覆盖”：这些来源没有与新部门归属建立权威关系，停用前仍需人工核对或等待后续批次接入。
   */
  record PendingSource(String code, String description) {}

  /** 停用预览：items 为可定位的活跃下级/在职成员，pendingSources 为尚未接入的检查来源。 */
  record DepartmentBlockers(
      List<OrganizationStateCheck.Blocker> items, List<PendingSource> pendingSources) {
    public DepartmentBlockers {
      items = List.copyOf(items == null ? List.of() : items);
      pendingSources = List.copyOf(pendingSources == null ? List.of() : pendingSources);
    }
  }

  DepartmentView create(CreateDepartment input);

  DepartmentView update(UUID id, UpdateDepartment input);

  DepartmentView move(UUID id, MoveDepartment input);

  DepartmentView changeStatus(UUID id, UpdateDepartmentStatus input);

  /** 只读停用预览；不持写锁，真正停用时会在机构锁内重新检查。 */
  DepartmentBlockers departmentBlockers(UUID id);

  /** 只读删除预览：列出仍挡住删除的下级、员工归属和角色部门范围。 */
  DepartmentBlockers deletionBlockers(UUID id);

  /** 删除部门；无引用时打删除标记，版本冲突或仍有引用返回稳定业务码。 */
  DepartmentView delete(UUID id, DeleteDepartment input);

  DepartmentBatchResult batchParent(BatchDepartmentParent input);

  DepartmentBatchResult batchStatus(BatchDepartmentStatus input);
}
