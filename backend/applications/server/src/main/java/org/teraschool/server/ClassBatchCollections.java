package org.teraschool.server;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.ClassEnrollmentBatches;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.funds.api.AllocateReceipt;
import org.teraschool.funds.api.CreateReceipt;
import org.teraschool.funds.api.FundsCommands;
import org.teraschool.funds.api.FundsQueries;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 按班报名的逐班收费：为每条独立报名分别登记收款并分配到该报名。
 *
 * <p>编排放在应用层，因为报名模块不依赖资金模块；每条报名独立一笔收款，金额互不合并，等价旧系统按班收款。
 */
@Service
class ClassBatchCollections {
  record CollectItem(
      UUID enrollmentId,
      String amount,
      String method,
      String occurredOn,
      String purpose,
      UUID bankAccountId,
      String bankReference,
      String valueDate) {}

  record CollectClassBatch(UUID requestId, List<CollectItem> items) {
    public CollectClassBatch {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  record CollectResult(
      UUID enrollmentId, UUID receiptId, UUID allocationId, String amount, String status) {}

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final EnrollmentAccess enrollments;
  private final ClassEnrollmentBatches batches;
  private final FundsCommands funds;
  private final FundsQueries fundsQueries;

  ClassBatchCollections(
      CurrentActor actors,
      TenantTransactions tx,
      EnrollmentAccess enrollments,
      ClassEnrollmentBatches batches,
      FundsCommands funds,
      FundsQueries fundsQueries) {
    this.actors = actors;
    this.tx = tx;
    this.enrollments = enrollments;
    this.batches = batches;
    this.funds = funds;
    this.fundsQueries = fundsQueries;
  }

  List<CollectResult> collect(UUID batchId, CollectClassBatch command) {
    if (command == null || command.requestId() == null || batchId == null)
      throw new IllegalArgumentException("逐班收款需要批次与请求编号");
    if (command.items().isEmpty()) throw new IllegalArgumentException("逐班收款至少一条");
    var actor = actors.requireAction("FUNDS_RECEIPT");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var remaining = new HashSet<UUID>();
          for (var entry : batches.detail(batchId).items()) remaining.add(entry.enrollmentId());
          var results = new ArrayList<CollectResult>();
          for (var item : command.items()) {
            if (item == null || item.enrollmentId() == null)
              throw new IllegalArgumentException("逐班收款每项都需要报名");
            if (!remaining.remove(item.enrollmentId()))
              throw new EnrollmentConflict("CLASS_BATCH_ITEM_MISMATCH");
            var enrollment = enrollments.require(item.enrollmentId());
            if (!actor.schools().contains(enrollment.schoolId()))
              throw new AccessDeniedException("无该学校的收款权限");
            var amount = item.amount();
            if (amount == null || amount.isBlank()) throw new IllegalArgumentException("收款金额必填");
            var requestId =
                UUID.nameUUIDFromBytes(
                    (command.requestId() + ":" + item.enrollmentId())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var receipt =
                funds.createReceipt(
                    new CreateReceipt(
                        requestId,
                        enrollment.schoolId(),
                        enrollment.studentId(),
                        amount,
                        item.method(),
                        item.occurredOn(),
                        item.purpose() == null || item.purpose().isBlank()
                            ? "TUITION"
                            : item.purpose(),
                        item.enrollmentId(),
                        item.bankAccountId(),
                        item.bankReference(),
                        item.valueDate()));
            // 报名未审核时资金只能先挂在收款单上，分配要等审核通过；旧系统同样是先收费后审核。
            var allocation =
                "ACTIVE".equals(enrollment.status())
                    ? allocateOnce(receipt.id(), item.enrollmentId(), amount)
                    : null;
            results.add(
                new CollectResult(
                    item.enrollmentId(),
                    receipt.id(),
                    allocation,
                    amount,
                    allocation == null ? "RECEIPT_ONLY" : "COLLECTED"));
          }
          return List.copyOf(results);
        });
  }

  private UUID allocateOnce(UUID receiptId, UUID enrollmentId, String amount) {
    for (var allocation : fundsQueries.allocations(enrollmentId))
      if ("ACTIVE".equals(allocation.status()) && receiptId.equals(allocation.receiptId()))
        return allocation.id();
    return funds.allocate(new AllocateReceipt(receiptId, enrollmentId, amount)).id();
  }
}
