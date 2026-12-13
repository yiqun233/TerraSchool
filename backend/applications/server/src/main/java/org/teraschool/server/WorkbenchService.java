package org.teraschool.server;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerFollowupQueries;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.TeachingQueries;

/**
 * 统一工作台的岗位待办：只做汇总与跳转，不新建首页。
 *
 * <p>四类待办各自沿用原模块的权限与数据范围（待审核/待收款看报名、待分配看教务、待跟进看招生），
 * 某一类无权限时该分区标记为不可见而不是让整个工作台报错；批量办理入口只做能力提示，实际动作仍走原端点。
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

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final TeachingQueries teaching;
  private final CustomerFollowupQueries followups;
  private final org.teraschool.identity.api.DisplayOptions displayOptions;

  WorkbenchService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      TeachingQueries teaching,
      CustomerFollowupQueries followups,
      org.teraschool.identity.api.DisplayOptions displayOptions) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.teaching = teaching;
    this.followups = followups;
    this.displayOptions = displayOptions;
  }

  WorkbenchView view(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var permissions = actors.permissions();
    // 工作台本身不是独立资源：只要报名、教务、资金、招生任一动作覆盖该学校即可进入；
    // readableSchoolIds 只来自 ORGANIZATION_READ，用它当门槛会把只授业务动作的岗位挡在外面。
    if (!permissions.tenantAdmin() && !workbenchSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的工作台读取权限");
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
    var granted = permissions.grantedActions();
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
      actors.requireAction("ENROLLMENT_READ");
      return tx.execute(
          actors.permissions().tenantId(),
          () -> {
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
      actors.requireAction("FUNDS_READ");
      return tx.execute(
          actors.permissions().tenantId(),
          () -> {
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
