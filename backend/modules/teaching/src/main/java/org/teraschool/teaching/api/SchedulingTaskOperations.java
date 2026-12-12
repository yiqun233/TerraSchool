package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 排课任务与教室优先序的公开应用契约。
 *
 * <p>任务保存一次排课请求及其预览快照；重跑按当前数据重算并生成新任务；确认始终按保存的请求重算，
 * 因此「预览过」不等于「已排好」，两次之间新增的冲突仍会在确认时被拦下。
 *
 * <p>预览快照与失败解释摘要以 JSON 文本保存，避免为了留痕而冻结排课记录的对外结构；
 * 具体字段由 {@link SchedulePreview}、{@link ScheduleBatchPreview} 与失败解释的聚合结构决定。
 */
public interface SchedulingTaskOperations {
  String KIND_SINGLE = "SINGLE";
  String KIND_BATCH = "BATCH";

  String STATUS_PREVIEW = "PREVIEW";
  String STATUS_CONFIRMED = "CONFIRMED";
  String STATUS_FAILED = "FAILED";
  String STATUS_STALE = "STALE";

  int MAX_PAGE_SIZE = 50;
  int MAX_PRIORITY_ITEMS = 200;

  /** 保存任务并生成预览快照；预览即失败时任务以 FAILED 落库，失败原因进摘要。 */
  TaskView save(TaskCommand command);

  TaskPage tasks(UUID schoolId, String status, int page, int size);

  TaskView task(UUID id);

  /** 按任务保存的请求在当前数据上重算；原任务若还是 PREVIEW 则标记为 STALE。 */
  TaskView rerun(UUID id, UUID requestId);

  /** 按保存的请求执行确认；失败时任务保持原状态并抛出新的冲突码。 */
  ConfirmOutcome confirm(UUID id, UUID requestId);

  /** 教室优先序的维护视图：含容量与当前优先级，供设置页直接改序。 */
  List<RoomPriorityView> rooms(UUID schoolId, UUID campusId);

  RoomPriorityResult saveRoomPriority(RoomPriorityCommand command);

  /**
   * 一次保存任务的入参：kind 为 SINGLE 时只用 classId/rule，为 BATCH 时只用 items。
   *
   * <p>schoolId 可省略；单班任务以班级归属学校为准，给出但与班级不符时拒绝。
   */
  record TaskCommand(
      UUID requestId,
      String kind,
      UUID schoolId,
      UUID classId,
      ScheduleRule rule,
      List<ScheduleBatchItem> items) {
    public TaskCommand {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  /** 任务视图：previewJson/summaryJson 是保存时的快照文本，由接口层转成 JSON 返回。 */
  record TaskView(
      UUID id,
      UUID schoolId,
      String kind,
      String status,
      String createdAt,
      String confirmedAt,
      UUID rerunOf,
      String previewJson,
      String summaryJson,
      long version) {}

  record TaskPage(List<TaskView> items, int total, int page, int size) {
    public TaskPage {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  /** 确认结果：任务新状态与本次实际写入/跳过的课次数，跳过明细保留原始 reason。 */
  record ConfirmOutcome(
      TaskView task, int created, int skipped, List<String> skippedEntries) {
    public ConfirmOutcome {
      skippedEntries = skippedEntries == null ? List.of() : List.copyOf(skippedEntries);
    }
  }

  record RoomPriorityView(
      UUID id,
      String name,
      String code,
      String campusName,
      Integer capacity,
      int priority) {}

  record RoomPriorityItem(UUID roomId, int priority) {}

  record RoomPriorityCommand(UUID requestId, UUID schoolId, List<RoomPriorityItem> items) {
    public RoomPriorityCommand {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  record RoomPriorityResult(int updated, List<RoomPriorityView> rooms) {
    public RoomPriorityResult {
      rooms = rooms == null ? List.of() : List.copyOf(rooms);
    }
  }
}
