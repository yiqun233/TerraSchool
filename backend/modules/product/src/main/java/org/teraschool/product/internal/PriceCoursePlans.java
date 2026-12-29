package org.teraschool.product.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;
import org.teraschool.product.api.PriceCourse;
import org.teraschool.product.api.ProductConflict;
import org.teraschool.product.api.ProductCurriculum;

@Component
class PriceCoursePlans {
  private final DSLContext sql;

  PriceCoursePlans(DSLContext sql) {
    this.sql = sql;
  }

  Map<UUID, List<PriceCourse>> byVersion(Collection<UUID> versions) {
    return byVersion(versions, null);
  }

  Map<UUID, List<PriceCourse>> byVersion(Collection<UUID> versions, UUID campusId) {
    var result = new HashMap<UUID, List<PriceCourse>>();
    if (versions.isEmpty()) return result;
    var version = DSL.field("price_version_id", UUID.class);
    var course = DSL.field("curriculum_id", UUID.class);
    var name = DSL.field("curriculum_name", String.class);
    var hours = DSL.field("hours", BigDecimal.class);
    var amount = DSL.field("amount", BigDecimal.class);
    for (var row :
        sql.select(version, course, name, hours, amount)
            .from(
                campusId == null ? "product.price_course" : "product.price_campus_course_snapshot")
            .where(version.in(versions))
            .and(
                campusId == null
                    ? DSL.noCondition()
                    : DSL.field("campus_id", UUID.class).eq(campusId))
            .orderBy(version, DSL.field("position"))
            .fetch()) {
      result
          .computeIfAbsent(row.get(version), key -> new ArrayList<>())
          .add(
              new PriceCourse(
                  row.get(course),
                  row.get(name),
                  row.get(hours).toPlainString(),
                  row.get(amount).toPlainString()));
    }
    return result;
  }

  void freeze(
      UUID tenant,
      UUID version,
      BigDecimal price,
      BigDecimal hours,
      ProductCurriculum primary,
      List<ProductCurriculum> composition) {
    if (hours.signum() == 0) return;
    if (composition.size() <= 1) {
      var course = composition.isEmpty() ? primary : composition.getFirst();
      insert(tenant, version, 1, course, hours, price);
      return;
    }
    var assigned =
        composition.stream()
            .map(course -> new BigDecimal(course.hours()))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    if (assigned.compareTo(hours) != 0
        || composition.stream().anyMatch(course -> new BigDecimal(course.hours()).signum() <= 0))
      throw new ProductConflict("PRICE_COURSE_HOURS_MISMATCH");
    boolean explicit = composition.stream().anyMatch(course -> course.amount() != null);
    if (explicit
        && (composition.stream().anyMatch(course -> course.amount() == null)
            || composition.stream()
                    .map(course -> new BigDecimal(course.amount()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                    .compareTo(price)
                != 0)) throw new ProductConflict("PRICE_COURSE_AMOUNT_MISMATCH");
    BigDecimal elapsed = BigDecimal.ZERO;
    BigDecimal allocated = BigDecimal.ZERO;
    int position = 0;
    for (var course : composition) {
      var courseHours = new BigDecimal(course.hours());
      elapsed = elapsed.add(courseHours);
      // 按累计课时分配，逐行取差额，确保末行尾差和总价一致。
      var throughCourse =
          explicit
              ? allocated.add(new BigDecimal(course.amount()))
              : price.multiply(elapsed).divide(hours, 2, RoundingMode.HALF_UP);
      insert(tenant, version, ++position, course, courseHours, throughCourse.subtract(allocated));
      allocated = throughCourse;
    }
  }

  private void insert(
      UUID tenant,
      UUID version,
      int position,
      ProductCurriculum course,
      BigDecimal hours,
      BigDecimal amount) {
    sql.execute(
        "insert into product.price_course(tenant_id,price_version_id,position,curriculum_id,curriculum_name,hours,amount)"
            + " values (?,?,?,?,?,?,?)",
        tenant,
        version,
        position,
        course.curriculumId(),
        course.curriculumName(),
        hours,
        amount);
  }
}
