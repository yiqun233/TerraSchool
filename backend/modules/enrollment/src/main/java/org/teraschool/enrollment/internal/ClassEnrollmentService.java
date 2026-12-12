package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.enrollment.api.ClassEnrollmentBatches;
import org.teraschool.enrollment.api.CourseLine;
import org.teraschool.enrollment.api.CreateEnrollment;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.product.api.PriceAccess;

/**
 * 按班独立报名：一次选择多个班，逐班建立独立报名。
 *
 * <p>每个班各自一条报名与应收，金额、课时、收款、定金都逐班独立，符合旧系统按班生成多条独立报名的营业口径； 班级只做存在性、同校、启用状态与课程一致性校验，审核与进班仍走现有流程。
 */
@Service
public class ClassEnrollmentService implements ClassEnrollmentBatches {
  private static final int MIN_CLASSES = 2;
  private static final int MAX_CLASSES = 10;

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final PriceAccess prices;
  private final StudentAccess students;
  private final EnrollmentCommands enrollments;

  public ClassEnrollmentService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      PriceAccess prices,
      StudentAccess students,
      EnrollmentCommands enrollments) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.prices = prices;
    this.students = students;
    this.enrollments = enrollments;
  }

  @Override
  public ClassBatchView create(CreateClassBatch command) {
    if (command == null || command.requestId() == null || command.studentId() == null)
      throw new IllegalArgumentException("按班报名需要请求编号与学员");
    if (command.items().size() < MIN_CLASSES || command.items().size() > MAX_CLASSES)
      throw new EnrollmentConflict("CLASS_BATCH_SIZE_INVALID");
    var classes = new HashSet<UUID>();
    for (var item : command.items()) {
      if (item == null || item.classId() == null || item.priceVersionId() == null)
        throw new IllegalArgumentException("按班报名每项都需要班级与价格版本");
      if (!classes.add(item.classId())) throw new EnrollmentConflict("CLASS_BATCH_DUPLICATE_CLASS");
    }
    var on = businessDate(command.enrolledOn());
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          var student = students.require(command.studentId());
          var prepared = prepare(verified, student, command, on);
          var fingerprint = fingerprint(command, on);
          var previous =
              sql.fetchOne(
                  "select * from enrollment.class_batch where tenant_id=? and request_id=?",
                  verified.tenantId(),
                  command.requestId().toString());
          if (previous != null) {
            if (!fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
            return view(previous);
          }
          var batchId = UUID.randomUUID();
          sql.execute(
              "insert into enrollment.class_batch"
                  + " (id,tenant_id,school_id,student_id,campus_id,consultant_id,enrolled_on,class_count,"
                  + "request_id,fingerprint,actor_id) values (?,?,?,?,?,?,?,?,?,?,?)",
              batchId,
              verified.tenantId(),
              prepared.schoolId(),
              command.studentId(),
              command.campusId(),
              command.consultantId(),
              on,
              prepared.items().size(),
              command.requestId().toString(),
              fingerprint,
              verified.accountId());
          int position = 0;
          for (var item : prepared.items()) {
            var itemRequestId =
                UUID.nameUUIDFromBytes(
                    (batchId + ":" + item.classId()).getBytes(StandardCharsets.UTF_8));
            var enrollment =
                enrollments.create(
                    new CreateEnrollment(
                        itemRequestId,
                        command.studentId(),
                        item.priceVersionId(),
                        on.toString(),
                        item.courses(),
                        command.campusId(),
                        command.consultantId()));
            sql.execute(
                "insert into enrollment.class_batch_item"
                    + " (tenant_id,batch_id,class_id,enrollment_id,position) values (?,?,?,?,?)",
                verified.tenantId(),
                batchId,
                item.classId(),
                enrollment.id(),
                position++);
          }
          audit(
              verified,
              "ENROLLMENT_CLASS_BATCH_CREATED",
              batchId,
              prepared.schoolId(),
              "classes=" + prepared.items().size());
          return view(sql.fetchOne("select * from enrollment.class_batch where id=?", batchId));
        });
  }

  private Prepared prepare(
      ResourceScope verified,
      StudentAccess.StudentRef student,
      CreateClassBatch command,
      LocalDate on) {
    UUID schoolId = null;
    var items = new ArrayList<PreparedItem>();
    for (var item : command.items()) {
      var snapshot = prices.require(item.priceVersionId());
      if (schoolId == null) schoolId = snapshot.schoolId();
      else if (!schoolId.equals(snapshot.schoolId()))
        throw new EnrollmentConflict("CLASS_BATCH_SCHOOL_MISMATCH");
      items.add(new PreparedItem(item.classId(), item.priceVersionId(), item.courses()));
    }
    if (!verified.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的报名登记权限");
    if (!schoolId.equals(student.schoolId())) throw new AccessDeniedException("学员档案不属于该校");
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能登记报名");
    for (var item : items) {
      var row =
          sql.fetchOne(
              "select c.name,c.curriculum_id,c.school_id,c.status from teaching.class c"
                  + " where c.tenant_id=? and c.id=?",
              verified.tenantId(),
              item.classId());
      if (row == null) throw new EnrollmentConflict("CLASS_NOT_FOUND");
      if (!schoolId.equals(row.get("school_id", UUID.class)))
        throw new EnrollmentConflict("CLASS_BATCH_SCHOOL_MISMATCH");
      var status = row.get("status", String.class);
      if (!"ACTIVE".equals(status) && !"STARTED".equals(status))
        throw new EnrollmentConflict("CLASS_NOT_ACTIVE");
      var snapshot = prices.require(item.priceVersionId());
      if (!snapshot.curriculumId().equals(row.get("curriculum_id", UUID.class)))
        throw new EnrollmentConflict("CLASS_BATCH_CURRICULUM_MISMATCH");
    }
    return new Prepared(schoolId, List.copyOf(items));
  }

  @Override
  public ClassBatchPage list(UUID schoolId, String from, String to, int page, int size) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireAction("ENROLLMENT_READ");
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的报名查看权限");
    int safePage = Math.max(page, 0);
    int safeSize = Math.min(Math.max(size, 1), 100);
    var fromDate = from == null || from.isBlank() ? null : businessDate(from);
    var toDate = to == null || to.isBlank() ? null : businessDate(to);
    var page_ =
        tx.execute(
            actor.tenantId(),
            () -> {
              var rows =
                  sql.fetch(
                          "select b.id,b.enrolled_on,b.class_count,b.created_at,s.name as student_name,"
                              + " (select coalesce(sum(c.amount),0) from enrollment.charge c"
                              + " join enrollment.class_batch_item i"
                              + " on i.tenant_id=c.tenant_id and i.enrollment_id=c.enrollment_id"
                              + " where i.batch_id=b.id) as total_amount"
                              + " from enrollment.class_batch b join archive.student s"
                              + " on s.tenant_id=b.tenant_id and s.id=b.student_id"
                              + " where b.school_id=?"
                              + " and (?::date is null or b.enrolled_on>=?::date)"
                              + " and (?::date is null or b.enrolled_on<=?::date)"
                              + " order by b.created_at desc,b.id limit ? offset ?",
                          schoolId,
                          fromDate,
                          fromDate,
                          toDate,
                          toDate,
                          safeSize + 1,
                          safePage * safeSize)
                      .map(
                          row ->
                              new ClassBatchSummary(
                                  row.get("id", UUID.class),
                                  row.get("student_name", String.class),
                                  row.get("enrolled_on", LocalDate.class).toString(),
                                  row.get("class_count", Integer.class),
                                  money(row.get("total_amount", BigDecimal.class)),
                                  row.get("created_at", java.time.OffsetDateTime.class)
                                      .toString()));
              boolean hasMore = rows.size() > safeSize;
              return new ClassBatchPage(
                  hasMore ? rows.subList(0, safeSize) : rows, safePage, safeSize, hasMore);
            });
    return page_;
  }

  @Override
  public ClassBatchView detail(UUID batchId) {
    if (batchId == null) throw new IllegalArgumentException("需要批次");
    var actor = actors.requireAction("ENROLLMENT_READ");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var batch =
              sql.fetchOne(
                  "select b.* from enrollment.class_batch b where b.tenant_id=? and b.id=?",
                  actor.tenantId(),
                  batchId);
          if (batch == null) throw new EnrollmentConflict("CLASS_BATCH_NOT_FOUND");
          if (!actor.schools().contains(batch.get("school_id", UUID.class)))
            throw new AccessDeniedException("无该学校的报名查看权限");
          return view(batch);
        });
  }

  private ClassBatchView view(Record batch) {
    var batchId = batch.get("id", UUID.class);
    var items =
        sql.fetch(
                "select i.class_id,c.name as class_name,c.curriculum_id,i.enrollment_id,"
                    + " e.enrollment_no,e.status,cur.name as curriculum_name,"
                    + " (select coalesce(sum(ch.amount),0) from enrollment.charge ch"
                    + " where ch.enrollment_id=i.enrollment_id) as amount"
                    + " from enrollment.class_batch_item i join teaching.class c"
                    + " on c.tenant_id=i.tenant_id and c.id=i.class_id"
                    + " join enrollment.enrollment e"
                    + " on e.tenant_id=i.tenant_id and e.id=i.enrollment_id"
                    + " left join product.curriculum cur"
                    + " on cur.tenant_id=c.tenant_id and cur.id=c.curriculum_id"
                    + " where i.batch_id=? order by i.position,i.class_id",
                batchId)
            .map(
                row ->
                    new ClassBatchEntry(
                        row.get("class_id", UUID.class),
                        row.get("class_name", String.class),
                        row.get("curriculum_id", UUID.class),
                        row.get("curriculum_name", String.class),
                        row.get("enrollment_id", UUID.class),
                        row.get("enrollment_no", String.class),
                        money(row.get("amount", BigDecimal.class)),
                        row.get("status", String.class)));
    var studentName =
        sql.fetchOne(
                "select s.name from archive.student s where s.tenant_id=? and s.id=?",
                batch.get("tenant_id", UUID.class),
                batch.get("student_id", UUID.class))
            .get("name", String.class);
    return new ClassBatchView(
        batchId,
        batch.get("school_id", UUID.class),
        batch.get("student_id", UUID.class),
        studentName,
        batch.get("enrolled_on", LocalDate.class).toString(),
        items,
        batch.get("created_at", java.time.OffsetDateTime.class).toString());
  }

  private String fingerprint(CreateClassBatch command, LocalDate on) {
    var parts = new ArrayList<String>();
    parts.add(command.studentId().toString());
    parts.add(on.toString());
    parts.add(String.valueOf(command.campusId()));
    parts.add(String.valueOf(command.consultantId()));
    command.items().stream()
        .map(item -> item.classId() + ":" + item.priceVersionId())
        .sorted()
        .forEach(parts::add);
    try {
      var digest =
          MessageDigest.getInstance("SHA-256")
              .digest(String.join("|", parts).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("无法计算请求摘要", unavailable);
    }
  }

  private void audit(
      ResourceScope scope, String action, UUID resource, UUID school, String fields) {
    sql.execute(
        "insert into audit.enrollment_event"
            + " (tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        action,
        resource,
        school,
        fields,
        traceId());
  }

  /** 审计的 trace 列不允许为空；非请求线程（测试、批处理）退回独立编号。 */
  private static UUID traceId() {
    var trace = RequestTrace.id();
    return trace == null ? UUID.randomUUID() : trace;
  }

  private static LocalDate businessDate(String value) {
    if (value == null || value.isBlank()) return LocalDate.now();
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("报名日期须为 YYYY-MM-DD");
    }
  }

  private static String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
  }

  private record Prepared(UUID schoolId, List<PreparedItem> items) {}

  private record PreparedItem(UUID classId, UUID priceVersionId, List<CourseLine> courses) {}
}
