package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

public interface CustomerQueries {
  record CustomerSchoolOption(
      UUID id,
      String name,
      boolean maintainable,
      boolean phoneReadable,
      boolean poolReadable,
      boolean poolManageable,
      boolean assignmentManageable,
      boolean shareApplicable,
      boolean canManageConversionOwner,
      boolean canManageRecyclePolicy,
      boolean canOverrideDuplicate) {}

  record StudentConversionPolicy(boolean inheritOwner, long version) {}

  StudentConversionPolicy studentConversionPolicy(UUID schoolId);

  record CustomerAssignee(UUID accountId, String name) {}

  record CustomerCapabilities(List<CustomerSchoolOption> schools) {}

  record RecyclePolicyPreviewCommand(
      boolean enabled,
      int inactivityDays,
      boolean assignmentAgeEnabled,
      int assignmentAgeDays,
      boolean firstDayNoContactEnabled,
      String firstDayCutoff) {}

  record CustomerRecyclePreviewCustomer(UUID id, String name, String maskedPhone, String reason) {}

  record CustomerRecyclePreview(int affectedCount, List<CustomerRecyclePreviewCustomer> examples) {
    public CustomerRecyclePreview {
      examples = examples == null ? List.of() : List.copyOf(examples);
    }
  }

  record CustomerPage(List<Customer> items, int page, int size, boolean hasMore) {}

  record MergedCustomer(UUID sourceId, String name, long version, String mergedAt) {}

  CustomerCapabilities capabilities();

  CustomerRecyclePolicy recyclePolicy(UUID schoolId);

  /** 学校级有效咨询阈值；未配置时返回 30 秒、版本 0。 */
  CustomerConsultPolicy consultPolicy(UUID schoolId);

  CustomerRecyclePreview previewRecyclePolicy(UUID schoolId, RecyclePolicyPreviewCommand command);

  CustomerClaimPolicy claimPolicy(UUID schoolId);

  CustomerClaimRequest.CustomerClaimRequestPage pendingClaims(UUID schoolId, int page, int size);

  default CustomerPage list(UUID schoolId, int page, int size) {
    return list(schoolId, page, size, null, null, null);
  }

  default CustomerPage list(
      UUID schoolId, int page, int size, UUID channelId, UUID sourceCategoryId) {
    return list(schoolId, page, size, channelId, sourceCategoryId, null);
  }

  /** effectiveConsult 为空表示不过滤；true 只看已产生有效咨询，false 只看尚未产生。 */
  CustomerPage list(
      UUID schoolId,
      int page,
      int size,
      UUID channelId,
      UUID sourceCategoryId,
      Boolean effectiveConsult);

  /** 返回当前账号在该学校客户查看范围内可见的来源分类 ID。 */
  List<UUID> readableSourceCategoryIds(UUID schoolId, List<UUID> categoryIds);

  /** 在当前租户事务中判断给定客户负责人和来源是否同时位于当前账号的数据范围内。 */
  boolean canAccessWithinCurrentScope(
      UUID schoolId, UUID ownerId, UUID sourceCategoryId, UUID channelId, boolean maintenance);

  /** 判断批量迁移该来源分类时，当前账号是否能同时维护原客户与目标来源范围内的全部客户。 */
  boolean canReassignAllCustomersWithinCurrentScope(UUID sourceCategoryId, UUID targetCategoryId);

  default CustomerPage pool(UUID schoolId, int page, int size) {
    return pool(schoolId, page, size, null, null);
  }

  CustomerPage pool(UUID schoolId, int page, int size, UUID channelId, UUID sourceCategoryId);

  List<MergedCustomer> mergedInto(UUID primaryId);

  List<CustomerAssignee> assignableEmployees(UUID schoolId);
}
