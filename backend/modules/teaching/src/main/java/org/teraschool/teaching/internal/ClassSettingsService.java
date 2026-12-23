package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuthorizationEligibility;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.ClassSettingsOperations;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 班级设置写读实现：基本信息/责任人/备注、续期、名册统计与成员历史、课程计划、教师候选、 取消影响预览与重新开班。
 *
 * <p>读用 TEACHING_READ 的学校范围，写用 TEACHING_MAINTAIN（重新开班用 CLASS_LIFECYCLE）并先取机构锁 再复核；所有写命令用“请求号 +
 * 完整指纹”保证原样重试幂等，版本号不符直接拒绝。
 */
@Service
class ClassSettingsService implements ClassSettingsOperations {
  private static final int MAX_MEMBER_PAGE = 200;
  private static final int MAX_TEACHER_CANDIDATES = 100;
  private static final int MAX_PLAN_ITEMS = 100;
  private static final int MAX_OWNER_OPTIONS = 200;
  private static final String ACTION_SETTINGS = "SETTINGS";
  private static final String ACTION_EXTEND_PLAN = "EXTEND_PLAN";
  private static final String ACTION_CURRICULUM_PLAN = "CURRICULUM_PLAN";
  private static final String ACTION_TEACHER_CANDIDATES = "TEACHER_CANDIDATES";
  private static final String ACTION_REOPEN = "REOPEN";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final AuthorizationEligibility eligibility;
  private final TeachingClock clock;

  ClassSettingsService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      AuthorizationEligibility eligibility,
      TeachingClock clock) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.eligibility = eligibility;
    this.clock = clock;
  }

  // ---------------------------------------------------------------- 读：班级设置

  @Override
  public ClassSettingsView classSettings(UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            requireClass(verified, classId);
            return settingsView(classId);
          });
    }
  }

  @Override
  public List<OwnerOption> ownerOptions(UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var cls = requireClass(verified, classId);
            var schoolId = cls.get("school_id", UUID.class);
            // 账号查询接口要求 AUTHORIZATION_MANAGE，教务维护人取不到；这里按“同校 TEACHING_READ”
            // 用身份模块的权威算法筛责任人候选，先按权限行收窄再逐个复核。
            var rows =
                sql.fetch(
                    "select distinct a.id,a.login from identity.account a"
                        + " join identity.active_account_permission p"
                        + " on p.tenant_id=a.tenant_id and p.account_id=a.id"
                        + " where a.tenant_id=? and a.active and p.action='TEACHING_READ'"
                        + " and p.effect='ALLOW' order by a.login,a.id limit 500",
                    verified.tenantId());
            var out = new ArrayList<OwnerOption>();
            for (var row : rows) {
              var accountId = row.get("id", UUID.class);
              if (!eligibility.hasActionAtSchool(accountId, "TEACHING_READ", schoolId)) continue;
              out.add(new OwnerOption(accountId, row.get("login", String.class)));
              if (out.size() >= MAX_OWNER_OPTIONS) break;
            }
            return List.copyOf(out);
          });
    }
  }

  // ---------------------------------------------------------------- 写：班级设置

  @Override
  public ClassSettingsView updateClassSettings(UUID classId, UpdateClassSettings command) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    if (command == null) throw new IllegalArgumentException("缺少班级设置");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var newName = command.name() == null ? null : trim(command.name(), 100, "班级名称");
    if (command.name() != null && newName == null) throw new IllegalArgumentException("班级名称不能为空");
    // 备注允许显式清空：null 表示不改，空串表示清空。
    var noteGiven = command.note() != null;
    var newNote = noteGiven ? trim(command.note(), 500, "备注") : null;
    // 责任人同样支持清空：null 表示不改，空串表示取消责任人。
    var ownerGiven = command.ownerAccountId() != null;
    var ownerCleared = ownerGiven && command.ownerAccountId().isBlank();
    var requestedOwner = ownerGiven && !ownerCleared ? accountId(command.ownerAccountId()) : null;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var cls = classRow(classId);
            if (cls == null || !verified.schools().contains(cls.get("school_id", UUID.class)))
              throw new AccessDeniedException("班级不存在或不可访问");
            var schoolId = cls.get("school_id", UUID.class);
            var status = cls.get("status", String.class);
            var fingerprint =
                fingerprint(
                    ACTION_SETTINGS,
                    classId,
                    command.expectedVersion(),
                    newName,
                    command.ownerAccountId(),
                    noteGiven ? Objects.toString(newNote, "") : "<keep>");
            if (replay(verified, command.requestId(), ACTION_SETTINGS, fingerprint))
              return settingsView(classId);
            if (!"DRAFT".equals(status) && !"ACTIVE".equals(status) && !"STARTED".equals(status))
              throw new TeachingConflict("CLASS_NOT_EDITABLE");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能维护班级设置");
            var version = cls.get("version", Long.class);
            if (version == null || version != command.expectedVersion())
              throw new TeachingConflict("VERSION_CONFLICT");
            var name = newName == null ? cls.get("name", String.class) : newName;
            var ownerId = ownerGiven ? requestedOwner : cls.get("owner_account_id", UUID.class);
            var note = noteGiven ? newNote : cls.get("note", String.class);
            if (requestedOwner != null) requireOwner(verified.tenantId(), schoolId, requestedOwner);
            try {
              sql.execute(
                  "update teaching.class set name=?,owner_account_id=?,note=?,version=version+1"
                      + " where id=? and version=?",
                  name,
                  ownerId,
                  note,
                  classId,
                  command.expectedVersion());
            } catch (RuntimeException error) {
              if (uniqueViolation(error)) throw new TeachingConflict("CLASS_NAME_EXISTS");
              throw error;
            }
            rememberRequest(
                verified.tenantId(),
                classId,
                ACTION_SETTINGS,
                command.requestId(),
                fingerprint,
                verified.accountId());
            audit(
                verified.tenantId(),
                verified.accountId(),
                "CLASS_SETTINGS_UPDATED",
                classId,
                schoolId,
                "name="
                    + name
                    + ";owner="
                    + Objects.toString(ownerId, "-")
                    + ";note="
                    + (note == null ? "-" : "set"));
            return settingsView(classId);
          });
    }
  }

  @Override
  public ClassSettingsView extendClassPlan(UUID classId, ExtendClassPlan command) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    if (command == null) throw new IllegalArgumentException("缺少续期命令");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var newEnds = date(command.newEndsOn(), "新的结束日期");
    var reason = trim(command.reason(), 200, "续期原因");
    if (reason == null) throw new IllegalArgumentException("需要续期原因");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var cls = classRow(classId);
            if (cls == null || !verified.schools().contains(cls.get("school_id", UUID.class)))
              throw new AccessDeniedException("班级不存在或不可访问");
            var schoolId = cls.get("school_id", UUID.class);
            var fingerprint =
                fingerprint(
                    ACTION_EXTEND_PLAN, classId, command.expectedVersion(), newEnds, reason);
            if (replay(verified, command.requestId(), ACTION_EXTEND_PLAN, fingerprint))
              return settingsView(classId);
            var status = cls.get("status", String.class);
            if (!"ACTIVE".equals(status) && !"STARTED".equals(status))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能维护班级计划");
            var version = cls.get("version", Long.class);
            if (version == null || version != command.expectedVersion())
              throw new TeachingConflict("VERSION_CONFLICT");
            var endsOn = cls.get("ends_on", LocalDate.class);
            var beginsOn = cls.get("begins_on", LocalDate.class);
            if (endsOn != null && !newEnds.isAfter(endsOn))
              throw new IllegalArgumentException("新的结束日期必须晚于当前结束日期");
            if (endsOn == null && beginsOn != null && newEnds.isBefore(beginsOn))
              throw new IllegalArgumentException("新的结束日期不能早于开始日期");
            // 续期只改结束日：已排课次不重排、不阻断，剩余课时由退费与补课流程处理。
            sql.execute(
                "update teaching.class set ends_on=?,version=version+1 where id=? and version=?",
                newEnds,
                classId,
                command.expectedVersion());
            rememberRequest(
                verified.tenantId(),
                classId,
                ACTION_EXTEND_PLAN,
                command.requestId(),
                fingerprint,
                verified.accountId());
            audit(
                verified.tenantId(),
                verified.accountId(),
                "CLASS_PLAN_EXTENDED",
                classId,
                schoolId,
                "ends_on=" + Objects.toString(endsOn, "-") + "->" + newEnds + ";reason=" + reason);
            return settingsView(classId);
          });
    }
  }

  @Override
  public ClassSettingsView reopenClass(UUID classId, ReopenClass command) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    if (command == null) throw new IllegalArgumentException("缺少重新开班命令");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var reason = trim(command.reason(), 200, "重新开班原因");
    if (reason == null) throw new IllegalArgumentException("需要重新开班原因");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("CLASS_LIFECYCLE");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("CLASS_LIFECYCLE");
            var cls = classRow(classId);
            if (cls == null || !verified.schools().contains(cls.get("school_id", UUID.class)))
              throw new AccessDeniedException("班级不存在或不可访问");
            var schoolId = cls.get("school_id", UUID.class);
            var fingerprint = fingerprint(ACTION_REOPEN, classId, reason);
            if (replay(verified, command.requestId(), ACTION_REOPEN, fingerprint))
              return settingsView(classId);
            var status = cls.get("status", String.class);
            if (!"CLOSED".equals(status)) throw new TeachingConflict("CLASS_NOT_CLOSED");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能重新开班");
            // 重新开班回到新班：成员关系不恢复，需重新审核与开班。
            sql.execute(
                "update teaching.class set status='ACTIVE',closed_at=null,version=version+1"
                    + " where id=? and status='CLOSED'",
                classId);
            rememberRequest(
                verified.tenantId(),
                classId,
                ACTION_REOPEN,
                command.requestId(),
                fingerprint,
                verified.accountId());
            audit(
                verified.tenantId(),
                verified.accountId(),
                "CLASS_REOPENED",
                classId,
                schoolId,
                "status=CLOSED->ACTIVE;reason=" + reason);
            return settingsView(classId);
          });
    }
  }

  // ---------------------------------------------------------------- 读：名册统计

  @Override
  public RosterStats rosterStats(UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var cls = requireClass(verified, classId);
            var active =
                count(
                    "select count(*) from teaching.enrollment_class where class_id=? and active",
                    classId);
            var left =
                count(
                    "select count(*) from teaching.enrollment_class where class_id=? and not active",
                    classId);
            var pending =
                count(
                    "select count(*) from teaching.class_preassignment"
                        + " where class_id=? and status='PENDING'",
                    classId);
            var capacity = cls.get("capacity", Integer.class);
            Integer remaining = capacity == null ? null : Math.max(0, capacity - active);
            var kinds = new ArrayList<LeftKindCount>();
            for (var row :
                sql.fetch(
                    "select left_kind,count(*) as total from teaching.enrollment_class"
                        + " where class_id=? and not active and left_kind is not null"
                        + " group by left_kind order by left_kind",
                    classId))
              kinds.add(
                  new LeftKindCount(
                      row.get("left_kind", String.class), row.get("total", Long.class).intValue()));
            return new RosterStats(
                active,
                left,
                pending,
                capacity,
                remaining,
                List.copyOf(kinds),
                progressRows(classId));
          });
    }
  }

  @Override
  public MemberHistoryPage memberHistory(UUID classId, int page, int size) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    if (page < 0) throw new IllegalArgumentException("页码不能为负");
    if (size < 1 || size > MAX_MEMBER_PAGE)
      throw new IllegalArgumentException("每页条数需在 1-" + MAX_MEMBER_PAGE + " 之间");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            requireClass(verified, classId);
            var total =
                count("select count(*) from teaching.enrollment_class where class_id=?", classId);
            var rows =
                sql.fetch(
                    "select ec.enrollment_id,ec.joined_on,ec.left_on,ec.left_kind,ec.left_reason,ec.active,"
                        + "s.name as student_name from teaching.enrollment_class ec"
                        + " join enrollment.enrollment e on e.tenant_id=ec.tenant_id and e.id=ec.enrollment_id"
                        + " join archive.student s on s.tenant_id=e.tenant_id and s.id=e.student_id"
                        + " where ec.class_id=? order by ec.active desc,ec.joined_on desc,ec.enrollment_id"
                        + " limit ? offset ?",
                    classId,
                    size,
                    page * size);
            var items = new ArrayList<MemberHistoryEntry>(rows.size());
            for (var row : rows)
              items.add(
                  new MemberHistoryEntry(
                      row.get("enrollment_id", UUID.class),
                      row.get("student_name", String.class),
                      row.get("joined_on", LocalDate.class).toString(),
                      text(row.get("left_on", LocalDate.class)),
                      row.get("left_kind", String.class),
                      row.get("left_reason", String.class),
                      Boolean.TRUE.equals(row.get("active", Boolean.class))));
            return new MemberHistoryPage(List.copyOf(items), total, page, size);
          });
    }
  }

  @Override
  public CancelImpact cancelImpact(UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var cls = requireClass(verified, classId);
            var active =
                count(
                    "select count(*) from teaching.enrollment_class where class_id=? and active",
                    classId);
            var future =
                count(
                    "select count(*) from teaching.lesson where class_id=? and lesson_date>=?"
                        + " and status in ('DRAFT','PUBLISHED')",
                    classId,
                    clock.today());
            var settled =
                count(
                    "select count(*) from teaching.lesson where class_id=?"
                        + " and status in ('CONFIRMED','CLOSED')",
                    classId);
            return new CancelImpact(
                active, future, settled, "STARTED".equals(cls.get("status", String.class)));
          });
    }
  }

  // ---------------------------------------------------------------- 课程计划

  @Override
  public List<CurriculumPlanRow> curriculumPlan(UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            requireClass(verified, classId);
            return planRows(classId);
          });
    }
  }

  @Override
  public List<CurriculumPlanRow> saveCurriculumPlan(UUID classId, SaveCurriculumPlan command) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    if (command == null) throw new IllegalArgumentException("缺少课程计划");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    if (command.items() == null) throw new IllegalArgumentException("缺少课程计划行");
    if (command.items().size() > MAX_PLAN_ITEMS)
      throw new IllegalArgumentException("单次最多 " + MAX_PLAN_ITEMS + " 门课程");
    var items = new LinkedHashMap<UUID, PlanItem>();
    for (var item : command.items()) {
      if (item == null || item.curriculumId() == null) throw new IllegalArgumentException("需要课程");
      if (items.containsKey(item.curriculumId())) throw new IllegalArgumentException("课程不能重复");
      if (item.plannedLessons() < 0 || item.plannedLessons() > 10000)
        throw new IllegalArgumentException("计划课次需在 0-10000 之间");
      items.put(item.curriculumId(), new PlanItem(hours(item.hours()), item.plannedLessons()));
    }
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var cls = classRow(classId);
            if (cls == null || !verified.schools().contains(cls.get("school_id", UUID.class)))
              throw new AccessDeniedException("班级不存在或不可访问");
            var schoolId = cls.get("school_id", UUID.class);
            var status = cls.get("status", String.class);
            var fingerprint =
                fingerprint(
                    ACTION_CURRICULUM_PLAN, classId, command.expectedVersion(), planKey(items));
            if (replay(verified, command.requestId(), ACTION_CURRICULUM_PLAN, fingerprint))
              return planRows(classId);
            if (!"DRAFT".equals(status) && !"ACTIVE".equals(status) && !"STARTED".equals(status))
              throw new TeachingConflict("CLASS_NOT_EDITABLE");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能维护课程计划");
            var version = cls.get("version", Long.class);
            if (version == null || version != command.expectedVersion())
              throw new TeachingConflict("VERSION_CONFLICT");
            // 课程必须本校可见：跨校课程即使有读取权限也不能挂到本班计划。
            for (var curriculumId : items.keySet())
              if (sql.fetchOne(
                      "select 1 from product.curriculum where id=? and tenant_id=? and school_id=?",
                      curriculumId,
                      verified.tenantId(),
                      schoolId)
                  == null) throw new TeachingConflict("CURRICULUM_NOT_VISIBLE");
            var existing = new LinkedHashMap<UUID, PlanItem>();
            for (var row :
                sql.fetch(
                    "select curriculum_id,hours,planned_lessons from teaching.class_curriculum"
                        + " where class_id=?",
                    classId))
              existing.put(
                  row.get("curriculum_id", UUID.class),
                  new PlanItem(
                      row.get("hours", BigDecimal.class),
                      row.get("planned_lessons", Integer.class)));
            var primary = cls.get("curriculum_id", UUID.class);
            for (var curriculumId : existing.keySet()) {
              if (items.containsKey(curriculumId)) continue;
              if (curriculumId.equals(primary))
                throw new TeachingConflict("CLASS_CURRICULUM_PRIMARY_REQUIRED");
              var used =
                  count(
                      "select count(*) from teaching.lesson where class_id=? and curriculum_id=?"
                          + " and status<>'CANCELLED'",
                      classId,
                      curriculumId);
              if (used > 0) throw new TeachingConflict("CLASS_CURRICULUM_IN_USE");
            }
            for (var entry : existing.entrySet()) {
              var curriculumId = entry.getKey();
              var previous = entry.getValue();
              var next = items.get(curriculumId);
              if (next == null) {
                sql.execute(
                    "delete from teaching.class_curriculum where class_id=? and curriculum_id=?",
                    classId,
                    curriculumId);
                recordChange(
                    verified, classId, "REMOVE", curriculumId, previous, null, command.requestId());
                continue;
              }
              if (previous.hours().compareTo(next.hours()) != 0
                  || previous.plannedLessons() != next.plannedLessons()) {
                sql.execute(
                    "update teaching.class_curriculum set hours=?,planned_lessons=?"
                        + " where class_id=? and curriculum_id=?",
                    next.hours(),
                    next.plannedLessons(),
                    classId,
                    curriculumId);
                recordChange(
                    verified, classId, "UPDATE", curriculumId, previous, next, command.requestId());
              }
            }
            for (var entry : items.entrySet()) {
              if (existing.containsKey(entry.getKey())) continue;
              sql.execute(
                  "insert into teaching.class_curriculum"
                      + "(tenant_id,class_id,curriculum_id,hours,planned_lessons) values (?,?,?,?,?)",
                  verified.tenantId(),
                  classId,
                  entry.getKey(),
                  entry.getValue().hours(),
                  entry.getValue().plannedLessons());
              recordChange(
                  verified,
                  classId,
                  "ADD",
                  entry.getKey(),
                  null,
                  entry.getValue(),
                  command.requestId());
            }
            var bumped =
                sql.execute(
                    "update teaching.class set version=version+1 where id=? and version=?",
                    classId,
                    command.expectedVersion());
            if (bumped != 1) throw new TeachingConflict("VERSION_CONFLICT");
            rememberRequest(
                verified.tenantId(),
                classId,
                ACTION_CURRICULUM_PLAN,
                command.requestId(),
                fingerprint,
                verified.accountId());
            audit(
                verified.tenantId(),
                verified.accountId(),
                "CLASS_CURRICULUM_UPDATED",
                classId,
                schoolId,
                "curricula=" + items.keySet());
            return planRows(classId);
          });
    }
  }

  // ---------------------------------------------------------------- 教师候选

  @Override
  public List<TeacherCandidate> teacherCandidates(UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var cls = requireClass(verified, classId);
            return candidateRows(classId, cls.get("school_id", UUID.class));
          });
    }
  }

  @Override
  public List<TeacherCandidate> saveTeacherCandidates(UUID classId, SaveTeacherCandidates command) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    if (command == null) throw new IllegalArgumentException("缺少教师候选");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    if (command.teacherIds() == null) throw new IllegalArgumentException("缺少教师列表");
    var teacherIds = new LinkedHashSet<UUID>();
    for (var teacherId : command.teacherIds()) {
      if (teacherId == null) throw new IllegalArgumentException("教师不能为空");
      teacherIds.add(teacherId);
    }
    if (teacherIds.size() > MAX_TEACHER_CANDIDATES)
      throw new IllegalArgumentException("单次最多 " + MAX_TEACHER_CANDIDATES + " 名教师");
    var sorted = new ArrayList<>(teacherIds);
    sorted.sort(Comparator.comparing(UUID::toString));
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var cls = classRow(classId);
            if (cls == null || !verified.schools().contains(cls.get("school_id", UUID.class)))
              throw new AccessDeniedException("班级不存在或不可访问");
            var schoolId = cls.get("school_id", UUID.class);
            var fingerprint = fingerprint(ACTION_TEACHER_CANDIDATES, classId, sorted.toString());
            if (replay(verified, command.requestId(), ACTION_TEACHER_CANDIDATES, fingerprint))
              return candidateRows(classId, schoolId);
            var status = cls.get("status", String.class);
            if (!"DRAFT".equals(status) && !"ACTIVE".equals(status) && !"STARTED".equals(status))
              throw new TeachingConflict("CLASS_NOT_EDITABLE");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能维护教师候选");
            for (var teacherId : sorted) {
              var teacher =
                  sql.fetchOne(
                      "select id,school_id,active from organization.teacher where id=? and tenant_id=?",
                      teacherId,
                      verified.tenantId());
              if (teacher == null || !Boolean.TRUE.equals(teacher.get("active", Boolean.class)))
                throw new TeachingConflict("TEACHER_INACTIVE");
              var homeSchool = teacher.get("school_id", UUID.class);
              if (!schoolId.equals(homeSchool)) {
                var shared =
                    sql.fetchOne(
                        "select 1 from organization.teacher_school_share"
                            + " where tenant_id=? and teacher_id=? and target_school_id=?",
                        verified.tenantId(),
                        teacherId,
                        schoolId);
                if (shared == null) throw new TeachingConflict("TEACHER_NOT_IN_SCHOOL");
              }
            }
            sql.execute("delete from teaching.class_teacher_candidate where class_id=?", classId);
            for (var teacherId : sorted)
              sql.execute(
                  "insert into teaching.class_teacher_candidate"
                      + "(tenant_id,class_id,teacher_id,created_by) values (?,?,?,?)",
                  verified.tenantId(),
                  classId,
                  teacherId,
                  verified.accountId());
            rememberRequest(
                verified.tenantId(),
                classId,
                ACTION_TEACHER_CANDIDATES,
                command.requestId(),
                fingerprint,
                verified.accountId());
            audit(
                verified.tenantId(),
                verified.accountId(),
                "CLASS_TEACHER_CANDIDATES_UPDATED",
                classId,
                schoolId,
                "teachers=" + sorted);
            return candidateRows(classId, schoolId);
          });
    }
  }

  // ---------------------------------------------------------------- 视图与校验

  private ClassSettingsView settingsView(UUID classId) {
    var row =
        sql.fetchOne(
            "select c.id,c.school_id,c.name,c.status,c.begins_on,c.ends_on,c.capacity,"
                + "c.owner_account_id,c.note,c.version,a.login as owner_login"
                + " from teaching.class c"
                + " left join identity.account a on a.tenant_id=c.tenant_id and a.id=c.owner_account_id"
                + " where c.id=?",
            classId);
    if (row == null) throw new AccessDeniedException("班级不存在或不可访问");
    return new ClassSettingsView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("status", String.class),
        text(row.get("begins_on", LocalDate.class)),
        text(row.get("ends_on", LocalDate.class)),
        row.get("capacity", Integer.class),
        row.get("owner_account_id", UUID.class),
        row.get("owner_login", String.class),
        row.get("note", String.class),
        row.get("version", Long.class),
        planRows(classId));
  }

  private List<CurriculumPlanRow> planRows(UUID classId) {
    var rows =
        sql.fetch(
            "select cc.curriculum_id,cu.name,cc.hours,cc.planned_lessons,"
                + "(select count(*) from teaching.lesson l where l.tenant_id=cc.tenant_id"
                + " and l.class_id=cc.class_id and l.curriculum_id=cc.curriculum_id"
                + " and l.status<>'CANCELLED') as scheduled"
                + " from teaching.class_curriculum cc"
                + " join product.curriculum cu on cu.tenant_id=cc.tenant_id and cu.id=cc.curriculum_id"
                + " where cc.class_id=? order by cu.name,cc.curriculum_id",
            classId);
    var out = new ArrayList<CurriculumPlanRow>(rows.size());
    for (var row : rows)
      out.add(
          new CurriculumPlanRow(
              row.get("curriculum_id", UUID.class),
              row.get("name", String.class),
              row.get("hours", BigDecimal.class).toPlainString(),
              row.get("planned_lessons", Integer.class),
              row.get("scheduled", Long.class).intValue()));
    return List.copyOf(out);
  }

  private List<CurriculumProgress> progressRows(UUID classId) {
    var out = new ArrayList<CurriculumProgress>();
    for (var row : planRows(classId))
      out.add(
          new CurriculumProgress(
              row.curriculumId(), row.name(), row.plannedLessons(), row.scheduledLessons()));
    return List.copyOf(out);
  }

  private List<TeacherCandidate> candidateRows(UUID classId, UUID schoolId) {
    var rows =
        sql.fetch(
            "select t.id,t.name,t.school_id from teaching.class_teacher_candidate c"
                + " join organization.teacher t on t.tenant_id=c.tenant_id and t.id=c.teacher_id"
                + " where c.class_id=? order by t.name,t.id",
            classId);
    var out = new ArrayList<TeacherCandidate>(rows.size());
    for (var row : rows)
      out.add(
          new TeacherCandidate(
              row.get("id", UUID.class),
              row.get("name", String.class),
              !schoolId.equals(row.get("school_id", UUID.class))));
    return List.copyOf(out);
  }

  private void recordChange(
      Actor verified,
      UUID classId,
      String kind,
      UUID curriculumId,
      PlanItem previous,
      PlanItem next,
      UUID requestId) {
    sql.execute(
        "insert into teaching.class_curriculum_change"
            + "(tenant_id,class_id,change_kind,curriculum_id,previous_hours,new_hours,"
            + "previous_planned,new_planned,request_id,changed_by) values (?,?,?,?,?,?,?,?,?,?)",
        verified.tenantId(),
        classId,
        kind,
        curriculumId,
        previous == null ? null : previous.hours(),
        next == null ? null : next.hours(),
        previous == null ? null : previous.plannedLessons(),
        next == null ? null : next.plannedLessons(),
        requestId,
        verified.accountId());
  }

  /** 责任人账号解析：空串（清空）在上游单独处理，这里只校验格式。 */
  private static UUID accountId(String value) {
    try {
      return UUID.fromString(value.trim());
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException("责任人账号格式不正确");
    }
  }

  private void requireOwner(UUID tenantId, UUID schoolId, UUID accountId) {
    var account =
        sql.fetchOne(
            "select id,active from identity.account where id=? and tenant_id=?",
            accountId,
            tenantId);
    if (account == null || !Boolean.TRUE.equals(account.get("active", Boolean.class)))
      throw new IllegalArgumentException("责任人必须是本校启用账号");
    if (!eligibility.hasActionAtSchool(accountId, "TEACHING_READ", schoolId))
      throw new IllegalArgumentException("责任人必须在本校具备教务读取权限");
  }

  private Record classRow(UUID classId) {
    return sql.fetchOne(
        "select id,school_id,curriculum_id,name,status,version,begins_on,ends_on,capacity,"
            + "owner_account_id,note from teaching.class where id=?",
        classId);
  }

  private Record requireClass(ResourceScope scope, UUID classId) {
    var row = classRow(classId);
    if (row == null || !scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("班级不存在或不可访问");
    return row;
  }

  private int count(String query, Object... bindings) {
    var value = sql.fetchOne(query, bindings).get(0, Long.class);
    return value == null ? 0 : value.intValue();
  }

  /** 同一请求号已应用则返回 true；指纹不同直接拒绝。 */
  private boolean replay(Actor verified, UUID requestId, String action, String fingerprint) {
    var row =
        sql.fetchOne(
            "select action,fingerprint from teaching.class_settings_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            verified.tenantId(),
            verified.accountId(),
            requestId);
    if (row == null) return false;
    if (!action.equals(row.get("action", String.class))
        || !fingerprint.equals(row.get("fingerprint", String.class)))
      throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
    return true;
  }

  private void rememberRequest(
      UUID tenantId,
      UUID classId,
      String action,
      UUID requestId,
      String fingerprint,
      UUID actorId) {
    sql.execute(
        "insert into teaching.class_settings_request"
            + "(tenant_id,class_id,action,request_id,fingerprint,actor_id) values (?,?,?,?,?,?)",
        tenantId,
        classId,
        action,
        requestId,
        fingerprint,
        actorId);
  }

  private void audit(
      UUID tenantId, UUID accountId, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.teaching_event"
            + "(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        tenantId,
        accountId,
        action,
        resourceId,
        schoolId,
        fields,
        RequestTrace.id());
  }

  /** 课程计划的稳定指纹键：按课程 UUID 排序，忽略提交顺序。 */
  private static String planKey(LinkedHashMap<UUID, PlanItem> items) {
    var builder = new StringBuilder();
    items.keySet().stream()
        .sorted(Comparator.comparing(UUID::toString))
        .forEach(
            curriculumId ->
                builder
                    .append(curriculumId)
                    .append('=')
                    .append(items.get(curriculumId))
                    .append(';'));
    return builder.toString();
  }

  private static String text(LocalDate value) {
    return value == null ? null : value.toString();
  }

  private static String trim(String value, int max, String label) {
    if (value == null) return null;
    var text = value.strip();
    if (text.isEmpty()) return null;
    if (text.length() > max) throw new IllegalArgumentException(label + "最多 " + max + " 字");
    return text;
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  private static BigDecimal hours(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要课时");
    BigDecimal hours;
    try {
      hours = new BigDecimal(value.strip());
    } catch (NumberFormatException invalid) {
      throw new IllegalArgumentException("课时格式无效");
    }
    if (hours.signum() < 0) throw new IllegalArgumentException("课时不能为负数");
    if (hours.stripTrailingZeros().scale() > 2) throw new IllegalArgumentException("课时最多两位小数");
    if (hours.compareTo(new BigDecimal("100000")) > 0) throw new IllegalArgumentException("课时过大");
    return hours.setScale(2);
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

  private static boolean uniqueViolation(Throwable error) {
    for (var cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    }
    return false;
  }

  private record PlanItem(BigDecimal hours, int plannedLessons) {
    @Override
    public String toString() {
      return hours.toPlainString() + ":" + plannedLessons;
    }
  }
}
