package org.teraschool.funds.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.OrganizationStateCheck;

/**
 * 待付现金退款是学校/校区停用的阻断项。
 *
 * <p>只看 funds.cash_refund 的 PREPARED 事实（已冻结但尚未实际支付），必须先支付或取消；资金事实归本模块。 校区归属字段归报名模块，本类只做停用预览所需的窄只读
 * join：按 refund.school_id、状态和 enrollment.campus_id 过滤，并用 limit/count 保持结果有界。两表均强制
 * RLS，调用方已在机构事务/写锁内，禁止跨域写表。报名表若调整 campus_id 或租户/学校归属，本查询必须同步回归。
 *
 * <p>阻断摘要只给分类、数量和稳定定位，不返回金额、人事或学员敏感信息；金额仍走原资金业务入口和授权。
 */
@Component
public class FundsOrganizationState implements OrganizationStateCheck {
  private static final int LIMIT = 200;
  private final DSLContext sql;

  public FundsOrganizationState(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public String source() {
    return "funds.cash_refund";
  }

  @Override
  public List<Blocker> blockers(Scope scope) {
    if (scope == null || scope.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var rows =
        sql.fetch(
            "select f.id,f.enrollment_id,f.status,e.campus_id"
                + " from funds.cash_refund f"
                + " join enrollment.enrollment e"
                + " on e.tenant_id=f.tenant_id and e.id=f.enrollment_id"
                + " where f.school_id=? and f.status='PREPARED'"
                + " and (?::uuid is null or e.campus_id=?)"
                + " order by f.prepared_at,f.id limit ?",
            scope.schoolId(),
            scope.campusId(),
            scope.campusId(),
            LIMIT + 1);
    long total =
        sql.fetchOne(
                "select count(*) from funds.cash_refund f"
                    + " join enrollment.enrollment e"
                    + " on e.tenant_id=f.tenant_id and e.id=f.enrollment_id"
                    + " where f.school_id=? and f.status='PREPARED'"
                    + " and (?::uuid is null or e.campus_id=?)",
                scope.schoolId(),
                scope.campusId(),
                scope.campusId())
            .get(0, Long.class);
    var result = new ArrayList<Blocker>();
    for (var row : rows.subList(0, Math.min(LIMIT, rows.size()))) {
      UUID id = row.get("id", UUID.class);
      result.add(
          new Blocker(
              "CASH_REFUND_PREPARED",
              "CASH_REFUND_PREPARED",
              "待付现金退款尚未支付或取消",
              id,
              "退款单 " + id + " · 报名 " + row.get("enrollment_id", UUID.class),
              row.get("status", String.class),
              scope.schoolId(),
              row.get("campus_id", UUID.class)));
    }
    if (total > result.size())
      result.add(
          new Blocker(
              "CASH_REFUND_PREPARED",
              "CASH_REFUND_TRUNCATED",
              "还有 " + (total - result.size()) + " 条待付退款未在列表中显示",
              null,
              "请先在资金退款入口处理",
              "PREPARED",
              scope.schoolId(),
              scope.campusId()));
    return List.copyOf(result);
  }
}
