package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

public interface CustomerCommands {
  record UpdateStudentConversionPolicy(
      UUID requestId, Boolean inheritOwner, Long expectedVersion) {}

  CustomerQueries.StudentConversionPolicy updateStudentConversionPolicy(
      UUID schoolId, UpdateStudentConversionPolicy command);

  record CustomerCreate(
      UUID requestId,
      UUID schoolId,
      String name,
      String phone,
      UUID channelId,
      UUID sourceCategoryId,
      UUID confirmationToken,
      String duplicateOverrideReason,
      UUID campaignId) {
    public CustomerCreate(
        UUID requestId,
        UUID schoolId,
        String name,
        String phone,
        UUID channelId,
        UUID sourceCategoryId,
        UUID confirmationToken,
        String duplicateOverrideReason) {
      this(
          requestId,
          schoolId,
          name,
          phone,
          channelId,
          sourceCategoryId,
          confirmationToken,
          duplicateOverrideReason,
          null);
    }

    public CustomerCreate(
        UUID requestId,
        UUID schoolId,
        String name,
        String phone,
        UUID channelId,
        UUID sourceCategoryId,
        UUID confirmationToken) {
      this(
          requestId,
          schoolId,
          name,
          phone,
          channelId,
          sourceCategoryId,
          confirmationToken,
          null,
          null);
    }

    public CustomerCreate(
        UUID requestId,
        UUID schoolId,
        String name,
        String phone,
        UUID channelId,
        UUID confirmationToken) {
      this(requestId, schoolId, name, phone, channelId, null, confirmationToken, null, null);
    }
  }

  /** duplicateScope 只给判重范围；他校命中不会附带对方任何身份信息。 */
  record CustomerCreateResult(
      String status, Customer customer, UUID confirmationToken, DuplicateScope duplicateScope) {}

  record CustomerPhone(String phone) {}

  record CustomerAssign(UUID requestId, long expectedVersion, UUID ownerAccountId, String reason) {}

  /** 关联或解除客户所属市场活动；campaignId 为空表示解除。 */
  record CustomerCampaignUpdate(UUID requestId, long expectedVersion, UUID campaignId) {}

  record CustomerVersion(UUID customerId, long expectedVersion) {}

  record CustomerBatchAssign(
      UUID requestId,
      UUID schoolId,
      UUID ownerAccountId,
      List<CustomerVersion> targets,
      String reason) {}

  record CustomerBatchAssignResult(int assignedCount, List<UUID> customerIds) {}

  record CustomerClaim(UUID requestId, long expectedVersion) {}

  record CustomerClaimResult(String status, Customer customer, UUID claimRequestId) {}

  record CustomerClaimDecision(long expectedVersion, boolean approve, String reason) {}

  CustomerRecyclePolicy updateRecyclePolicy(UUID schoolId, UpdateCustomerRecyclePolicy command);

  CustomerConsultPolicy updateConsultPolicy(UUID schoolId, UpdateCustomerConsultPolicy command);

  CustomerClaimPolicy updateClaimPolicy(UUID schoolId, UpdateCustomerClaimPolicy command);

  CustomerClaimResult claim(UUID id, CustomerClaim command);

  CustomerClaimResult decideClaim(UUID claimRequestId, CustomerClaimDecision command);

  record DuplicateReviewView(
      UUID id,
      UUID schoolId,
      UUID applicant,
      String name,
      String maskedPhone,
      String reason,
      String status,
      UUID reviewer,
      String decisionNote,
      String createdAt,
      String decidedAt,
      String finishedAt,
      UUID customerId,
      UUID batchId,
      Integer rowNo,
      boolean mine,
      boolean canDecide) {}

  record DuplicateReviewDecision(String action, String note) {}

  List<DuplicateReviewView> duplicateReviews(UUID schoolId);

  DuplicateReviewView handleDuplicateReview(UUID id, DuplicateReviewDecision decision);

  CustomerCreateResult create(CustomerCreate command);

  /** 对请求身份记取消标记，阻止在途或未来相同请求创建。 */
  CustomerCreateResult cancel(CustomerCreate command);

  CustomerPhone revealPhone(UUID id);

  Customer claim(UUID id, long expectedVersion);

  Customer releaseToPool(UUID id, long expectedVersion);

  Customer assignOwner(UUID id, CustomerAssign command);

  record BasicsUpdate(UUID requestId, Long expectedVersion, String name, String phone) {}

  Customer updateBasics(UUID id, BasicsUpdate command);

  Customer updateCampaign(UUID id, CustomerCampaignUpdate command);

  CustomerBatchAssignResult assignOwners(CustomerBatchAssign command);

  CustomerMergeResult merge(
      UUID sourceId, UUID primaryId, long expectedSourceVersion, long expectedPrimaryVersion);

  CustomerMergeResult reverseMerge(UUID sourceId, long expectedSourceVersion);
}
