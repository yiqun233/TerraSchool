package org.teraschool.product.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.product.api.PriceAccess;
import org.teraschool.product.api.PriceSnapshot;

/** 价格版本读取的对外适配；租户隔离由强制 RLS 承担，授权由调用方负责。 */
@Service
public class PriceAccessView implements PriceAccess {
  private final DSLContext sql;
  private final PriceCoursePlans coursePlans;

  public PriceAccessView(DSLContext sql, PriceCoursePlans coursePlans) {
    this.sql = sql;
    this.coursePlans = coursePlans;
  }

  @Override
  public PriceSnapshot require(UUID priceVersionId) {
    if (priceVersionId == null) throw new IllegalArgumentException("需要价格版本");
    var row =
        sql.fetchOne(
            "select pv.id,pv.product_id,p.school_id,p.curriculum_id,c.name as curriculum_name,"
                + "p.name as product_name,pv.price,pv.hours,pv.service_fee,pv.settlement_mode,"
                + "pv.study_days,pv.status,pv.effective_from,pv.effective_to,p.one_on_one,pv.service_fee_plan"
                + " from product.price_version pv"
                + " join product.product p on p.id=pv.product_id"
                + " join product.curriculum c on c.id=p.curriculum_id"
                + " where pv.id=?",
            priceVersionId);
    if (row == null) throw new AccessDeniedException("价格版本不存在或不可访问");
    var courses =
        coursePlans.byVersion(List.of(priceVersionId)).getOrDefault(priceVersionId, List.of());
    var primary = courses.isEmpty() ? null : courses.getFirst();
    return new PriceSnapshot(
        row.get("id", UUID.class),
        row.get("product_id", UUID.class),
        row.get("school_id", UUID.class),
        primary == null ? row.get("curriculum_id", UUID.class) : primary.curriculumId(),
        primary == null ? row.get("curriculum_name", String.class) : primary.curriculumName(),
        row.get("product_name", String.class),
        money(row.get("price", BigDecimal.class)),
        money(row.get("hours", BigDecimal.class)),
        money(row.get("service_fee", BigDecimal.class)),
        row.get("settlement_mode", Integer.class),
        row.get("study_days", Integer.class),
        row.get("status", String.class),
        date(row.get("effective_from", LocalDate.class)),
        date(row.get("effective_to", LocalDate.class)),
        Boolean.TRUE.equals(row.get("one_on_one", Boolean.class)),
        courses,
        ServiceFeePlans.read(row.get("service_fee_plan", org.jooq.JSONB.class)));
  }

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private String date(LocalDate value) {
    return value == null ? null : value.toString();
  }
}
