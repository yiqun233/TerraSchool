package org.teraschool.server;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerFollowupQueries;
import org.teraschool.archive.api.StudentCommands;
import org.teraschool.archive.api.StudentProfile;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.Supervision;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.ClassAdvisorOperations;
import org.teraschool.teaching.api.TeachingQueries;

/**
 * 统一工作台的岗位待办：只做汇总与跳转，不新建首页。
 *
 * <p>四类待办各自沿用原模块的权限与数据范围（待审核/待收款看报名、待分配看教务、待跟进看招生），
 * 某一类无权限时该分区标记为不可见而不是让整个工作台报错；批量办理入口只做能力提示，实际动作仍走原端点。
 *
 * <p>学习顾问工作台与直属主管看板（I01-01）：我的班级按班级负责人或授课教师匹配本人员工，专属学员按档案负责人匹配，
 * 待办取"每个学员最后一条有下次跟进日的跟进记录"中已到期的记录；团队看板只覆盖当前账号直属与间接下属， 统计口径为团队成员各自的学员待跟进、近 30
 * 天已跟进、续费意愿与跟进超期。分派只做转发，权限、幂等、版本与审计仍由档案/教务模块负责。
 */
@Service
class WorkbenchService {
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
  private static final int SECTION_LIMIT = 20;

  record TodoItem(
      String kind,
      UUID enrollmentId,
      UUID studentId,
      String studentName,
      String reference,
      String amount,
      String detail,
      String dueAt,
      String route) {}

  record TodoSection(
      String kind, String label, long total, List<TodoItem> items, boolean visible, String reason) {
    public TodoSection {
      items = List.copyOf(items);
    }
  }

  /** 移动端入口开关：关闭时前端不渲染入口，服务端同时给出关闭原因。 */
  record MobileEntry(boolean enabled, String portalPath, String reason) {}

  record BatchEntry(
      String kind,
      String label,
      String description,
      String endpoint,
      boolean allowed,
      String requiredAction) {}

  record WorkbenchView(
      UUID schoolId,
      String generatedAt,
      String businessDate,
      List<TodoSection> sections,
      List<BatchEntry> batchEntries,
      MobileEntry mobileEntry) {
    public WorkbenchView {
      sections = List.copyOf(sections);
      batchEntries = List.copyOf(batchEntries);
    }
  }

  /** 我的班级：role 为 OWNER（班级负责人）或 TEACHER（任课教师）。 */
  record AdvisorClassRow(
      UUID classId,
      String className,
      String status,
      String role,
      UUID ownerAccountId,
      long version,
      long activeStudents) {}

  /** 专属学员：nextFollowUpOn 取自最后一条有下次跟进日的记录，lastKind 为最近一次跟进类型。 */
  record AdvisorStudentRow(
      UUID studentId,
      String studentNo,
      String name,
      LocalDate nextFollowUpOn,
      LocalDate lastFollowedOn,
      String lastKind,
      long version) {}

  /** 到期待办：renewalDue 与 interviewDue 是 followupDue 中按跟进类型拆出的子集。 */
  record AdvisorTodoRow(
      String kind,
      UUID studentId,
      String studentNo,
      String studentName,
      LocalDate dueOn,
      LocalDate followedOn,
      String summary) {}

  record AdvisorReminderRow(
      UUID notificationId,
      String kind,
      String title,
      String body,
      String businessUrl,
      String createdAt) {}

  /** 学习顾问工作台；列表均按上限截断，unreadReminderCount 是未读提醒总数。 */
  record AdvisorWorkbenchView(
      UUID schoolId,
      String generatedAt,
      String businessDate,
      List<AdvisorClassRow> classes,
      List<AdvisorStudentRow> students,
      List<AdvisorTodoRow> followupDue,
      List<AdvisorTodoRow> renewalDue,
      List<AdvisorTodoRow> interviewDue,
      long unreadReminderCount,
      List<AdvisorReminderRow> unreadReminders) {
    public AdvisorWorkbenchView {
      classes = List.copyOf(classes);
      students = List.copyOf(students);
      followupDue = List.copyOf(followupDue);
      renewalDue = List.copyOf(renewalDue);
      interviewDue = List.copyOf(interviewDue);
      unreadReminders = List.copyOf(unreadReminders);
    }
  }

  /** 团队成员统计；completionRate = 近 30 天跟进数 /（近 30 天跟进数 + 当前待跟进数），无任务时为 null。 */
  record TeamMemberStats(
      UUID employeeId,
      UUID accountId,
      String name,
      long students,
      long pendingFollowUps,
      long followUps30d,
      String completionRate,
      long renewalIntentions,
      long overdueFollowUps) {}

  record AdvisorTeamBoard(UUID schoolId, int memberCount, List<TeamMemberStats> members) {
    public AdvisorTeamBoard {
      members = List.copyOf(members);
    }
  }

  /** 工作台分派：resourceKind 为 STUDENT 或 CLASS；幂等请求号与版本由下游模块校验。 */
  record DispatchRequest(
      UUID requestId,
      String resourceKind,
      UUID resourceId,
      UUID assigneeAccountId,
      Long expectedVersion,
      String reason) {}

  record DispatchResult(
      String resourceKind, UUID resourceId, UUID assigneeAccountId, long version) {}

  /** 工作台学校选项；学习顾问通常没有 ORGANIZATION_READ，不能用通用学校接口。 */
  record AdvisorSchoolOption(UUID id, String name) {}

  /** 可分派的学习顾问候选人（本校在职且已绑定账号的员工）。 */
  record AdvisorAssignee(UUID employeeId, UUID accountId, String name) {}

  private static final int ADVISOR_LIST_LIMIT = 200;
  private static final int TEAM_FOLLOWUP_DAYS = 30;

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final TeachingQueries teaching;
  private final CustomerFollowupQueries followups;
  private final org.teraschool.identity.api.DisplayOptions displayOptions;
  private final Supervision supervision;
  private final StudentCommands students;
  private final ClassAdvisorOperations classAdvisors;

  WorkbenchService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      TeachingQueries teaching,
      CustomerFollowupQueries followups,
      org.teraschool.identity.api.DisplayOptions displayOptions,
      Supervision supervision,
      StudentCommands students,
      ClassAdvisorOperations classAdvisors) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.teaching = teaching;
    this.followups = followups;
    this.displayOptions = displayOptions;
    this.supervision = supervision;
    this.students = students;
    this.classAdvisors = classAdvisors;
  }

  WorkbenchView view(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var permissions = actors.permissions();
    // 工作台本身不是独立资源：只要报名、教务、资金、招生任一动作覆盖该学校即可进入；
    // readableSchoolIds 只来自 ORGANIZATION_READ，用它当门槛会把只授业务动作的岗位挡在外面。
    if (!workbenchSchoolIds().contains(schoolId)) throw new AccessDeniedException("无该学校的工作台读取权限");
    var today = LocalDate.now(BUSINESS_ZONE);
    // 首页模块显隐由管理员设置决定（角色级覆盖优先）：隐藏的模块保留分区但标记不可见。
    var options =
        displayOptions
            .effective(permissions.tenantId(), permissions.accountId(), schoolId)
            .choice();
    var sections = new ArrayList<TodoSection>();
    sections.add(applyModule(options, pendingAudit(schoolId)));
    sections.add(applyModule(options, pendingCollection(schoolId)));
    sections.add(applyModule(options, pendingAssignment(schoolId)));
    sections.add(applyModule(options, pendingFollowUp(schoolId, today)));
    var granted =
        actors.actionGrants().stream()
            .filter(g -> g.schoolIds().contains(schoolId))
            .map(org.teraschool.identity.api.ActionGrant::action)
            .collect(java.util.stream.Collectors.toSet());
    var batches = new ArrayList<BatchEntry>();
    batches.add(
        new BatchEntry(
            "BATCH_ENROLL",
            "批量登记报名",
            "一次选多个班，逐班生成独立报名，随后逐班收款与进班",
            "/api/enrollment/class-batches",
            granted.contains("ENROLLMENT_MAINTAIN"),
            "ENROLLMENT_MAINTAIN"));
    batches.add(
        new BatchEntry(
            "BATCH_COLLECT",
            "批量确认收款",
            "按学校批量复核待确认收款，逐笔确认或驳回",
            "/api/funds/receipt-reviews",
            granted.contains("RECEIPT_REVIEW"),
            "RECEIPT_REVIEW"));
    batches.add(
        new BatchEntry(
            "BATCH_COLLECT_CLASS",
            "按班逐条收费",
            "为按班报名批次中的每条独立报名分别登记收款并分配到报名",
            "/api/enrollment/class-batches/{batchId}/collections",
            granted.contains("FUNDS_RECEIPT") && granted.contains("FUNDS_ALLOCATE"),
            "FUNDS_RECEIPT"));
    // 批量办理入口属于可隐藏模块：关闭时不展示任何批量入口。
    if (!options.shows(org.teraschool.identity.api.DisplayOptions.BATCH_ENTRIES)) batches.clear();
    return new WorkbenchView(
        schoolId,
        java.time.OffsetDateTime.now(BUSINESS_ZONE).toString(),
        today.toString(),
        sections,
        batches,
        new MobileEntry(
            options.mobileEntryEnabled(),
            "/portal/timetable",
            options.mobileEntryEnabled() ? null : "管理员已关闭移动端入口"));
  }

  private static TodoSection applyModule(
      org.teraschool.identity.api.DisplayOptions.Choice options, TodoSection section) {
    if (options.shows(section.kind())) return section;
    return new TodoSection(section.kind(), section.label(), 0, List.of(), false, "管理员已隐藏该模块");
  }

  /** 学习顾问工作台：我的班级、专属学员、到期待办与未读提醒；只读当前账号自己的数据。 */
  AdvisorWorkbenchView advisor(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireAction("ADVISOR_WORKBENCH_READ");
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的学习顾问工作台权限");
    var today = LocalDate.now(BUSINESS_ZONE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var employeeId = employeeIdOf(actor.tenantId(), schoolId, actor.accountId());
          var classes = advisorClasses(actor.tenantId(), schoolId, actor.accountId(), employeeId);
          var students = advisorStudents(actor.tenantId(), schoolId, actor.accountId());
          var due = advisorDueTodos(actor.tenantId(), schoolId, actor.accountId(), today);
          var reminders = unreadReminders(actor.tenantId(), schoolId, actor.accountId());
          long unread = unreadReminderCount(actor.tenantId(), schoolId, actor.accountId());
          return new AdvisorWorkbenchView(
              schoolId,
              java.time.OffsetDateTime.now(BUSINESS_ZONE).toString(),
              today.toString(),
              classes,
              students,
              due,
              due.stream().filter(row -> "RENEWAL".equals(row.kind())).toList(),
              due.stream().filter(row -> "INTERVIEW".equals(row.kind())).toList(),
              unread,
              reminders);
        });
  }

  /**
   * 直属主管看板：本人 + 直属与间接下属，按团队成员统计待办、完成率、续费意愿与超期。
   *
   * <p>完成率是百分数：近 30 天跟进数 /（近 30 天跟进数 + 当前待跟进数）× 100，保留两位小数；两者都为 0 时为 null。
   */
  AdvisorTeamBoard team(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireAction("ADVISOR_TEAM_READ");
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的团队看板权限");
    var accountIds = new LinkedHashSet<UUID>();
    accountIds.add(actor.accountId());
    accountIds.addAll(supervision.teamMemberIds(schoolId, actor.accountId(), true));
    var ids = accountIds.toArray(UUID[]::new);
    var today = LocalDate.now(BUSINESS_ZONE);
    var since = today.minusDays(TEAM_FOLLOWUP_DAYS);
    var members =
        tx.execute(
            actor.tenantId(),
            () -> {
              var rows =
                  sql.fetch(
                      "select e.id,e.account_id,e.name from organization.employee e"
                          + " where e.tenant_id=? and e.school_id=? and e.active"
                          + " and e.account_id = any(cast(? as uuid[])) order by e.name,e.id",
                      actor.tenantId(),
                      schoolId,
                      ids);
              var stats = new ArrayList<TeamMemberStats>();
              for (var row : rows)
                stats.add(
                    memberStats(
                        actor.tenantId(),
                        schoolId,
                        row.get("id", UUID.class),
                        row.get("account_id", UUID.class),
                        row.get("name", String.class),
                        today,
                        since));
              return stats;
            });
    return new AdvisorTeamBoard(schoolId, members.size(), members);
  }

  /** 工作台分派：学习顾问把学员或班级指派给同事；写入仍由档案/教务服务负责授权、幂等、版本与审计。 */
  DispatchResult dispatch(DispatchRequest command) {
    if (command == null
        || command.requestId() == null
        || command.resourceId() == null
        || command.assigneeAccountId() == null
        || command.expectedVersion() == null
        || command.expectedVersion() < 0) throw new IllegalArgumentException("需要请求编号、资源、版本和学习顾问");
    var kind = command.resourceKind() == null ? "" : command.resourceKind().strip().toUpperCase();
    var reason = command.reason() == null ? null : command.reason().strip();
    if (reason != null && reason.length() > 200) throw new IllegalArgumentException("分派原因最多 200 字");
    actors.requireAction("ADVISOR_ASSIGN");
    return switch (kind) {
      case "STUDENT" -> {
        StudentProfile profile =
            students.assignOwner(
                command.resourceId(),
                new org.teraschool.archive.api.AssignStudent(
                    command.requestId(),
                    command.expectedVersion(),
                    command.assigneeAccountId(),
                    reason));
        yield new DispatchResult(
            "STUDENT", command.resourceId(), command.assigneeAccountId(), profile.version());
      }
      case "CLASS" -> {
        var view =
            classAdvisors.assignAdvisor(
                command.resourceId(),
                new ClassAdvisorOperations.AssignClassAdvisor(
                    command.requestId(),
                    command.expectedVersion(),
                    command.assigneeAccountId(),
                    reason));
        yield new DispatchResult(
            "CLASS", command.resourceId(), command.assigneeAccountId(), view.version());
      }
      default -> throw new IllegalArgumentException("资源类型只能是 STUDENT 或 CLASS");
    };
  }

  /** 工作台可选学校：按工作台/团队看板动作之一取当前账号可访问的学校。 */
  List<AdvisorSchoolOption> advisorSchools() {
    var granted = actors.permissions().grantedActions();
    String action;
    if (granted.contains("ADVISOR_WORKBENCH_READ")) action = "ADVISOR_WORKBENCH_READ";
    else if (granted.contains("ADVISOR_TEAM_READ")) action = "ADVISOR_TEAM_READ";
    else throw new AccessDeniedException("无学习顾问工作台权限");
    var actor = actors.requireAction(action);
    var schoolIds = actor.schools().toArray(UUID[]::new);
    if (schoolIds.length == 0) return List.of();
    return tx.execute(
        actor.tenantId(),
        () ->
            sql
                .fetch(
                    "select id,name from organization.unit"
                        + " where tenant_id=? and kind='SCHOOL' and id = any(cast(? as uuid[]))"
                        + " order by name,id",
                    actor.tenantId(),
                    schoolIds)
                .stream()
                .map(
                    row ->
                        new AdvisorSchoolOption(
                            row.get("id", UUID.class), row.get("name", String.class)))
                .toList());
  }

  /** 分派候选人：本校在职且已绑定账号的员工，仅需 ADVISOR_ASSIGN 即可选人。 */
  List<AdvisorAssignee> advisorAssignees(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireAction("ADVISOR_ASSIGN");
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的分派权限");
    return tx.execute(
        actor.tenantId(),
        () ->
            sql
                .fetch(
                    "select e.id,e.account_id,e.name from organization.employee e"
                        + " where e.tenant_id=? and e.school_id=? and e.active"
                        + " and e.account_id is not null order by e.name,e.id limit ?",
                    actor.tenantId(),
                    schoolId,
                    ADVISOR_LIST_LIMIT)
                .stream()
                .map(
                    row ->
                        new AdvisorAssignee(
                            row.get("id", UUID.class),
                            row.get("account_id", UUID.class),
                            row.get("name", String.class)))
                .toList());
  }

  private UUID employeeIdOf(UUID tenantId, UUID schoolId, UUID accountId) {
    var row =
        sql.fetchOne(
            "select id from organization.employee where tenant_id=? and school_id=?"
                + " and account_id=? and active order by id limit 1",
            tenantId,
            schoolId,
            accountId);
    return row == null ? null : row.get("id", UUID.class);
  }

  private List<AdvisorClassRow> advisorClasses(
      UUID tenantId, UUID schoolId, UUID accountId, UUID employeeId) {
    return sql.fetch(
            "select c.id,c.name,c.status,c.owner_account_id,c.version,"
                + " (select count(*) from teaching.enrollment_class ec"
                + "   where ec.tenant_id=c.tenant_id and ec.class_id=c.id and ec.active)"
                + " as active_students from teaching.class c"
                + " where c.tenant_id=? and c.school_id=? and c.status<>'CANCELED'"
                + " and (c.owner_account_id=? or exists (select 1 from teaching.lesson l"
                + "   join organization.teacher t on t.tenant_id=l.tenant_id and t.id=l.teacher_id"
                + "   where l.tenant_id=c.tenant_id and l.class_id=c.id and t.employee_id=?))"
                + " order by c.status,c.name limit ?",
            tenantId,
            schoolId,
            accountId,
            employeeId,
            ADVISOR_LIST_LIMIT)
        .map(
            row -> {
              var owner = row.get("owner_account_id", UUID.class);
              return new AdvisorClassRow(
                  row.get("id", UUID.class),
                  row.get("name", String.class),
                  row.get("status", String.class),
                  accountId.equals(owner) ? "OWNER" : "TEACHER",
                  owner,
                  row.get("version", Long.class),
                  row.get("active_students", Long.class));
            });
  }

  private List<AdvisorStudentRow> advisorStudents(UUID tenantId, UUID schoolId, UUID accountId) {
    return sql.fetch(
            "select s.id,s.student_no,s.name,lf.next_follow_up_on,lf.followed_on,lf.kind"
                + ",s.version"
                + " from archive.student s left join lateral ("
                + "   select f.next_follow_up_on,f.followed_on,f.kind from archive.student_followup f"
                + "   where f.tenant_id=s.tenant_id and f.student_id=s.id"
                + "   and f.next_follow_up_on is not null"
                + "   order by f.followed_on desc,f.id desc limit 1) lf on true"
                + " where s.tenant_id=? and s.school_id=? and s.owner_id=?"
                + " and s.status='ACTIVE' and s.merged_into_id is null"
                + " order by s.name,s.student_no limit ?",
            tenantId,
            schoolId,
            accountId,
            ADVISOR_LIST_LIMIT)
        .map(
            row ->
                new AdvisorStudentRow(
                    row.get("id", UUID.class),
                    row.get("student_no", String.class),
                    row.get("name", String.class),
                    row.get("next_follow_up_on", LocalDate.class),
                    row.get("followed_on", LocalDate.class),
                    row.get("kind", String.class),
                    row.get("version", Long.class)));
  }

  private List<AdvisorTodoRow> advisorDueTodos(
      UUID tenantId, UUID schoolId, UUID accountId, LocalDate today) {
    return sql.fetch(
            "select s.id,s.student_no,s.name,f.kind,f.next_follow_up_on,f.followed_on,f.summary"
                + " from archive.student_followup f"
                + " join archive.student s on s.tenant_id=f.tenant_id and s.id=f.student_id"
                + " where f.tenant_id=? and s.school_id=? and s.owner_id=?"
                + " and s.status='ACTIVE' and s.merged_into_id is null"
                + " and f.next_follow_up_on is not null and f.next_follow_up_on<=?"
                + " and f.id=(select f2.id from archive.student_followup f2"
                + "   where f2.tenant_id=f.tenant_id and f2.student_id=f.student_id"
                + "   and f2.next_follow_up_on is not null"
                + "   order by f2.followed_on desc,f2.id desc limit 1)"
                + " order by f.next_follow_up_on,s.student_no limit ?",
            tenantId,
            schoolId,
            accountId,
            today,
            ADVISOR_LIST_LIMIT)
        .map(
            row ->
                new AdvisorTodoRow(
                    row.get("kind", String.class),
                    row.get("id", UUID.class),
                    row.get("student_no", String.class),
                    row.get("name", String.class),
                    row.get("next_follow_up_on", LocalDate.class),
                    row.get("followed_on", LocalDate.class),
                    row.get("summary", String.class)));
  }

  private long unreadReminderCount(UUID tenantId, UUID schoolId, UUID accountId) {
    return sql.fetchOne(
            "select count(*) from teaching.notification where tenant_id=? and school_id=?"
                + " and recipient_account_id=? and read_at is null",
            tenantId,
            schoolId,
            accountId)
        .get(0, Long.class);
  }

  private List<AdvisorReminderRow> unreadReminders(UUID tenantId, UUID schoolId, UUID accountId) {
    return sql.fetch(
            "select id,kind,title,body,business_url,created_at from teaching.notification"
                + " where tenant_id=? and school_id=? and recipient_account_id=?"
                + " and read_at is null order by created_at desc,id limit ?",
            tenantId,
            schoolId,
            accountId,
            ADVISOR_LIST_LIMIT)
        .map(
            row ->
                new AdvisorReminderRow(
                    row.get("id", UUID.class),
                    row.get("kind", String.class),
                    row.get("title", String.class),
                    row.get("body", String.class),
                    row.get("business_url", String.class),
                    row.get("created_at", java.time.OffsetDateTime.class).toString()));
  }

  private TeamMemberStats memberStats(
      UUID tenantId,
      UUID schoolId,
      UUID employeeId,
      UUID accountId,
      String name,
      LocalDate today,
      LocalDate since) {
    var row =
        sql.fetchOne(
            "select"
                + " (select count(*) from archive.student s where s.tenant_id=?"
                + "   and s.school_id=? and s.owner_id=? and s.status='ACTIVE'"
                + "   and s.merged_into_id is null) as students,"
                + " (select count(*) from archive.student_followup f where f.tenant_id=?"
                + "   and f.school_id=? and f.created_by=? and f.followed_on>=?) as followups,"
                + " (select count(*) from archive.student_followup f"
                + "   join archive.student s on s.tenant_id=f.tenant_id and s.id=f.student_id"
                + "   where f.tenant_id=? and s.school_id=? and s.owner_id=?"
                + "   and s.status='ACTIVE' and s.merged_into_id is null"
                + "   and f.next_follow_up_on is not null and f.next_follow_up_on<=?"
                + "   and f.id=(select f2.id from archive.student_followup f2"
                + "     where f2.tenant_id=f.tenant_id and f2.student_id=f.student_id"
                + "     and f2.next_follow_up_on is not null"
                + "     order by f2.followed_on desc,f2.id desc limit 1)) as due,"
                + " (select count(*) from archive.student_followup f"
                + "   join archive.student s on s.tenant_id=f.tenant_id and s.id=f.student_id"
                + "   where f.tenant_id=? and s.school_id=? and s.owner_id=?"
                + "   and s.status='ACTIVE' and s.merged_into_id is null"
                + "   and f.next_follow_up_on is not null and f.next_follow_up_on<?"
                + "   and f.id=(select f2.id from archive.student_followup f2"
                + "     where f2.tenant_id=f.tenant_id and f2.student_id=f.student_id"
                + "     and f2.next_follow_up_on is not null"
                + "     order by f2.followed_on desc,f2.id desc limit 1)) as overdue,"
                + " (select count(*) from archive.student_followup f"
                + "   join archive.student s on s.tenant_id=f.tenant_id and s.id=f.student_id"
                + "   where f.tenant_id=? and s.school_id=? and s.owner_id=?"
                + "   and s.status='ACTIVE' and s.merged_into_id is null and f.kind='RENEWAL'"
                + "   and f.id=(select f2.id from archive.student_followup f2"
                + "     where f2.tenant_id=f.tenant_id and f2.student_id=f.student_id"
                + "     and f2.next_follow_up_on is not null"
                + "     order by f2.followed_on desc,f2.id desc limit 1)) as renewal",
            tenantId,
            schoolId,
            accountId,
            tenantId,
            schoolId,
            accountId,
            since,
            tenantId,
            schoolId,
            accountId,
            today,
            tenantId,
            schoolId,
            accountId,
            today,
            tenantId,
            schoolId,
            accountId);
    long followups = row.get("followups", Long.class);
    long due = row.get("due", Long.class);
    long total = followups + due;
    String rate =
        total == 0
            ? null
            : BigDecimal.valueOf(followups * 100.0 / total)
                .setScale(2, RoundingMode.HALF_UP)
                .toPlainString();
    return new TeamMemberStats(
        employeeId,
        accountId,
        name,
        row.get("students", Long.class),
        due,
        followups,
        rate,
        row.get("renewal", Long.class),
        row.get("overdue", Long.class));
  }

  private java.util.Set<UUID> workbenchSchoolIds() {
    var result = new java.util.HashSet<UUID>();
    for (var action : List.of("ENROLLMENT_READ", "TEACHING_READ", "FUNDS_READ", "CUSTOMER_READ")) {
      try {
        result.addAll(actors.requireAction(action).schools());
      } catch (AccessDeniedException ignored) {
        // 该动作未授予时跳过，四个动作都不覆盖时由调用方统一拒绝。
      }
    }
    return result;
  }

  private TodoSection pendingAudit(UUID schoolId) {
    try {
      var reader = actors.requireAction("ENROLLMENT_READ");
      return tx.execute(
          reader.tenantId(),
          () -> {
            if (!actors.requireActionInTransaction("ENROLLMENT_READ").schools().contains(schoolId))
              throw new AccessDeniedException("无该校待办权限");
            var items =
                sql.fetch(
                        "select e.id,e.enrollment_no,e.student_id,s.name as student_name,"
                            + " e.price from enrollment.enrollment e"
                            + " join archive.student s on s.tenant_id=e.tenant_id and s.id=e.student_id"
                            + " where e.school_id=? and e.status='PENDING_AUDIT'"
                            + " order by e.created_at limit ?",
                        schoolId,
                        SECTION_LIMIT)
                    .map(
                        row ->
                            new TodoItem(
                                "TO_AUDIT",
                                row.get("id", UUID.class),
                                row.get("student_id", UUID.class),
                                row.get("student_name", String.class),
                                row.get("enrollment_no", String.class),
                                money(row.get("price", BigDecimal.class)),
                                "报名待审核",
                                null,
                                "/enrollment"));
            long total =
                sql.fetchOne(
                        "select count(*) from enrollment.enrollment"
                            + " where school_id=? and status='PENDING_AUDIT'",
                        schoolId)
                    .get(0, Long.class);
            return new TodoSection("TO_AUDIT", "待审核", total, items, true, null);
          });
    } catch (AccessDeniedException error) {
      return denied("TO_AUDIT", "待审核");
    }
  }

  private TodoSection pendingCollection(UUID schoolId) {
    try {
      var reader = actors.requireAction("FUNDS_READ");
      return tx.execute(
          reader.tenantId(),
          () -> {
            if (!actors.requireActionInTransaction("FUNDS_READ").schools().contains(schoolId))
              throw new AccessDeniedException("无该校待办权限");
            var items =
                sql.fetch(
                        "select * from (select e.id,e.enrollment_no,e.student_id,"
                            + " s.name as student_name,"
                            + " coalesce((select sum(c.amount) from enrollment.charge c"
                            + " where c.enrollment_id=e.id),0) - coalesce((select sum(a.amount)"
                            + " from funds.allocation a where a.enrollment_id=e.id"
                            + " and a.status='ACTIVE'),0) as balance from enrollment.enrollment e"
                            + " join archive.student s on s.tenant_id=e.tenant_id"
                            + " and s.id=e.student_id where e.school_id=?"
                            + " and e.status='ACTIVE') t where t.balance>0"
                            + " order by t.balance desc,t.id limit ?",
                        schoolId,
                        SECTION_LIMIT)
                    .map(
                        row ->
                            new TodoItem(
                                "TO_COLLECT",
                                row.get("id", UUID.class),
                                row.get("student_id", UUID.class),
                                row.get("student_name", String.class),
                                row.get("enrollment_no", String.class),
                                money(row.get("balance", BigDecimal.class)),
                                "报名待收款",
                                null,
                                "/enrollment"));
            long total =
                sql.fetchOne(
                        "select count(*) from (select e.id,"
                            + " coalesce((select sum(c.amount) from enrollment.charge c"
                            + " where c.enrollment_id=e.id),0) - coalesce((select sum(a.amount)"
                            + " from funds.allocation a where a.enrollment_id=e.id"
                            + " and a.status='ACTIVE'),0) as balance from enrollment.enrollment e"
                            + " where e.school_id=? and e.status='ACTIVE') t where t.balance>0",
                        schoolId)
                    .get(0, Long.class);
            return new TodoSection("TO_COLLECT", "待收款", total, items, true, null);
          });
    } catch (AccessDeniedException error) {
      return denied("TO_COLLECT", "待收款");
    }
  }

  private TodoSection pendingAssignment(UUID schoolId) {
    try {
      var page = teaching.unassignedEnrollments(schoolId, "", "", null, null, 0, SECTION_LIMIT);
      var items =
          page.items().stream()
              .map(
                  row ->
                      new TodoItem(
                          "TO_ASSIGN",
                          row.enrollmentId(),
                          row.studentId(),
                          row.studentName(),
                          row.enrollmentNo(),
                          row.outstandingAmount() == null ? null : money(row.outstandingAmount()),
                          row.suggestedClasses().isEmpty()
                              ? "未进班"
                              : "未进班；建议 " + row.suggestedClasses().getFirst().className(),
                          null,
                          "/teaching/unassigned"))
              .toList();
      return new TodoSection("TO_ASSIGN", "待分配", page.total(), items, true, null);
    } catch (AccessDeniedException error) {
      return denied("TO_ASSIGN", "待分配");
    }
  }

  private TodoSection pendingFollowUp(UUID schoolId, LocalDate today) {
    try {
      var page = followups.plans(schoolId, today.toString(), true, 0, SECTION_LIMIT);
      var items =
          page.items().stream()
              .map(
                  row ->
                      new TodoItem(
                          "TO_FOLLOW_UP",
                          null,
                          null,
                          row.customerName(),
                          row.phone(),
                          null,
                          row.overdue() ? "跟进逾期" : "今日待跟进",
                          row.nextFollowupAt(),
                          "/customers/followup-plans"))
              .toList();
      return new TodoSection("TO_FOLLOW_UP", "待跟进", page.total(), items, true, null);
    } catch (AccessDeniedException error) {
      return denied("TO_FOLLOW_UP", "待跟进");
    }
  }

  private static TodoSection denied(String kind, String label) {
    return new TodoSection(kind, label, 0, List.of(), false, "当前账号无该分区的读取权限");
  }

  private static String money(BigDecimal value) {
    return value == null
        ? "0.00"
        : value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
  }
}
