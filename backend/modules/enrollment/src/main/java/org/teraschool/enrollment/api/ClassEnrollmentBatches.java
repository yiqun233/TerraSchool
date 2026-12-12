package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 按班独立报名：一次选择多个班，逐班建立独立报名，后续逐班收款、定金与进班。
 *
 * <p>与 {@link
 * CreateEnrollmentBatch}（同一报名的多产品原子创建）语义不同，这里每个班各自产生一条报名，报名之间金额、课时与收款互不合并；旧系统营业流程按班生成多条独立报名即为该口径。
 */
public interface ClassEnrollmentBatches {

  /** 单个班的选择：班级、用于取价的价格版本，以及可选的课程拆分。 */
  record ClassBatchItem(UUID classId, UUID priceVersionId, List<CourseLine> courses) {
    public ClassBatchItem {
      courses = courses == null ? List.of() : List.copyOf(courses);
    }
  }

  record CreateClassBatch(
      UUID requestId,
      UUID studentId,
      UUID campusId,
      UUID consultantId,
      String enrolledOn,
      List<ClassBatchItem> items) {
    public CreateClassBatch {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  record ClassBatchEntry(
      UUID classId,
      String className,
      UUID curriculumId,
      String curriculumName,
      UUID enrollmentId,
      String enrollmentNo,
      String amount,
      String status) {}

  record ClassBatchView(
      UUID id,
      UUID schoolId,
      UUID studentId,
      String studentName,
      String enrolledOn,
      List<ClassBatchEntry> items,
      String createdAt) {
    public ClassBatchView {
      items = List.copyOf(items);
    }
  }

  record ClassBatchSummary(
      UUID id,
      String studentName,
      String enrolledOn,
      int classCount,
      String totalAmount,
      String createdAt) {}

  record ClassBatchPage(List<ClassBatchSummary> items, int page, int size, boolean hasMore) {
    public ClassBatchPage {
      items = List.copyOf(items);
    }
  }

  ClassBatchView create(CreateClassBatch command);

  ClassBatchPage list(UUID schoolId, String from, String to, int page, int size);

  /** 单批次明细：逐班收款需要看到每条独立报名的应缴金额与状态。 */
  ClassBatchView detail(UUID batchId);
}
