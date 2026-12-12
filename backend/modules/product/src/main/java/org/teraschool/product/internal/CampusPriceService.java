package org.teraschool.product.internal;

import static org.teraschool.organization.internal.generated.Tables.UNIT;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.product.api.CampusPrice;
import org.teraschool.product.api.CampusPriceCommands;
import org.teraschool.product.api.CampusPriceQueries;
import org.teraschool.product.api.PriceCourse;
import org.teraschool.product.api.ProductConflict;
import org.teraschool.product.api.SaveCampusPrices;

/**
 * 校区差异价：同一价格版本可按校区覆盖课程、课时与金额（旧系统 H_Curricula_Price_School 语义）。
 *
 * <p>差异价只在草稿版本上维护；发布时随版本一起冻结为快照，报名按本校区快照取价。
 */
@Service
public class CampusPriceService implements CampusPriceCommands, CampusPriceQueries {
  private static final Pattern DECIMAL = Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final BigDecimal MAX_AMOUNT = new BigDecimal("999999999999.99");
  private static final BigDecimal MAX_HOURS = new BigDecimal("9999999.99");
  private static final int MAX_ROWS = 500;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  public CampusPriceService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public List<CampusPrice> campusPrices(UUID priceVersionId) {
    if (priceVersionId == null) throw new IllegalArgumentException("需要价格版本");
    var scope = actors.requireResourceScope("PRODUCT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var price = requirePriceRow(priceVersionId);
          requireReadable(scope, price.get("school_id", UUID.class));
          return rows(priceVersionId);
        });
  }

  @Override
  public List<CampusOption> campuses(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("PRODUCT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var school = schools.require(schoolId);
          requireReadable(scope, school.id());
          return sql.select(UNIT.ID, UNIT.NAME, UNIT.ACTIVE)
              .from(UNIT)
              .where(UNIT.SCHOOL_ID.eq(school.id()))
              .and(UNIT.KIND.eq("CAMPUS"))
              .orderBy(UNIT.NAME)
              .fetch(
                  row ->
                      new CampusOption(row.get(UNIT.ID), row.get(UNIT.NAME), row.get(UNIT.ACTIVE)));
        });
  }

  @Override
  public List<CampusPrice> saveCampusPrices(UUID priceVersionId, SaveCampusPrices command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return saveWithTrace(priceVersionId, command);
    }
  }

  private List<CampusPrice> saveWithTrace(UUID priceVersionId, SaveCampusPrices command) {
    if (priceVersionId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要价格版本和请求身份");
    if (command.campuses().size() > MAX_ROWS)
      throw new IllegalArgumentException("单次维护的校区不能超过 " + MAX_ROWS + " 个");
    var scope = actors.requireResourceScope("PRODUCT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("PRODUCT");
          var price = requirePriceRow(priceVersionId);
          var schoolId = price.get("school_id", UUID.class);
          requireMaintainable(verified, schoolId);
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能维护校区差异价");
          if (!"DRAFT".equals(price.get("status", String.class)))
            throw new ProductConflict("CAMPUS_PRICE_VERSION_NOT_DRAFT");
          if (command.expectedVersion() != null
              && !price.get("version", Long.class).equals(command.expectedVersion()))
            throw new ProductConflict("VERSION_CONFLICT");
          var basePrice = price.get("price", BigDecimal.class);
          var baseHours = price.get("hours", BigDecimal.class);
          var baseFee = price.get("service_fee", BigDecimal.class);
          var primary =
              price.get("curriculum_id", UUID.class) == null
                  ? null
                  : new PriceCourse(
                      price.get("curriculum_id", UUID.class),
                      price.get("curriculum_name", String.class),
                      null,
                      null);
          var rows = new ArrayList<Validated>();
          var campuses = new HashSet<UUID>();
          for (var input : command.campuses()) {
            if (input == null || input.campusId() == null)
              throw new IllegalArgumentException("校区不能为空");
            if (!campuses.add(input.campusId()))
              throw new IllegalArgumentException("同一校区不能重复维护差异价");
            schools.requireCampus(schoolId, input.campusId());
            rows.add(validate(input, basePrice, baseHours, baseFee, primary));
          }
          var print =
              fingerprint(
                  "PRICE_CAMPUS",
                  priceVersionId.toString(),
                  rows.stream()
                      .map(Validated::print)
                      .reduce("", (left, right) -> left + right + "\u001e"));
          var previous = previousRequest(scope, command.requestId(), print, "PRICE_CAMPUS");
          if (previous != null) return rows(priceVersionId);
          sql.execute("delete from product.price_campus where price_version_id=?", priceVersionId);
          for (var row : rows) {
            var id = UUID.randomUUID();
            sql.execute(
                "insert into product.price_campus(id,tenant_id,school_id,price_version_id,campus_id,"
                    + "price,hours,service_fee) values (?,?,?,?,?,?,?,?)",
                id,
                scope.tenantId(),
                schoolId,
                priceVersionId,
                row.campusId(),
                row.price(),
                row.hours(),
                row.serviceFee());
            var position = 0;
            for (var course : row.courses()) {
              position++;
              sql.execute(
                  "insert into product.price_campus_course(tenant_id,price_campus_id,position,"
                      + "curriculum_id,curriculum_name,hours,amount) values (?,?,?,?,?,?,?)",
                  scope.tenantId(),
                  id,
                  position,
                  course.curriculumId(),
                  course.curriculumName(),
                  course.hours(),
                  course.amount());
            }
          }
          var updated =
              sql.execute(
                  "update product.price_version set version=version+1 where id=? and version=?",
                  priceVersionId,
                  price.get("version", Long.class));
          if (updated != 1) throw new ProductConflict("VERSION_CONFLICT");
          rememberRequest(scope, command.requestId(), "PRICE_CAMPUS", priceVersionId, print);
          audit(scope, "PRICE_CAMPUS_UPDATED", priceVersionId, schoolId, "campuses=" + rows.size());
          return rows(priceVersionId);
        });
  }

  private record Validated(
      UUID campusId,
      BigDecimal price,
      BigDecimal hours,
      BigDecimal serviceFee,
      List<CourseLine> courses) {
    String print() {
      return campusId
          + "/"
          + price.toPlainString()
          + "/"
          + hours.toPlainString()
          + "/"
          + serviceFee.toPlainString()
          + "/"
          + courses.stream()
              .map(
                  course ->
                      course.curriculumId()
                          + ":"
                          + course.hours().toPlainString()
                          + ":"
                          + course.amount().toPlainString())
              .reduce("", (left, right) -> left + right + ",");
    }
  }

  private record CourseLine(
      UUID curriculumId, String curriculumName, BigDecimal hours, BigDecimal amount) {}

  private Validated validate(
      SaveCampusPrices.CampusPriceInput input,
      BigDecimal basePrice,
      BigDecimal baseHours,
      BigDecimal baseFee,
      PriceCourse primary) {
    var price =
        input.price() == null || input.price().isBlank() ? basePrice : amount(input.price(), "校区价");
    var hours =
        input.hours() == null || input.hours().isBlank()
            ? baseHours
            : positive(input.hours(), "校区课时");
    var serviceFee =
        input.serviceFee() == null || input.serviceFee().isBlank()
            ? baseFee
            : amount(input.serviceFee(), "校区服务费");
    if (price.signum() <= 0) throw new IllegalArgumentException("校区价必须大于 0");
    if (price.compareTo(serviceFee) < 0) throw new IllegalArgumentException("校区价不能低于校区服务费");
    if (primary == null) throw new IllegalArgumentException("价格版本缺少主课程，不能维护校区差异价");
    var lines = new ArrayList<CourseLine>();
    if (input.courses().isEmpty()) {
      lines.add(new CourseLine(primary.curriculumId(), primary.curriculumName(), hours, price));
    } else {
      var seen = new HashSet<UUID>();
      BigDecimal totalHours = BigDecimal.ZERO.setScale(2);
      BigDecimal totalAmount = BigDecimal.ZERO.setScale(2);
      for (var course : input.courses()) {
        if (course == null || course.curriculumId() == null)
          throw new IllegalArgumentException("差异价课程行缺少课程");
        if (!seen.add(course.curriculumId())) throw new IllegalArgumentException("差异价课程不能重复");
        var curriculum = curriculum(course.curriculumId());
        var lineHours = positive(course.hours(), "差异价课程课时");
        var lineAmount = amount(course.amount(), "差异价课程金额");
        totalHours = totalHours.add(lineHours);
        totalAmount = totalAmount.add(lineAmount);
        lines.add(new CourseLine(course.curriculumId(), curriculum, lineHours, lineAmount));
      }
      if (totalHours.compareTo(hours) != 0) throw new IllegalArgumentException("差异价课程课时合计必须等于校区课时");
      if (totalAmount.compareTo(price) != 0) throw new IllegalArgumentException("差异价课程金额合计必须等于校区价");
    }
    return new Validated(input.campusId(), price, hours, serviceFee, List.copyOf(lines));
  }

  /** 发布时把校区差异价冻结为快照，报名只读快照。事务由调用方提供。 */
  public void freeze(UUID tenantId, UUID priceVersionId) {
    sql.execute(
        "delete from product.price_campus_course_snapshot where price_version_id=?",
        priceVersionId);
    sql.execute(
        "delete from product.price_campus_snapshot where price_version_id=?", priceVersionId);
    sql.execute(
        "insert into product.price_campus_snapshot(tenant_id,school_id,price_version_id,campus_id,price,"
            + "hours,service_fee,published_at) select tenant_id,school_id,price_version_id,campus_id,"
            + "price,hours,service_fee,now() from product.price_campus where price_version_id=?",
        priceVersionId);
    sql.execute(
        "insert into product.price_campus_course_snapshot(tenant_id,price_version_id,campus_id,"
            + "position,curriculum_id,curriculum_name,hours,amount)"
            + " select c.tenant_id,p.price_version_id,p.campus_id,c.position,c.curriculum_id,"
            + "c.curriculum_name,c.hours,c.amount from product.price_campus_course c"
            + " join product.price_campus p on p.id=c.price_campus_id"
            + " where p.price_version_id=? order by p.campus_id,c.position",
        priceVersionId);
  }

  private List<CampusPrice> rows(UUID priceVersionId) {
    var courses = new HashMap<UUID, List<PriceCourse>>();
    sql.fetch(
            "select c.price_campus_id,c.curriculum_id,c.curriculum_name,c.hours,c.amount"
                + " from product.price_campus_course c join product.price_campus p"
                + " on p.id=c.price_campus_id where p.price_version_id=? order by p.campus_id,c.position",
            priceVersionId)
        .forEach(
            row ->
                courses
                    .computeIfAbsent(
                        row.get("price_campus_id", UUID.class), key -> new ArrayList<>())
                    .add(
                        new PriceCourse(
                            row.get("curriculum_id", UUID.class),
                            row.get("curriculum_name", String.class),
                            money(row.get("hours", BigDecimal.class)),
                            money(row.get("amount", BigDecimal.class)))));
    return sql.fetch(
            "select p.price_version_id,p.id as price_campus_id,p.campus_id,u.name as campus_name,"
                + "p.price,p.hours,p.service_fee"
                + " from product.price_campus p join organization.unit u"
                + " on u.id=p.campus_id and u.tenant_id=p.tenant_id"
                + " where p.price_version_id=? order by u.name,p.campus_id",
            priceVersionId)
        .map(
            row ->
                new CampusPrice(
                    row.get("price_version_id", UUID.class),
                    row.get("campus_id", UUID.class),
                    row.get("campus_name", String.class),
                    money(row.get("price", BigDecimal.class)),
                    money(row.get("hours", BigDecimal.class)),
                    money(row.get("service_fee", BigDecimal.class)),
                    courses.getOrDefault(row.get("price_campus_id", UUID.class), List.of())));
  }

  private Record requirePriceRow(UUID priceVersionId) {
    var row =
        sql.fetchOne(
            "select pv.id,pv.product_id,pv.price,pv.hours,pv.service_fee,pv.status,pv.version,"
                + "p.school_id,p.curriculum_id,c.name as curriculum_name"
                + " from product.price_version pv join product.product p on p.id=pv.product_id"
                + " left join product.curriculum c on c.id=p.curriculum_id where pv.id=?",
            priceVersionId);
    if (row == null) throw new AccessDeniedException("价格版本不存在或不可访问");
    return row;
  }

  private String curriculum(UUID curriculumId) {
    var name = sql.fetchOne("select name from product.curriculum where id=?", curriculumId);
    if (name == null) throw new IllegalArgumentException("课程不存在或不可访问");
    return name.get("name", String.class);
  }

  private void requireReadable(ResourceScope scope, UUID schoolId) {
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的价格读取权限");
  }

  private void requireMaintainable(ResourceScope scope, UUID schoolId) {
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的价格读取权限");
    if (!scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的价格维护权限");
  }

  private BigDecimal amount(String value, String label) {
    if (value == null || !DECIMAL.matcher(value.strip()).matches())
      throw new IllegalArgumentException(label + "须为不超过两位小数的非负金额");
    var amount = new BigDecimal(value.strip()).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() < 0 || amount.compareTo(MAX_AMOUNT) > 0)
      throw new IllegalArgumentException(label + "超出允许范围");
    return amount;
  }

  private BigDecimal positive(String value, String label) {
    var amount = amount(value, label);
    if (amount.signum() <= 0) throw new IllegalArgumentException(label + "必须大于 0");
    if (amount.compareTo(MAX_HOURS) > 0) throw new IllegalArgumentException(label + "超出允许范围");
    return amount;
  }

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private UUID previousRequest(
      ResourceScope scope, UUID requestId, String fingerprint, String kind) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint,kind from product.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            scope.tenantId(),
            scope.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class))
        || !kind.equals(row.get("kind", String.class)))
      throw new ProductConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(
      ResourceScope scope, UUID requestId, String kind, UUID resource, String fingerprint) {
    sql.execute(
        "insert into product.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        requestId,
        kind,
        resource,
        fingerprint);
  }

  private String fingerprint(String kind, String... parts) {
    var text = kind + "\u001f" + String.join("\u001f", parts);
    try {
      var digest =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      var hex = new StringBuilder(digest.length * 2);
      for (byte value : digest) hex.append(String.format(Locale.ROOT, "%02x", value));
      return hex.toString();
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("无法计算请求摘要", unavailable);
    }
  }

  private void audit(
      ResourceScope scope, String action, UUID resource, UUID school, String fields) {
    sql.execute(
        "insert into audit.product_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        action,
        resource,
        school,
        fields,
        RequestTrace.id());
  }
}
