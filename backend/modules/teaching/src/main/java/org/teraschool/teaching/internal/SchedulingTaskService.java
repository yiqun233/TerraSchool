package org.teraschool.teaching.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.RoomTeachingAccess;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.ScheduleBatchItem;
import org.teraschool.teaching.api.ScheduleBatchPreview;
import org.teraschool.teaching.api.ScheduleBatchRequest;
import org.teraschool.teaching.api.ScheduleBatchResult;
import org.teraschool.teaching.api.ScheduleConflict;
import org.teraschool.teaching.api.SchedulePreview;
import org.teraschool.teaching.api.ScheduleResult;
import org.teraschool.teaching.api.ScheduleRule;
import org.teraschool.teaching.api.ScheduleSlot;
import org.teraschool.teaching.api.SchedulingOperations;
import org.teraschool.teaching.api.SchedulingTaskOperations;
import org.teraschool.teaching.api.TeachingConflict;
import tools.jackson.databind.json.JsonMapper;

/**
 * 自动排课任务与教室优先序实现。
 *
 * <p>任务把「一次排课请求 + 当时的预览快照 + 失败解释摘要」保存成可复查、可重跑、可确认的记录：
 * 预览只是当时的判断，确认永远按保存的请求在当次数据上重算，因此两次之间新增的冲突仍会在确认时被拦下；
 * 确认失败时任务保持 PREVIEW，绝不留下半确认的假象。
 *
 * <p>读用 TEACHING_READ 的学校范围；写用 TEACHING_MAINTAIN，先取机构锁再复核，
 * 并用「请求号 + 完整指纹」保证原样重试幂等：同号不同事实一律 IDEMPOTENCY_MISMATCH。
 */
@Service
class SchedulingTaskService implements SchedulingTaskOperations {
  private static final String COLUMNS =
      "id,school_id,request_id,kind,status,request_json,preview_json,summary_json,created_at,"
          + "confirmed_at,rerun_of,version,fingerprint,confirm_request_id,confirm_fingerprint";

  private static final String ROOM_PRIORITY_KIND = "ROOM_PRIORITY";

  /** 与一次性批量排课的班级数上限保持一致，任务不额外放大这个范围。 */
  private static final int MAX_BATCH_CLASSES = 20;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final SchedulingOperations scheduling;
  private final RoomTeachingAccess roomAccess;
  private final JsonMapper json = JsonMapper.builder().build();

  SchedulingTaskService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      SchedulingOperations scheduling,
      RoomTeachingAccess roomAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.scheduling = scheduling;
    this.roomAccess = roomAccess;
  }

  // ---------------------------------------------------------------- 任务

  @Override
  public TaskView save(TaskCommand command) {
    if (command == null) throw new IllegalArgumentException("缺少排课任务");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var kind = kind(command.kind());
    var payload = payload(kind, command);
    var requestJson = writeJson(payload);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      // 只读的幂等检查单独走一次事务：原样重放直接返回旧任务，不再重算预览。
      var replay =
          tx.execute(
              actor.tenantId(),
              () -> {
                var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
                var schoolId = resolveSchool(verified, kind, payload, command.schoolId());
                var fingerprint = fingerprint("scheduling-task", kind, schoolId, requestJson);
                var previous = previousTask(verified, command.requestId());
                if (previous == null) return null;
                if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                  throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
                return view(previous);
              });
      if (replay != null) return replay;
      // 预览自己开事务；必须放在写事务之外，排课冲突才不会把写入事务标成 rollback-only。
      var snapshot = preview(kind, payload);
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var schoolId = resolveSchool(verified, kind, payload, command.schoolId());
            // 同一请求号只能对应一个事实：同租户写入串行化后，指纹仍参与重放判定。
            var fingerprint = fingerprint("scheduling-task", kind, schoolId, requestJson);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.scheduling_task"
                    + "(id,tenant_id,school_id,request_id,kind,request_json,preview_json,summary_json,"
                    + "status,fingerprint,created_by,version)"
                    + " values (?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?,?,0)",
                id,
                verified.tenantId(),
                schoolId,
                command.requestId(),
                kind,
                requestJson,
                snapshot.previewJson(),
                snapshot.summaryJson(),
                snapshot.status(),
                fingerprint,
                verified.accountId());
            audit(
                verified,
                "SCHEDULING_TASK_SAVED",
                id,
                schoolId,
                "kind:" + kind + ";status:" + snapshot.status());
            return view(loadTask(verified.tenantId(), id));
          });
    }
  }

  @Override
  public TaskPage tasks(UUID schoolId, String status, int page, int size) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var wanted = status == null || status.isBlank() ? null : status.trim();
    if (wanted != null && !PREVIEW_STATUSES.contains(wanted))
      throw new IllegalArgumentException("任务状态无效");
    var pageNumber = page < 1 ? 1 : page;
    var pageSize = size < 1 ? 20 : Math.min(size, MAX_PAGE_SIZE);
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的排课任务查看权限");
          var filter = wanted == null ? "" : " and status=?";
          var args = new ArrayList<Object>();
          args.add(verified.tenantId());
          args.add(schoolId);
          if (wanted != null) args.add(wanted);
          var totalRow =
              sql.fetchOne(
                  "select count(*) as total from teaching.scheduling_task"
                      + " where tenant_id=? and school_id=?"
                      + filter,
                  args.toArray());
          var total = totalRow == null ? 0 : totalRow.get("total", Long.class).intValue();
          var pageArgs = new ArrayList<Object>(args);
          pageArgs.add(pageSize);
          pageArgs.add((pageNumber - 1) * pageSize);
          var rows =
              sql.fetch(
                  "select "
                      + COLUMNS
                      + " from teaching.scheduling_task where tenant_id=? and school_id=?"
                      + filter
                      + " order by created_at desc,id desc limit ? offset ?",
                  pageArgs.toArray());
          var items = new ArrayList<TaskView>(rows.size());
          for (var row : rows) items.add(view(row));
          return new TaskPage(items, total, pageNumber, pageSize);
        });
  }

  @Override
  public TaskView task(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要任务");
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          var row = loadTask(verified.tenantId(), id);
          if (row == null) throw new AccessDeniedException("排课任务不存在或不可访问");
          if (!verified.readableSchoolIds().contains(row.get("school_id", UUID.class)))
            throw new AccessDeniedException("无该学校的排课任务查看权限");
          return view(row);
        });
  }

  @Override
  public TaskView rerun(UUID id, UUID requestId) {
    if (id == null) throw new IllegalArgumentException("需要任务");
    if (requestId == null) throw new IllegalArgumentException("需要请求号");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var original = requireTask(verified, id);
            var fingerprint = fingerprint("scheduling-task-rerun", id);
            var previous = previousTask(verified, requestId);
            if (previous != null) {
              if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return view(previous);
            }
            var kind = original.get("kind", String.class);
            var payload = decode(Objects.toString(original.get("request_json"), null));
            var schoolId = original.get("school_id", UUID.class);
            var snapshot = preview(kind, payload);
            // 重跑后旧任务不再是「唯一最新判断」：还停在 PREVIEW 的旧任务降级为 STALE，已确认的不动。
            sql.execute(
                "update teaching.scheduling_task set status='STALE',version=version+1"
                    + " where tenant_id=? and id=? and status='PREVIEW'",
                verified.tenantId(),
                id);
            var newId = UUID.randomUUID();
            sql.execute(
                "insert into teaching.scheduling_task"
                    + "(id,tenant_id,school_id,request_id,kind,request_json,preview_json,summary_json,"
                    + "status,fingerprint,created_by,rerun_of,version)"
                    + " values (?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?,?,?,0)",
                newId,
                verified.tenantId(),
                schoolId,
                requestId,
                kind,
                writeJson(payload),
                snapshot.previewJson(),
                snapshot.summaryJson(),
                snapshot.status(),
                fingerprint,
                verified.accountId(),
                id);
            audit(
                verified,
                "SCHEDULING_TASK_RERUN",
                newId,
                schoolId,
                "rerun_of:" + id + ";status:" + snapshot.status());
            return view(loadTask(verified.tenantId(), newId));
          });
    }
  }

  @Override
  public ConfirmOutcome confirm(UUID id, UUID requestId) {
    if (id == null) throw new IllegalArgumentException("需要任务");
    if (requestId == null) throw new IllegalArgumentException("需要请求号");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var row = requireTask(verified, id);
            var fingerprint = fingerprint("scheduling-task-confirm", id);
            var status = row.get("status", String.class);
            if (STATUS_CONFIRMED.equals(status)) {
              // 已确认的任务只接受同一请求号的原样重放，换请求号说明调用方以为还没确认。
              var confirmedRequest = row.get("confirm_request_id", UUID.class);
              if (requestId.equals(confirmedRequest)
                  && fingerprint.equals(row.get("confirm_fingerprint", String.class))) {
                var summary =
                    summary(Objects.toString(row.get("summary_json"), null));
                return new ConfirmOutcome(
                    view(row),
                    summary == null || summary.confirmedCreated() == null
                        ? 0
                        : summary.confirmedCreated(),
                    summary == null || summary.confirmedSkipped() == null
                        ? 0
                        : summary.confirmedSkipped(),
                    List.of());
              }
              throw new TeachingConflict("SCHEDULING_TASK_ALREADY_CONFIRMED");
            }
            if (STATUS_FAILED.equals(status))
              throw new TeachingConflict("SCHEDULING_TASK_NOT_PREVIEW");
            if (STATUS_STALE.equals(status)) throw new TeachingConflict("SCHEDULING_TASK_STALE");
            var kind = row.get("kind", String.class);
            var payload = decode(Objects.toString(row.get("request_json"), null));
            int created;
            int skipped;
            List<String> entries;
            if (KIND_SINGLE.equals(kind)) {
              var result = scheduling.confirm(payload.classId(), payload.rule());
              created = result.created();
              skipped = result.skipped();
              entries = result.skippedDates();
            } else {
              var result = scheduling.confirmBatch(new ScheduleBatchRequest(payload.items()));
              created = result.created();
              skipped = result.skipped();
              entries = skippedEntries(result);
            }
            var summaryJson =
                withConfirm(
                    kind,
                    Objects.toString(row.get("summary_json"), null),
                    created,
                    skipped);
            var schoolId = row.get("school_id", UUID.class);
            sql.execute(
                "update teaching.scheduling_task set status='CONFIRMED',"
                    + "confirmed_at=now(),confirm_request_id=?,confirm_fingerprint=?,"
                    + "summary_json=?::jsonb,version=version+1"
                    + " where tenant_id=? and id=?",
                requestId,
                fingerprint,
                summaryJson,
                verified.tenantId(),
                id);
            audit(
                verified,
                "SCHEDULING_TASK_CONFIRMED",
                id,
                schoolId,
                "created:" + created + ";skipped:" + skipped);
            return new ConfirmOutcome(
                view(loadTask(verified.tenantId(), id)), created, skipped, entries);
          });
    }
  }

  // ---------------------------------------------------------------- 教室优先序

  @Override
  public List<RoomPriorityView> rooms(UUID schoolId, UUID campusId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的教室查看权限");
          return roomAccess.candidates(schoolId, campusId, null, 500, false).stream()
              .map(SchedulingTaskService::roomView)
              .toList();
        });
  }

  @Override
  public RoomPriorityResult saveRoomPriority(RoomPriorityCommand command) {
    if (command == null) throw new IllegalArgumentException("缺少教室优先序");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var items = command.items();
    if (items.isEmpty()) throw new IllegalArgumentException("需要至少一个教室");
    if (items.size() > MAX_PRIORITY_ITEMS)
      throw new IllegalArgumentException("一次最多维护 " + MAX_PRIORITY_ITEMS + " 个教室的优先序");
    var priorities = new LinkedHashMap<UUID, Integer>();
    for (var item : items) {
      if (item == null || item.roomId() == null) throw new IllegalArgumentException("每个教室都需要 id");
      if (item.priority() < 1 || item.priority() > 9999)
        throw new IllegalArgumentException("教室优先序必须在 1 到 9999 之间");
      if (priorities.putIfAbsent(item.roomId(), item.priority()) != null)
        throw new IllegalArgumentException("同一教室不能重复提交优先序");
    }
    var fingerprint =
        fingerprint("room-priority", command.schoolId(), priorityKey(priorities));
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            requireWritableSchool(verified, command.schoolId());
            var accessible =
                roomAccess.accessibleRoomIds(command.schoolId(), priorities.keySet(), true);
            if (!accessible.containsAll(priorities.keySet()))
              throw new AccessDeniedException("教室不存在或不可维护");
            var previous =
                sql.fetchOne(
                    "select kind,fingerprint from teaching.creation_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!ROOM_PRIORITY_KIND.equals(previous.get("kind", String.class))
                  || !fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              // 原样重放：不重复写库、不重复审计，直接回当前顺序。
              return new RoomPriorityResult(
                  priorities.size(), roomsOf(command.schoolId(), null, false));
            }
            int updated = 0;
            for (var entry : priorities.entrySet()) {
              updated +=
                  sql.execute(
                      "update organization.room set priority=?,version=version+1"
                          + " where tenant_id=? and school_id=? and id=?",
                      entry.getValue(),
                      verified.tenantId(),
                      command.schoolId(),
                      entry.getKey());
            }
            if (updated != priorities.size())
              throw new AccessDeniedException("教室不存在或不可维护");
            sql.execute(
                "insert into teaching.creation_request"
                    + "(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
                    + " values (?,?,?,?,?,?)",
                verified.tenantId(),
                verified.accountId(),
                command.requestId(),
                ROOM_PRIORITY_KIND,
                command.schoolId(),
                fingerprint);
            audit(
                verified,
                "ROOM_PRIORITY_UPDATED",
                command.schoolId(),
                command.schoolId(),
                "rooms:" + updated);
            return new RoomPriorityResult(
                updated, roomsOf(command.schoolId(), null, false));
          });
    }
  }

  // ---------------------------------------------------------------- 内部

  private static final List<String> PREVIEW_STATUSES =
      List.of(STATUS_PREVIEW, STATUS_CONFIRMED, STATUS_FAILED, STATUS_STALE);

  /** 一次预览快照：落库的三个 JSON/状态列。 */
  private record Snapshot(String previewJson, String summaryJson, String status) {}

  /** 保存的请求正文；single 与 batch 共用同一个信封，方便重跑与确认原样解码。 */
  private record Payload(UUID classId, ScheduleRule rule, List<ScheduleBatchItem> items) {
    Payload {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  /** 预览失败时的快照，只保留冲突码，不回滚成结构化排课记录。 */
  private record FailurePreview(String error) {}

  private record ReasonGroup(String reason, String severity, int count, String advice) {}

  /**
   * 失败解释摘要：可用/不可用时段总数 + 按原因聚合的条数与中文建议。
   *
   * <p>确认成功后额外写入实际创建/跳过课次，供同一请求号重放时如实复述结果。
   */
  private record Summary(
      String kind,
      int classCount,
      int total,
      int available,
      int unavailable,
      List<ReasonGroup> reasons,
      String error,
      Integer confirmedCreated,
      Integer confirmedSkipped) {
    Summary {
      reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }
  }

  private String kind(String raw) {
    if (raw == null || raw.isBlank()) throw new IllegalArgumentException("需要任务类型");
    var value = raw.trim();
    if (!KIND_SINGLE.equals(value) && !KIND_BATCH.equals(value))
      throw new IllegalArgumentException("任务类型无效");
    return value;
  }

  private Payload payload(String kind, TaskCommand command) {
    if (KIND_SINGLE.equals(kind)) {
      if (command.classId() == null) throw new IllegalArgumentException("需要班级");
      if (command.rule() == null) throw new IllegalArgumentException("需要排课规则");
      objective(command.rule());
      return new Payload(command.classId(), command.rule(), List.of());
    }
    var items = command.items();
    if (items.isEmpty()) throw new IllegalArgumentException("需要排课项");
    if (items.size() > MAX_BATCH_CLASSES)
      throw new IllegalArgumentException("批量排课最多 " + MAX_BATCH_CLASSES + " 个班级");
    for (var item : items) {
      if (item == null || item.classId() == null || item.rule() == null)
        throw new IllegalArgumentException("每个排课项都需要班级和规则");
      objective(item.rule());
    }
    return new Payload(null, null, items);
  }

  /** 优化目标只接受两个取值；默认由 ScheduleRule 的便捷构造器填 MAXIMIZE_DAYS。 */
  private static void objective(ScheduleRule rule) {
    var value = rule.objective();
    if (value == null || value.isBlank()) return;
    if (!ScheduleRule.MAXIMIZE_DAYS.equals(value) && !ScheduleRule.COMPACT.equals(value))
      throw new IllegalArgumentException("排课优化目标无效");
  }

  private UUID resolveSchool(Actor verified, String kind, Payload payload, UUID requested) {
    var firstClass = KIND_SINGLE.equals(kind) ? payload.classId() : payload.items().get(0).classId();
    var schoolId = schoolOf(firstClass);
    if (KIND_BATCH.equals(kind))
      for (var item : payload.items())
        if (!schoolId.equals(schoolOf(item.classId())))
          throw new TeachingConflict("SCHEDULING_TASK_SCHOOL_MISMATCH");
    if (requested != null && !requested.equals(schoolId))
      throw new TeachingConflict("SCHEDULING_TASK_SCHOOL_MISMATCH");
    if (!verified.schools().contains(schoolId))
      throw new AccessDeniedException("无该班级学校的排课权限");
    return schoolId;
  }

  private UUID schoolOf(UUID classId) {
    var row = sql.fetchOne("select school_id from teaching.class where id=?", classId);
    if (row == null) throw new AccessDeniedException("班级不存在或不可访问");
    return row.get("school_id", UUID.class);
  }

  /** 重算一次预览；排课冲突不抛给调用方，而是落成 FAILED 任务并带上失败解释。 */
  private Snapshot preview(String kind, Payload payload) {
    try {
      if (KIND_SINGLE.equals(kind)) {
        var preview = scheduling.preview(payload.classId(), payload.rule());
        return new Snapshot(
            writeJson(preview), writeJson(singleSummary(preview)), STATUS_PREVIEW);
      }
      var preview = scheduling.previewBatch(new ScheduleBatchRequest(payload.items()));
      return new Snapshot(writeJson(preview), writeJson(batchSummary(preview)), STATUS_PREVIEW);
    } catch (ScheduleConflict conflict) {
      var summary =
          new Summary(
              kind,
              KIND_BATCH.equals(kind) ? payload.items().size() : 1,
              0,
              0,
              0,
              List.of(new ReasonGroup(conflict.code(), "ERROR", 1, advice(conflict.code()))),
              conflict.code(),
              null,
              null);
      return new Snapshot(
          writeJson(new FailurePreview(conflict.code())),
          writeJson(summary),
          STATUS_FAILED);
    }
  }

  private static Summary singleSummary(SchedulePreview preview) {
    var groups = new LinkedHashMap<String, int[]>();
    for (var slot : preview.slots()) collect(groups, slot);
    return new Summary(
        KIND_SINGLE,
        1,
        preview.total(),
        preview.available(),
        preview.skipped(),
        reasonGroups(groups),
        null,
        null,
        null);
  }

  private static Summary batchSummary(ScheduleBatchPreview preview) {
    var groups = new LinkedHashMap<String, int[]>();
    int total = 0;
    int available = 0;
    int unavailable = 0;
    for (var entry : preview.classes()) {
      total += entry.total();
      available += entry.available();
      unavailable += entry.skipped();
      for (var slot : entry.slots()) collect(groups, slot);
    }
    return new Summary(
        KIND_BATCH,
        preview.classes().size(),
        total,
        available,
        unavailable,
        reasonGroups(groups),
        null,
        null,
        null);
  }

  /** 一个时段可能同时带多个告警（以分号拼接），逐条计数；硬冲突优先于告警。 */
  private static void collect(Map<String, int[]> groups, ScheduleSlot slot) {
    var reason = slot.reason();
    if (reason == null || reason.isBlank()) return;
    for (var token : reason.split(";")) {
      if (token.isBlank()) continue;
      var state = groups.computeIfAbsent(token.trim(), key -> new int[2]);
      state[0]++;
      if (!slot.available() || "HARD".equals(slot.severity())) state[1] = 1;
    }
  }

  private static List<ReasonGroup> reasonGroups(Map<String, int[]> groups) {
    return groups.entrySet().stream()
        .map(
            entry ->
                new ReasonGroup(
                    entry.getKey(),
                    entry.getValue()[1] == 1 ? "HARD" : "WARN",
                    entry.getValue()[0],
                    advice(entry.getKey())))
        .sorted(
            Comparator.comparingInt(ReasonGroup::count)
                .reversed()
                .thenComparing(ReasonGroup::reason))
        .toList();
  }

  /** 每类原因一句中文建议，帮助教务直接判断下一步该改什么。 */
  private static String advice(String reason) {
    return switch (reason) {
      case "ROOM_CAPACITY_INSUFFICIENT" -> "教室容量小于班级人数，请换更大的教室或核对班级人数";
      case "ROOM_CAPACITY_UNKNOWN" -> "教室容量未维护，请人工核对";
      case "NO_ROOM_CANDIDATE" -> "没有可用教室，请维护教室或放宽校区范围";
      case "NO_TEACHER_CANDIDATE" -> "没有可用教师，请维护教师可授时段或资质";
      case "TEACHER_NOT_QUALIFIED_FOR_COURSE" -> "教师未具备该课程资质，请调整任课教师或资质";
      case "SCHOOL_CLOSED" -> "该日学校整日停课，请改期或先取消校历停课";
      case "CLASS_REST_DAY_CONFLICT" -> "该日是班级休息日，请改期或先移除休息日";
      case "LESSON_OUTSIDE_CLASS_PLAN" -> "该日不在班级计划周期内，请调整班级计划起止日期";
      case "TEACHER_UNAVAILABLE" -> "教师当时段不可授课，请调整时段或教师可授时段";
      case "TEACHER_AVAILABILITY" -> "教师可授时段与实际排课不一致，请核对教师可授时段";
      case "TEACHER_CLASH" -> "教师同时段已有其他课，请换时段或换教师";
      case "TEACHER_MIN_GAP" -> "两次课间隔过短，请错开时段";
      case "ROOM_CLASH" -> "教室同时段已被占用，请换教室或换时段";
      case "ROOM_UNAVAILABLE" -> "教室当时段不可用，请换教室或先解除教室占用";
      case "LESSON_OVERLAP" -> "班级同时段已有课次，请换时段";
      case "DUPLICATE" -> "同一天重复排课，请检查规则与已有课次";
      case "CLASS_NOT_ACTIVE" -> "班级不在可排课状态，请先开班或解除锁定";
      case "CLASS_SCHEDULE_LOCKED" -> "班级课表已锁定，请先解锁再排课";
      default -> "该时段存在排课冲突，请人工核对资源与校历";
    };
  }

  private TaskView view(Record row) {
    return new TaskView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("kind", String.class),
        row.get("status", String.class),
        text(row.get("created_at", OffsetDateTime.class)),
        text(row.get("confirmed_at", OffsetDateTime.class)),
        row.get("rerun_of", UUID.class),
        Objects.toString(row.get("preview_json"), null),
        Objects.toString(row.get("summary_json"), null),
        row.get("version", Long.class) == null ? 0L : row.get("version", Long.class));
  }

  private static RoomPriorityView roomView(RoomTeachingAccess.Candidate candidate) {
    return new RoomPriorityView(
        candidate.id(),
        candidate.name(),
        candidate.code(),
        candidate.campusName(),
        candidate.capacity(),
        candidate.priority());
  }

  private List<RoomPriorityView> roomsOf(UUID schoolId, UUID campusId, boolean maintenance) {
    return roomAccess.candidates(schoolId, campusId, null, 500, maintenance).stream()
        .map(SchedulingTaskService::roomView)
        .toList();
  }

  private Record loadTask(UUID tenantId, UUID id) {
    return sql.fetchOne(
        "select " + COLUMNS + " from teaching.scheduling_task where tenant_id=? and id=?",
        tenantId,
        id);
  }

  private Record requireTask(Actor actor, UUID id) {
    var row = loadTask(actor.tenantId(), id);
    if (row == null) throw new AccessDeniedException("排课任务不存在或不可访问");
    if (!actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("无该学校的排课任务权限");
    return row;
  }

  private Record previousTask(Actor actor, UUID requestId) {
    return sql.fetchOne(
        "select "
            + COLUMNS
            + " from teaching.scheduling_task where tenant_id=? and created_by=? and request_id=?",
        actor.tenantId(),
        actor.accountId(),
        requestId);
  }

  private void requireWritableSchool(Actor verified, UUID schoolId) {
    if (!verified.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务维护权限");
    if (!schools.require(schoolId).active())
      throw new AccessDeniedException("学校已停用，不能维护教室优先序");
  }

  private Payload decode(String requestJson) {
    if (requestJson == null || requestJson.isBlank())
      throw new IllegalStateException("排课任务缺少请求快照");
    return json.readValue(requestJson, Payload.class);
  }

  private Summary summary(String summaryJson) {
    if (summaryJson == null || summaryJson.isBlank()) return null;
    return json.readValue(summaryJson, Summary.class);
  }

  private String withConfirm(String kind, String summaryJson, int created, int skipped) {
    var previous = summary(summaryJson);
    var base =
        previous == null
            ? new Summary(kind, KIND_BATCH.equals(kind) ? 0 : 1, 0, 0, 0, List.of(), null, null, null)
            : previous;
    return writeJson(
        new Summary(
            base.kind(),
            base.classCount(),
            base.total(),
            base.available(),
            base.unavailable(),
            base.reasons(),
            base.error(),
            created,
            skipped));
  }

  private static List<String> skippedEntries(ScheduleBatchResult result) {
    var entries = new ArrayList<String>();
    for (var entry : result.classes())
      for (var skippedDate : entry.result().skippedDates())
        entries.add(entry.classId() + ":" + skippedDate);
    return entries;
  }

  private String writeJson(Object value) {
    return json.writeValueAsString(value);
  }

  private static String text(OffsetDateTime value) {
    return value == null ? null : value.toString();
  }

  private static String priorityKey(Map<UUID, Integer> priorities) {
    var builder = new StringBuilder();
    priorities.forEach(
        (roomId, priority) -> builder.append(roomId).append(':').append(priority).append(';'));
    return builder.toString();
  }

  private void audit(Actor actor, String action, UUID resource, UUID school, String fields) {
    sql.execute(
        "insert into audit.teaching_event"
            + "(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        fields,
        RequestTrace.id());
  }

  private static String fingerprint(Object... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      var builder = new StringBuilder();
      for (var part : parts) builder.append(Objects.toString(part, "")).append('\n');
      return HexFormat.of()
          .formatHex(digest.digest(builder.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }
}
