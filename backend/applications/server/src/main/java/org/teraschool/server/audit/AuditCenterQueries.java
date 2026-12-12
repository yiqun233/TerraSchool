package org.teraschool.server.audit;

import java.util.List;
import java.util.UUID;

/**
 * 审计中心查询契约：统一事件检索与六类专题视图，全部只读。
 *
 * <p>所有方法的调用方必须在已登录会话内，并通过 AUDIT_READ 权限校验；学校范围取该动作的逐校授权， 传入的 schoolId 必须落在授权学校内。时间区间缺省为最近 30 天，最长
 * 366 天。导出方法返回带 UTF-8 BOM 的 CSV，并在 audit.query_event 写入一条 AUDIT_EXPORTED 留痕。
 */
interface AuditCenterQueries {

  /** 分页结果；hasMore 用于前端翻页，避免总数统计拖慢跨域联合查询。 */
  record Page<T>(List<T> items, int page, int size, boolean hasMore) {}

  /** 统一审计事件行：主体名称、操作人姓名与学校名称都在服务侧批量解析。 */
  record Event(
      UUID id,
      String happenedAt,
      String domain,
      String domainLabel,
      String action,
      String actionLabel,
      String subjectType,
      String subjectId,
      String subjectName,
      UUID actorId,
      String actorName,
      UUID schoolId,
      String schoolName,
      String changedFields,
      String note,
      String traceId) {}

  /** 单个字段的变前变后值；before/after 为 null 表示历史数据只记了字段名。 */
  record FieldChange(String field, String label, String before, String after) {}

  /** 客户资源修改：一次事件对应一组字段变化。 */
  record CustomerChange(
      UUID id,
      String happenedAt,
      UUID customerId,
      String customerName,
      String action,
      String actionLabel,
      UUID actorId,
      String actorName,
      UUID schoolId,
      String schoolName,
      List<FieldChange> changes,
      String note,
      String traceId) {}

  /** 联系方式查看与验重：只返回结论，不返回电话正文。 */
  record ContactAccess(
      UUID id,
      String happenedAt,
      UUID customerId,
      String customerName,
      String action,
      String actionLabel,
      UUID actorId,
      String actorName,
      UUID schoolId,
      String schoolName,
      String result,
      String traceId) {}

  /** 学员档案变更：证件号、电话等敏感字段脱敏后返回。 */
  record StudentChange(
      UUID id,
      String happenedAt,
      UUID studentId,
      String studentName,
      String action,
      String actionLabel,
      UUID actorId,
      String actorName,
      UUID schoolId,
      String schoolName,
      String changedFields,
      List<FieldChange> changes,
      String traceId) {}

  /** 进班与转退班历史：进班、离班、转班、退班等事件按时间倒序合并。 */
  record StudentMembership(
      String happenedAt,
      UUID studentId,
      String studentName,
      UUID classId,
      String className,
      String kind,
      String status,
      String method,
      String reason,
      UUID actorId,
      String actorName,
      UUID schoolId,
      String schoolName) {}

  /** 课次操作日志：调课、发布、取消、补课、考勤更正、关课等。 */
  record LessonOperation(
      UUID id,
      String happenedAt,
      UUID lessonId,
      String lessonTopic,
      String lessonDate,
      UUID classId,
      String className,
      String action,
      String actionLabel,
      UUID actorId,
      String actorName,
      UUID schoolId,
      String schoolName,
      String changedFields,
      String traceId) {}

  /** 数据导出任务：业务导出任务与审计查询导出留痕合并展示。 */
  record ExportTask(
      UUID id,
      UUID ownerAccountId,
      String ownerName,
      UUID schoolId,
      String schoolName,
      String exportType,
      String exportTypeLabel,
      String status,
      String statusLabel,
      Integer rowCount,
      String createdAt,
      String finishedAt,
      String source) {}

  /** 导出文件：fileName 为下载建议名，csv 含 BOM 与中文表头。 */
  record Export(String fileName, String csv) {}

  /** 学校筛选项：只列当前账号具备 AUDIT_READ 的学校，页面不自行推断学校范围。 */
  record SchoolOption(UUID id, String name) {}

  List<SchoolOption> visibleSchools();

  Page<Event> events(
      String domain,
      String action,
      String subjectId,
      UUID actorId,
      UUID schoolId,
      String from,
      String to,
      int page,
      int size);

  Export exportEvents(
      String domain,
      String action,
      String subjectId,
      UUID actorId,
      UUID schoolId,
      String from,
      String to);

  Page<CustomerChange> customerChanges(
      UUID customerId, UUID actorId, UUID schoolId, String from, String to, int page, int size);

  Export exportCustomerChanges(
      UUID customerId, UUID actorId, UUID schoolId, String from, String to);

  Page<ContactAccess> contactAccess(
      UUID customerId, UUID actorId, UUID schoolId, String from, String to, int page, int size);

  Export exportContactAccess(UUID customerId, UUID actorId, UUID schoolId, String from, String to);

  Page<StudentChange> studentChanges(
      UUID studentId, UUID actorId, UUID schoolId, String from, String to, int page, int size);

  Export exportStudentChanges(UUID studentId, UUID actorId, UUID schoolId, String from, String to);

  List<StudentMembership> studentMemberships(UUID studentId, UUID schoolId, String from, String to);

  Export exportStudentMemberships(UUID studentId, UUID schoolId, String from, String to);

  Page<LessonOperation> lessonOperations(
      UUID lessonId,
      UUID classId,
      String action,
      UUID schoolId,
      String from,
      String to,
      int page,
      int size);

  Export exportLessonOperations(
      UUID lessonId, UUID classId, String action, UUID schoolId, String from, String to);

  Page<ExportTask> exportTasks(
      UUID schoolId, UUID actorId, String status, String from, String to, int page, int size);

  Export exportTasksCsv(UUID schoolId, UUID actorId, String status, String from, String to);
}
