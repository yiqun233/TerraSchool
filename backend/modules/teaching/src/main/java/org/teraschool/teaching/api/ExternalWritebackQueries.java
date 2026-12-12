package org.teraschool.teaching.api;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 课次外部回写日志查询。
 *
 * <p>DEC-038 不实现外部系统对接：这里展示的是“某次课次操作本该触发外部同步、但同步尚未配置”的事实，便于后续接入时对账。
 */
public interface ExternalWritebackQueries {
  /** 目标系统；GENERIC 表示尚未指定具体外部系统。 */
  List<String> TARGET_SYSTEMS = List.of("CLASSIN", "ZWWL", "GENERIC");

  /** 对应课次操作；与课次发布、调课、换教室、取消、考勤确认一一对应。 */
  List<String> OPERATIONS =
      List.of("PUBLISH", "RESCHEDULE", "ROOM_CHANGE", "CANCEL", "ATTENDANCE");

  /** 回写状态；当前只会出现 NOT_CONFIGURED。 */
  List<String> STATUSES = List.of("NOT_CONFIGURED", "SKIPPED", "SUCCESS", "FAILED");

  int MAX_PAGE_SIZE = 200;

  /** 查询条件；时间按机构所在时区的自然日闭区间过滤。 */
  record ExternalWritebackFilter(
      UUID lessonId,
      UUID classId,
      UUID schoolId,
      String status,
      LocalDate from,
      LocalDate to,
      int page,
      int size) {}

  record ExternalWritebackRow(
      UUID id,
      UUID lessonId,
      UUID classId,
      String className,
      UUID schoolId,
      String schoolName,
      String targetSystem,
      String operation,
      String status,
      String requestSummary,
      String responseSummary,
      UUID actorId,
      String actorLogin,
      OffsetDateTime occurredAt) {}

  record ExternalWritebackPage(List<ExternalWritebackRow> items, long total, int page, int size) {
    public ExternalWritebackPage {
      items = List.copyOf(items);
    }
  }

  ExternalWritebackPage list(ExternalWritebackFilter filter);

  String exportCsv(ExternalWritebackFilter filter);
}
