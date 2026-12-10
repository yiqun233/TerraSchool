package org.teraschool.teaching.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.OrganizationStateCheck;

/**
 * 尚未关闭的已排课次阻断学校/校区停用。
 *
 * <p>课次表属于教务，组织只通过本贡献接口读取；班级的 campus_id 是课次归属校区的真实来源。DRAFT 也是 “已排”但未发布的课次，仍需先取消/关闭。CANCELLED 但
 * closed_at 为空的课次同样未完成结算：教务关课明确 允许此类课次继续关闭并固化消费，停用会阻断后续收尾，因此也必须列为阻断；已关闭的历史课次不阻断。
 *
 * <p>本贡献用于停用预览时只作提示，调用方不因此提前持有机构写锁；真正的停用提交会在机构写锁内重新检查。 结果固定最多返回 200 条明细加 1
 * 条截断提示，与资金/审批阻断口径一致，避免单校大量课次拖垮预览。
 */
@Component
public class TeachingOrganizationState implements OrganizationStateCheck {
  private static final int LIMIT = 200;
  private static final String OPEN =
      "(l.status in ('DRAFT','PUBLISHED','CONFIRMED')"
          + " or (l.status='CANCELLED' and l.closed_at is null))";
  private final DSLContext sql;

  public TeachingOrganizationState(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public String source() {
    return "teaching.lesson";
  }

  @Override
  public List<Blocker> blockers(Scope scope) {
    if (scope == null || scope.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var rows =
        sql.fetch(
            "select l.id,l.status,l.lesson_date,l.starts_at,c.name as class_name,c.campus_id"
                + " from teaching.lesson l"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " where c.school_id=? and "
                + OPEN
                + " and (?::uuid is null or c.campus_id=?)"
                + " order by l.lesson_date,l.starts_at,l.id limit ?",
            scope.schoolId(),
            scope.campusId(),
            scope.campusId(),
            LIMIT + 1);
    var result = new ArrayList<Blocker>();
    for (var row : rows.subList(0, Math.min(LIMIT, rows.size()))) {
      UUID id = row.get("id", UUID.class);
      String status = row.get("status", String.class);
      result.add(
          new Blocker(
              "LESSON_OPEN",
              "CANCELLED".equals(status) ? "LESSON_CANCELLED_OPEN" : "LESSON_" + status,
              "CANCELLED".equals(status) ? "已取消课次尚未关闭结算，需先完成关闭/结算" : "课次尚未关闭，需先完成关闭/结算",
              id,
              row.get("class_name", String.class)
                  + " · "
                  + row.get("lesson_date", Object.class)
                  + " "
                  + row.get("starts_at", Object.class),
              status,
              scope.schoolId(),
              row.get("campus_id", UUID.class)));
    }
    long total =
        sql.fetchOne(
                "select count(*) from teaching.lesson l"
                    + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                    + " where c.school_id=? and "
                    + OPEN
                    + " and (?::uuid is null or c.campus_id=?)",
                scope.schoolId(),
                scope.campusId(),
                scope.campusId())
            .get(0, Long.class);
    if (total > result.size())
      result.add(
          new Blocker(
              "LESSON_OPEN",
              "LESSON_OPEN_TRUNCATED",
              "还有 " + (total - result.size()) + " 节课次未在列表中显示",
              null,
              "请先在教务课次入口处理",
              "OPEN",
              scope.schoolId(),
              scope.campusId()));
    return List.copyOf(result);
  }
}
