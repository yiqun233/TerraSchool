package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

public interface EnrollmentQueries {
  record ConsumptionBase(
      UUID enrollmentId,
      UUID studentId,
      String status,
      int settlementMode,
      String price,
      String purchasedHours,
      String cancelledHours) {}

  record ConsumptionBasePage(List<ConsumptionBase> items, int page, int size, long total) {
    public ConsumptionBasePage {
      items = List.copyOf(items);
    }
  }

  EnrollmentCapabilities capabilities();

  EnrollmentPage list(UUID schoolId, String status, int page, int size);

  /**
   * 学员消费明细的过滤条件。
   *
   * <p>四个条件都可省略，省略即不限制；同时给出时取交集，避免报表在“筛选了什么”上有歧义。
   * 班级条件按有效进班（teaching.enrollment_class.active）判定，与课次报表的成员口径一致。
   */
  record ConsumptionFilter(
      UUID studentId, UUID enrollmentId, UUID classId, Integer settlementMode) {}

  /** 报名消费对账的最小无姓名数据基底，按报名权限分页。 */
  default ConsumptionBasePage consumptionBase(UUID schoolId, int page, int size) {
    return consumptionBase(schoolId, null, null, page, size);
  }

  /** 只返回课程全部落在教学项目范围内的报名；范围过滤先于计数和分页。 */
  default ConsumptionBasePage consumptionBase(
      UUID schoolId, List<UUID> curriculumIds, int page, int size) {
    return consumptionBase(schoolId, curriculumIds, null, page, size);
  }

  /** 带学员/报名/班级/结算方式过滤的消费基底；过滤先于计数和分页，保证合计与翻页一致。 */
  ConsumptionBasePage consumptionBase(
      UUID schoolId,
      List<UUID> curriculumIds,
      ConsumptionFilter filter,
      int page,
      int size);

  EnrollmentView detail(UUID id);

  List<ServiceFeeItemView> serviceFeeItems(UUID id);

  /** 报名 CSV 导出（学校），导出写审计。 */
  String exportCsv(UUID schoolId);

  /** 课程顾问业绩：按顾问汇总报名数、合同金额与课时；未指定顾问的归入“未指定顾问”。 */
  record ConsultantPerformance(
      UUID consultantId, String consultantName, int enrollments, String amount, String hours) {}

  List<ConsultantPerformance> consultantPerformance(UUID schoolId, String from, String to);

  /** 报名可选的校区。 */
  record CampusOption(UUID id, String name) {}

  /** 可作为课程顾问的在校员工。 */
  record ConsultantOption(UUID id, String name) {}

  List<CampusOption> campuses(UUID schoolId);

  List<ConsultantOption> consultants(UUID schoolId);
}
