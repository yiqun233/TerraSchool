package org.teraschool.server;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.teaching.api.SchedulingTaskOperations;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 排课任务的 HTTP 适配：保存预览快照、重跑、确认与教室优先序都在应用服务内完成授权与校验。 */
@RestController
@RequestMapping(produces = "application/json")
class SchedulingTaskHttp {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final SchedulingTaskOperations tasks;

  SchedulingTaskHttp(SchedulingTaskOperations tasks) {
    this.tasks = tasks;
  }

  /** 保存一次排课预览：返回任务号、预览快照与失败解释。 */
  @PostMapping(value = "/api/teaching/scheduling-tasks", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  SchedulingTaskOperations.TaskView save(
      @RequestBody SchedulingTaskOperations.TaskCommand command) {
    return tasks.save(command);
  }

  @GetMapping("/api/teaching/scheduling-tasks")
  TaskPageResponse list(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String status,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int size) {
    var result = tasks.tasks(schoolId, status, page, size);
    var items = new ArrayList<TaskResponse>(result.items().size());
    for (var item : result.items()) items.add(TaskResponse.of(item));
    return new TaskPageResponse(items, result.total(), result.page(), result.size());
  }

  @GetMapping("/api/teaching/scheduling-tasks/{id}")
  TaskResponse task(@PathVariable UUID id) {
    return TaskResponse.of(tasks.task(id));
  }

  /** 按当前校历与资源重算预览，原任务标记为过期。 */
  @PostMapping(value = "/api/teaching/scheduling-tasks/{id}/rerun", consumes = "application/json")
  TaskResponse rerun(@PathVariable UUID id, @RequestBody RequestIdCommand command) {
    return TaskResponse.of(tasks.rerun(id, command.requestId()));
  }

  /** 用保存的请求快照确认排课；冲突时任务保持预览态并原样返回冲突码。 */
  @PostMapping(value = "/api/teaching/scheduling-tasks/{id}/confirm", consumes = "application/json")
  ConfirmResponse confirm(@PathVariable UUID id, @RequestBody RequestIdCommand command) {
    var outcome = tasks.confirm(id, command.requestId());
    return new ConfirmResponse(
        TaskResponse.of(outcome.task()),
        outcome.created(),
        outcome.skipped(),
        outcome.skippedEntries());
  }

  /** 教室候选清单：带出优先级，供优先序维护使用。 */
  @GetMapping("/api/teaching/rooms")
  List<SchedulingTaskOperations.RoomPriorityView> rooms(
      @RequestParam UUID schoolId, @RequestParam(required = false) UUID campusId) {
    return tasks.rooms(schoolId, campusId);
  }

  /** 批量调整教室优先序，小值优先。 */
  @PostMapping(value = "/api/teaching/rooms/priority", consumes = "application/json")
  SchedulingTaskOperations.RoomPriorityResult saveRoomPriority(
      @RequestBody SchedulingTaskOperations.RoomPriorityCommand command) {
    return tasks.saveRoomPriority(command);
  }

  /** 只带请求号的命令体：重跑与确认都用它做幂等。 */
  record RequestIdCommand(UUID requestId) {}

  record TaskPageResponse(List<TaskResponse> items, int total, int page, int size) {}

  record ConfirmResponse(
      TaskResponse task, int created, int skipped, List<String> skippedEntries) {}

  /** 任务视图：预览与摘要以 JSON 快照原样返回，前端据此渲染失败解释。 */
  record TaskResponse(
      UUID id,
      UUID schoolId,
      String kind,
      String status,
      String createdAt,
      String confirmedAt,
      UUID rerunOf,
      JsonNode preview,
      JsonNode summary,
      long version) {
    static TaskResponse of(SchedulingTaskOperations.TaskView view) {
      return new TaskResponse(
          view.id(),
          view.schoolId(),
          view.kind(),
          view.status(),
          view.createdAt(),
          view.confirmedAt(),
          view.rerunOf(),
          parse(view.previewJson()),
          parse(view.summaryJson()),
          view.version());
    }

    private static JsonNode parse(String text) {
      return text == null || text.isBlank() ? null : JSON.readTree(text);
    }
  }
}
