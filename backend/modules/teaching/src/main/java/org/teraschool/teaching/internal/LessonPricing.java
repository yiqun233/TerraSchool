package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;
import org.teraschool.enrollment.api.EnrollmentAccess.EnrollmentRef;
import org.teraschool.teaching.api.TeachingConflict;

/** 从报名选择计价依据，关课和更正共用净余额、尾差和课时精度。 */
@Component
class LessonPricing {
  record Basis(int mode, UUID curriculum, BigDecimal price, BigDecimal hours) {
    boolean courseCap() {
      return mode == 3 || mode == 5;
    }

    BigDecimal regularAmount(BigDecimal quantity) {
      return price
          .divide(hours, 6, RoundingMode.HALF_UP)
          .multiply(quantity)
          .setScale(2, RoundingMode.HALF_UP);
    }
  }

  private final DSLContext sql;
  private final TeachingLookups lookups;

  LessonPricing(DSLContext sql, TeachingLookups lookups) {
    this.sql = sql;
    this.lookups = lookups;
  }

  Basis currentBasis(EnrollmentRef enrollment, UUID lessonCurriculum) {
    var mode = enrollment.settlementMode();
    if (mode < 1 || mode > 5) return null;
    var price = enrollment.price();
    var hours = enrollment.hours();
    UUID curriculum = null;
    if (mode == 2 || mode == 3 || mode == 5) {
      var course = enrolledCourse(enrollment, lessonCurriculum);
      if (course == null) return null;
      curriculum = course.curriculumId();
      price = course.amount();
      hours = course.hours();
      if (mode == 5) {
        price = price.subtract(course.cancelledAmount());
        hours = hours.subtract(course.cancelledHours());
      }
    } else {
      var discount = enrollment.discount();
      if (discount != null && discount.signum() > 0) price = price.subtract(discount);
      if (mode == 4) {
        price = price.subtract(cancelledAmount(enrollment.id()));
        hours = hours.subtract(enrollment.cancelledHours());
      }
    }
    return hours.signum() <= 0
        ? null
        : new Basis(mode, curriculum, price.max(BigDecimal.ZERO), hours);
  }

  void remember(UUID tenant, UUID lesson, UUID enrollment, Basis basis) {
    sql.execute(
        "insert into teaching.lesson_settlement_basis(tenant_id,lesson_id,enrollment_id,"
            + "settlement_mode,price_snapshot,hours_snapshot,curriculum_id) values (?,?,?,?,?,?,?)",
        tenant,
        lesson,
        enrollment,
        basis.mode(),
        basis.price(),
        basis.hours(),
        basis.curriculum());
  }

  BigDecimal lessonHours(UUID lesson, UUID enrollment) {
    return netLesson(lesson, enrollment).get("hours", BigDecimal.class);
  }

  Record netLesson(UUID lesson, UUID enrollment) {
    return sql.fetchOne(
        "select coalesce(sum(hours),0) as hours,coalesce(sum(amount),0) as amount"
            + " from teaching.consumption where lesson_id=? and enrollment_id=?",
        lesson,
        enrollment);
  }

  BigDecimal amount(
      EnrollmentRef enrollment,
      Basis basis,
      BigDecimal quantity,
      BigDecimal oldHours,
      BigDecimal oldAmount,
      boolean refuseEmpty) {
    var totalCapacity = enrollment.hours().subtract(enrollment.cancelledHours());
    var totalExceptLesson = lookups.consumedHours(enrollment.id()).subtract(oldHours);
    var capacity = totalCapacity;
    var consumedExceptLesson = totalExceptLesson;
    if (basis.courseCap()) {
      var course = enrolledCourse(enrollment, basis.curriculum());
      if (course == null) throw new TeachingConflict("LESSON_PRICING_UNAVAILABLE");
      capacity = course.hours().subtract(course.cancelledHours());
      consumedExceptLesson =
          lookups.consumedHours(enrollment.id(), basis.curriculum()).subtract(oldHours);
    }
    var remaining =
        capacity.subtract(consumedExceptLesson).min(totalCapacity.subtract(totalExceptLesson));
    if (remaining.signum() <= 0 && !refuseEmpty) return null;
    if (quantity.compareTo(remaining) > 0)
      throw new TeachingConflict("LESSON_HOURS_EXCEED_REMAINING");
    if (basis.mode() == 2 || consumedExceptLesson.add(quantity).compareTo(capacity) != 0)
      return basis.regularAmount(quantity);
    // 用应收上限吸收分摊尾差，当前课次已有的净额先从汇总中扣除。
    var trailingFee = basis.price();
    if (basis.mode() == 1) trailingFee = trailingFee.subtract(cancelledAmount(enrollment.id()));
    if (basis.mode() == 3)
      trailingFee =
          trailingFee.subtract(enrolledCourse(enrollment, basis.curriculum()).cancelledAmount());
    var posted =
        consumedAmount(enrollment.id(), basis.courseCap() ? basis.curriculum() : null)
            .subtract(oldAmount);
    return trailingFee.subtract(posted).max(BigDecimal.ZERO);
  }

  private static org.teraschool.enrollment.api.EnrollmentAccess.CourseRef enrolledCourse(
      EnrollmentRef enrollment, UUID curriculum) {
    return enrollment.courses().stream()
        .filter(course -> course.curriculumId().equals(curriculum))
        .findFirst()
        .orElse(null);
  }

  private BigDecimal cancelledAmount(UUID enrollment) {
    return sql.fetchOne(
            "select coalesce(sum(amount),0) from enrollment.hours_cancellation"
                + " where enrollment_id=?",
            enrollment)
        .get(0, BigDecimal.class);
  }

  private BigDecimal consumedAmount(UUID enrollment, UUID curriculum) {
    if (curriculum == null)
      return sql.fetchOne(
              "select coalesce(sum(amount),0) from teaching.consumption" + " where enrollment_id=?",
              enrollment)
          .get(0, BigDecimal.class);
    return sql.fetchOne(
            "select coalesce(sum(amount),0) from teaching.consumption"
                + " where enrollment_id=? and curriculum_id=?",
            enrollment,
            curriculum)
        .get(0, BigDecimal.class);
  }
}
