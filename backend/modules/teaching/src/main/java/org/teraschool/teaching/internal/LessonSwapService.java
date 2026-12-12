package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.LessonSwap;

/** 换课的原始课关系查询与导出：按换出课次日期检索，操作人取登记账号的登录名。 */
@Service
class LessonSwapService implements LessonSwap {
  private static final String READ = "TEACHING_READ";
  private static final long MAX_RANGE_DAYS = 366;

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final TeachingLookups lookups;

  LessonSwapService(
      DSLContext sql, TenantTransactions tx, CurrentActor actors, TeachingLookups lookups) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.lookups = lookups;
  }

  @Override
  public LessonSwapJournal journal(UUID schoolId, String from, String to) {
    var actor = actors.requireAction(READ);
    var range = range(from, to);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(READ);
          requireSchool(verified, schoolId);
          return new LessonSwapJournal(
              range.from().toString(),
              range.to().toString(),
              query(schoolId, range),
              overCapacityAllowed(verified, schoolId));
        });
  }

  @Override
  public String exportCsv(UUID schoolId, String from, String to) {
    var actor = actors.requireAction(READ);
    var range = range(from, to);
    return tx.execute(
        actor.tenantId(),
        () -> {
          requireSchool(actors.requireActionInTransaction(READ), schoolId);
          var rows = new ArrayList<String>();
          rows.add(
              String.join(
                  ",",
                  List.of(
                      "换课单号", "学员", "换出班级", "换出日期", "换出开始", "换出课时", "换入班级", "换入日期", "换入开始", "换入课时",
                      "课时差", "差额金额", "超额换入", "操作人", "操作时间", "原因")));
          for (var item : query(schoolId, range))
            rows.add(
                String.join(
                    ",",
                    List.of(
                        csv(item.id().toString()),
                        csv(item.studentName()),
                        csv(item.sourceClassName()),
                        csv(item.sourceLessonDate()),
                        csv(item.sourceStartsAt()),
                        csv(item.sourceHours().toPlainString()),
                        csv(item.targetClassName()),
                        csv(item.targetLessonDate()),
                        csv(item.targetStartsAt()),
                        csv(item.targetHours().toPlainString()),
                        csv(item.hoursDelta().toPlainString()),
                        csv(item.amountDelta().toPlainString()),
                        csv(item.overCapacity() ? "是" : "否"),
                        csv(item.operatorLogin()),
                        csv(item.operatedAt()),
                        csv(item.reason()))));
          return String.join("\n", rows);
        });
  }

  private List<LessonSwapView> query(UUID schoolId, Range range) {
    return sql.fetch(
            "select g.id,g.enrollment_id,st.name as student_name,"
                + "g.source_lesson_id,sc.name as source_class,sl.lesson_date as source_date,"
                + "sl.starts_at as source_starts_at,sl.hours as source_hours,"
                + "g.target_lesson_id,tc.name as target_class,tl.lesson_date as target_date,"
                + "tl.starts_at as target_starts_at,tl.hours as target_hours,"
                + "g.hours_delta,g.amount_delta,g.over_capacity,g.reason,g.created_at,"
                + "coalesce(actor.login,'') as operator_login"
                + " from teaching.lesson_makeup_guest g"
                + " join teaching.lesson sl on sl.id=g.source_lesson_id"
                + " join teaching.class sc on sc.id=sl.class_id"
                + " join teaching.lesson tl on tl.id=g.target_lesson_id"
                + " join teaching.class tc on tc.id=tl.class_id"
                + " join enrollment.enrollment e on e.id=g.enrollment_id"
                + " join archive.student st on st.id=e.student_id"
                + " left join identity.account actor on actor.tenant_id=g.tenant_id and actor.id=g.requested_by"
                + " where tc.school_id=? and sl.lesson_date between ? and ?"
                + " order by sl.lesson_date desc,sl.starts_at desc,g.created_at desc,g.id",
            schoolId,
            range.from(),
            range.to())
        .map(
            row ->
                new LessonSwapView(
                    row.get("id", UUID.class),
                    row.get("enrollment_id", UUID.class),
                    row.get("student_name", String.class),
                    row.get("source_lesson_id", UUID.class),
                    row.get("source_class", String.class),
                    lookups.date(row.get("source_date", LocalDate.class)),
                    lookups.time(row.get("source_starts_at", LocalTime.class)),
                    row.get("source_hours", BigDecimal.class),
                    row.get("target_lesson_id", UUID.class),
                    row.get("target_class", String.class),
                    lookups.date(row.get("target_date", LocalDate.class)),
                    lookups.time(row.get("target_starts_at", LocalTime.class)),
                    row.get("target_hours", BigDecimal.class),
                    row.get("hours_delta", BigDecimal.class),
                    row.get("amount_delta", BigDecimal.class),
                    Boolean.TRUE.equals(row.get("over_capacity", Boolean.class)),
                    row.get("operator_login", String.class),
                    row.get("reason", String.class),
                    row.get("created_at", java.time.OffsetDateTime.class) == null
                        ? null
                        : row.get("created_at", java.time.OffsetDateTime.class)
                            .toInstant()
                            .toString()));
  }

  private void requireSchool(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的换课查看权限");
  }

  private boolean overCapacityAllowed(Actor actor, UUID schoolId) {
    try {
      return actors
          .requireActionInTransaction("TEACHING_SWAP_OVERCAPACITY")
          .schools()
          .contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private static Range range(String from, String to) {
    var begin = date(from, "起始日期");
    var end = date(to, "结束日期");
    if (begin.isAfter(end)) throw new IllegalArgumentException("起始日期不能晚于结束日期");
    if (ChronoUnit.DAYS.between(begin, end) > MAX_RANGE_DAYS)
      throw new IllegalArgumentException("换课查询区间不能超过 " + MAX_RANGE_DAYS + " 天");
    return new Range(begin, end);
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "必填");
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  private static String csv(String value) {
    if (value == null) return "";
    var safe = value.replace("\"", "\"\"");
    if (value.startsWith("=")
        || value.startsWith("+")
        || value.startsWith("-")
        || value.startsWith("@")) safe = "'" + safe;
    return "\"" + safe + "\"";
  }

  private record Range(LocalDate from, LocalDate to) {}
}
