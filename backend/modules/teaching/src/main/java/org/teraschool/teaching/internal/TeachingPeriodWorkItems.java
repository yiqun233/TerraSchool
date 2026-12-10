package org.teraschool.teaching.internal;

import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.finance.api.PeriodWorkItem;
import org.teraschool.finance.api.PeriodWorkItemsProvider;

/** 教务域提供锁月后暂时不能关课或复核的事项数量。 */
@Service
class TeachingPeriodWorkItems implements PeriodWorkItemsProvider {
  private final DSLContext sql;

  TeachingPeriodWorkItems(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public String requiredAction() {
    return "TEACHING_READ";
  }

  @Override
  public List<PeriodWorkItem> pending(UUID schoolId, YearMonth period) {
    var from = period.atDay(1);
    var to = period.plusMonths(1).atDay(1);
    var openLessons =
        sql.fetchOne(
                "select count(*) from teaching.lesson l join teaching.class c"
                    + " on c.tenant_id=l.tenant_id and c.id=l.class_id"
                    + " where c.school_id=? and l.lesson_date>=? and l.lesson_date<? and l.status<>'CLOSED'",
                schoolId,
                from,
                to)
            .get(0, Long.class);
    var corrections =
        sql.fetchOne(
                "select count(*) from teaching.lesson_correction x"
                    + " join teaching.lesson l on l.tenant_id=x.tenant_id and l.id=x.lesson_id"
                    + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                    + " where c.school_id=? and l.lesson_date>=? and l.lesson_date<? and x.status='PENDING'",
                schoolId,
                from,
                to)
            .get(0, Long.class);
    return List.of(
        new PeriodWorkItem("UNSETTLED_LESSONS", "尚未关课的课次", openLessons),
        new PeriodWorkItem("PENDING_LESSON_CORRECTIONS", "等待复核的课次更正", corrections));
  }
}
