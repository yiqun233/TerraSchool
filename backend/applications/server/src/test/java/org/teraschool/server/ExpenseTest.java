package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.finance.api.ExpenseCommands;
import org.teraschool.finance.api.ExpenseCommands.RecordExpense;
import org.teraschool.finance.api.ExpenseCommands.VoidExpense;
import org.teraschool.finance.api.ExpenseQueries;
import org.teraschool.finance.api.ExpenseSummary;
import org.teraschool.finance.api.ExpenseView;
import org.teraschool.finance.api.LockPeriod;
import org.teraschool.finance.api.PeriodCommands;
import org.teraschool.finance.api.PeriodConflict;
import org.teraschool.platform.api.ExportLimitExceeded;

/**
 * 成本与支出（H13-01）：登记校验、幂等重放、筛选分页、三类汇总、作废、锁月、导出与 5000 行上限。
 *
 * <p>2026-10 共 4 笔有效支出（房租 1000、水电 200.50、推广 300、其他 50），2026-09 有物料 150； 作废只改状态并保留原单，因此统计与导出必须排除
 * VOID；锁月按 occurred_on 所在月判断。
 */
@SpringBootTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ExpenseTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID SCHOOL = UUID.randomUUID();
  private static final UUID EAST = UUID.randomUUID();
  private static final UUID WEST = UUID.randomUUID();
  private static final UUID SCHOOL_B = UUID.randomUUID();
  private static final UUID LOCKED_SCHOOL = UUID.randomUUID();
  private static final UUID ADMIN = UUID.randomUUID();
  private static final UUID VIEWER = UUID.randomUUID();
  private static final UUID NOBODY = UUID.randomUUID();
  private static final String PASSWORD = "Passw0rd!Expense";

  private static UUID rent;
  private static UUID utilities;
  private static UUID promotion;
  private static UUID material;
  private static UUID other;
  private static UUID lockedExpense;
  private static UUID crossSchoolExpense;

  @Autowired ExpenseCommands expenseCommands;
  @Autowired ExpenseQueries expenseQueries;
  @Autowired PeriodCommands periodCommands;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    EngineeringTest.update("insert into identity.tenant(id,name) values (?,?)", TENANT, "支出测试机构");
    for (var row :
        List.of(
            new Object[] {SCHOOL, SCHOOL, "SCHOOL", "支出主校"},
            new Object[] {EAST, SCHOOL, "CAMPUS", "东校区"},
            new Object[] {WEST, SCHOOL, "CAMPUS", "西校区"},
            new Object[] {SCHOOL_B, SCHOOL_B, "SCHOOL", "支出分校"},
            new Object[] {LOCKED_SCHOOL, LOCKED_SCHOOL, "SCHOOL", "支出锁月校"}))
      EngineeringTest.update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,?,?)",
          row[0],
          TENANT,
          row[1],
          row[2],
          row[3]);

    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var row :
        List.of(
            new Object[] {ADMIN, "expense-admin"},
            new Object[] {VIEWER, "expense-viewer"},
            new Object[] {NOBODY, "expense-nobody"}))
      EngineeringTest.update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          row[0],
          TENANT,
          loginName((String) row[1]),
          encoder.encode(PASSWORD));

    grant(ADMIN, SCHOOL, "EXPENSE_READ", "EXPENSE_MAINTAIN");
    grant(ADMIN, SCHOOL_B, "EXPENSE_READ");
    grant(ADMIN, LOCKED_SCHOOL, "EXPENSE_READ", "EXPENSE_MAINTAIN", "PERIOD_READ", "PERIOD_LOCK");
    grant(VIEWER, SCHOOL, "EXPENSE_READ");

    lockedExpense =
        insertExpense(LOCKED_SCHOOL, null, "OTHER", "999.00", "2026-11-03", "锁月支出", "locked-seed");
    crossSchoolExpense =
        insertExpense(SCHOOL_B, null, "RENT", "120.00", "2026-10-08", "分校房租", "school-b-seed");
  }

  @Test
  @Order(1)
  void recordValidatesAmountDateCategoryAndTextLimits() {
    assertInvalidRecord("0", "支出金额必须大于0");
    assertInvalidRecord("0.00", "支出金额必须大于0");
    assertInvalidRecord("1000.123", "支出金额必须是两位小数以内的金额");
    assertInvalidRecord("1234567890123", "支出金额必须是两位小数以内的金额");
    assertInvalidRecord("-100", "支出金额必须是两位小数以内的金额");
    assertInvalidRecord(null, "支出金额必须是两位小数以内的金额");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN, () -> expenseCommands.record(command("TRAVEL", "100", "2026-10-01"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("支出类别不合法");
    assertThatThrownBy(
            () -> asActor(ADMIN, () -> expenseCommands.record(command(null, "100", "2026-10-01"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("支出类别不合法");
    assertThatThrownBy(
            () ->
                asActor(ADMIN, () -> expenseCommands.record(command("RENT", "100", "2026-02-30"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("发生日期格式必须为 YYYY-MM-DD");
    assertThatThrownBy(
            () ->
                asActor(ADMIN, () -> expenseCommands.record(command("RENT", "100", "2026/10/01"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("发生日期格式必须为 YYYY-MM-DD");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseCommands.record(
                            new RecordExpense(
                                UUID.randomUUID(),
                                SCHOOL,
                                EAST,
                                "RENT",
                                "100.00",
                                "2026-10-01",
                                "房".repeat(101),
                                null,
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("供应商超出长度或含控制字符");

    rent =
        asActor(
                ADMIN,
                () ->
                    expenseCommands.record(
                        new RecordExpense(
                            UUID.randomUUID(),
                            SCHOOL,
                            EAST,
                            "rent",
                            "1000.00",
                            "2026-10-01",
                            "=cmd",
                            "十月房租",
                            "V-001")))
            .id();
    utilities =
        asActor(
                ADMIN,
                () ->
                    expenseCommands.record(
                        new RecordExpense(
                            UUID.randomUUID(),
                            SCHOOL,
                            WEST,
                            "UTILITIES",
                            "200.50",
                            "2026-10-02",
                            "供水公司",
                            "十月水电",
                            "V-002")))
            .id();
    promotion =
        asActor(
                ADMIN,
                () ->
                    expenseCommands.record(
                        new RecordExpense(
                            UUID.randomUUID(),
                            SCHOOL,
                            null,
                            "PROMOTION",
                            "300",
                            "2026-10-03",
                            null,
                            "秋季推广",
                            null)))
            .id();
    other =
        asActor(
                ADMIN,
                () ->
                    expenseCommands.record(
                        new RecordExpense(
                            UUID.randomUUID(),
                            SCHOOL,
                            null,
                            "OTHER",
                            "50.00",
                            "2026-10-04",
                            "杂项",
                            "待作废",
                            "V-004")))
            .id();
    material =
        asActor(
                ADMIN,
                () ->
                    expenseCommands.record(
                        new RecordExpense(
                            UUID.randomUUID(),
                            SCHOOL,
                            EAST,
                            "MATERIAL",
                            "150.00",
                            "2026-09-15",
                            "文具店",
                            "九月物料",
                            "V-009")))
            .id();

    var recorded =
        asActor(
            ADMIN,
            () ->
                expenseQueries.expenses(
                    SCHOOL, "2026-10-01", "2026-10-31", "", "RENT", null, 0, 10));
    assertThat(recorded.total()).isEqualTo(1);
    var view = recorded.rows().get(0);
    assertThat(view.id()).isEqualTo(rent);
    assertThat(view.category()).isEqualTo("RENT");
    assertThat(view.categoryLabel()).isEqualTo("房租");
    assertThat(view.amount()).isEqualTo("1000.00");
    assertThat(view.schoolName()).isEqualTo("支出主校");
    assertThat(view.campusName()).isEqualTo("东校区");
    assertThat(view.occurredOn()).isEqualTo("2026-10-01");
    assertThat(view.status()).isEqualTo("RECORDED");
    assertThat(view.version()).isZero();
    assertThat(view.supplier()).isEqualTo("=cmd");
  }

  @Test
  @Order(2)
  void recordReplaysByIdRequestAndRejectsFingerprintMismatch() {
    var requestId = UUID.randomUUID();
    var first =
        asActor(
            ADMIN,
            () ->
                expenseCommands.record(
                    new RecordExpense(
                        requestId,
                        SCHOOL,
                        EAST,
                        "MATERIAL",
                        "66.00",
                        "2026-10-05",
                        null,
                        "重放测试",
                        null)));
    var replay =
        asActor(
            ADMIN,
            () ->
                expenseCommands.record(
                    new RecordExpense(
                        requestId,
                        SCHOOL,
                        EAST,
                        "MATERIAL",
                        "66.00",
                        "2026-10-05",
                        null,
                        "重放测试",
                        null)));
    assertThat(replay.id()).isEqualTo(first.id());
    assertThat(replay.version()).isZero();

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseCommands.record(
                            new RecordExpense(
                                requestId,
                                SCHOOL,
                                EAST,
                                "MATERIAL",
                                "67.00",
                                "2026-10-05",
                                null,
                                "重放测试",
                                null))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    var total =
        asActor(
                ADMIN,
                () ->
                    expenseQueries.expenses(
                        SCHOOL, "2026-10-01", "2026-10-31", "", "", null, 0, 100))
            .total();
    // 十月内 4 笔种子 + 本方法重放的 66.00 = 5；九月物料不在该区间。
    assertThat(total).isEqualTo(5);
  }

  @Test
  @Order(3)
  void expensesFilterSortAndPaginate() {
    var firstPage =
        asActor(
            ADMIN,
            () -> expenseQueries.expenses(SCHOOL, "2026-09-01", "2026-10-31", "", "", null, 0, 2));
    assertThat(firstPage.total()).isEqualTo(6);
    assertThat(firstPage.rows()).hasSize(2);
    assertThat(firstPage.rows())
        .extracting(ExpenseView::occurredOn)
        .containsExactly("2026-10-05", "2026-10-04");
    var secondPage =
        asActor(
            ADMIN,
            () -> expenseQueries.expenses(SCHOOL, "2026-09-01", "2026-10-31", "", "", null, 1, 2));
    assertThat(secondPage.rows())
        .extracting(ExpenseView::occurredOn)
        .containsExactly("2026-10-03", "2026-10-02");
    assertThat(secondPage.rows())
        .extracting(ExpenseView::amount)
        .containsExactly("300.00", "200.50");

    var west =
        asActor(
            ADMIN,
            () -> expenseQueries.expenses(SCHOOL, "2026-10-01", "2026-10-31", "", "", WEST, 0, 10));
    assertThat(west.total()).isEqualTo(1);
    assertThat(west.rows().get(0).id()).isEqualTo(utilities);

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseQueries.expenses(
                            SCHOOL, "2026-10-01", "2026-10-31", "", "", null, -1, 10)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("分页超出范围");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseQueries.expenses(
                            SCHOOL, "2026-10-01", "2026-10-31", "", "", null, 0, 0)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("分页超出范围");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseQueries.expenses(
                            SCHOOL, "2026-10-01", "2026-10-31", "", "", null, 0, 101)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("分页超出范围");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseQueries.expenses(
                            SCHOOL, "2026-10-01", "2026-10-31", "PAID", "", null, 0, 10)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("支出状态不合法");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseQueries.expenses(
                            SCHOOL, "2026-10-01", "2026-10-31", "", "TRAVEL", null, 0, 10)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("支出类别不合法");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseQueries.expenses(
                            SCHOOL, "2026-10-31", "2026-10-01", "", "", null, 0, 10)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("结束日期不能早于开始日期");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseQueries.expenses(
                            SCHOOL, "2025-10-01", "2026-10-03", "", "", null, 0, 10)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("支出日期范围不能超过367天");
    var allowed =
        asActor(
            ADMIN,
            () -> expenseQueries.expenses(SCHOOL, "2025-10-01", "2026-10-02", "", "", null, 0, 10));
    // 366 天边界被接受；区间止于 10-02，只含 10-01、10-02 与九月物料 3 笔。
    assertThat(allowed.total()).isEqualTo(3);
  }

  @Test
  @Order(4)
  void summaryGroupsByCategoryMonthAndCampus() {
    var byCategory =
        asActor(
            ADMIN, () -> expenseQueries.summary(SCHOOL, "2026-09-01", "2026-10-31", "CATEGORY"));
    assertThat(byCategory.total()).isEqualTo("1766.50");
    assertThat(byCategory.count()).isEqualTo(6);
    var categories =
        byCategory.lines().stream()
            .collect(Collectors.toMap(ExpenseSummary.ExpenseSummaryLine::key, line -> line));
    assertThat(categories.get("RENT").amount()).isEqualTo("1000.00");
    assertThat(categories.get("RENT").label()).isEqualTo("房租");
    assertThat(categories.get("UTILITIES").amount()).isEqualTo("200.50");
    assertThat(categories.get("PROMOTION").amount()).isEqualTo("300.00");
    assertThat(categories.get("OTHER").amount()).isEqualTo("50.00");
    assertThat(categories.get("MATERIAL").amount()).isEqualTo("216.00");

    var byMonth =
        asActor(ADMIN, () -> expenseQueries.summary(SCHOOL, "2026-09-01", "2026-10-31", "MONTH"));
    assertThat(byMonth.total()).isEqualTo("1766.50");
    var months =
        byMonth.lines().stream()
            .collect(Collectors.toMap(ExpenseSummary.ExpenseSummaryLine::key, line -> line));
    assertThat(months.get("2026-10").amount()).isEqualTo("1616.50");
    assertThat(months.get("2026-10").count()).isEqualTo(5);
    assertThat(months.get("2026-09").amount()).isEqualTo("150.00");

    var byCampus =
        asActor(ADMIN, () -> expenseQueries.summary(SCHOOL, "2026-09-01", "2026-10-31", "CAMPUS"));
    assertThat(byCampus.total()).isEqualTo("1766.50");
    var campuses =
        byCampus.lines().stream()
            .collect(Collectors.toMap(ExpenseSummary.ExpenseSummaryLine::key, line -> line));
    assertThat(campuses.get(EAST.toString()).amount()).isEqualTo("1216.00");
    assertThat(campuses.get(WEST.toString()).amount()).isEqualTo("200.50");
    assertThat(campuses.get("").amount()).isEqualTo("350.00");
    assertThat(campuses.get("").label()).isEqualTo("未分配校区");

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () -> expenseQueries.summary(SCHOOL, "2026-09-01", "2026-10-31", "CLASS")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("汇总维度只能是 CATEGORY、MONTH 或 CAMPUS");

    var other =
        asActor(
            ADMIN, () -> expenseQueries.summary(SCHOOL_B, "2026-10-01", "2026-10-31", "CATEGORY"));
    assertThat(other.total()).isEqualTo("120.00");
    assertThat(other.count()).isEqualTo(1);
  }

  @Test
  @Order(5)
  void voidKeepsRecordExcludesFromSummaryAndRejectsReplayAndCrossSchool() {
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseCommands.voidExpense(
                            other, new VoidExpense(UUID.randomUUID(), " ", null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("作废必须填写原因");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseCommands.voidExpense(
                            other, new VoidExpense(UUID.randomUUID(), "重复报销", 9L))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("VERSION_CONFLICT");

    var requestId = UUID.randomUUID();
    var voided =
        asActor(
            ADMIN,
            () -> expenseCommands.voidExpense(other, new VoidExpense(requestId, "重复报销", 0L)));
    assertThat(voided.status()).isEqualTo("VOID");
    assertThat(voided.voidReason()).isEqualTo("重复报销");
    assertThat(voided.voidedBy()).isEqualTo(ADMIN.toString());
    assertThat(voided.voidedAt()).isNotBlank();
    assertThat(voided.version()).isEqualTo(1);
    assertThat(voided.amount()).isEqualTo("50.00");

    var replay =
        asActor(
            ADMIN,
            () -> expenseCommands.voidExpense(other, new VoidExpense(requestId, "重复报销", 0L)));
    assertThat(replay.status()).isEqualTo("VOID");
    assertThat(replay.version()).isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseCommands.voidExpense(
                            other, new VoidExpense(UUID.randomUUID(), "再作废", 1L))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("EXPENSE_ALREADY_VOID");

    var afterVoid =
        asActor(
            ADMIN, () -> expenseQueries.summary(SCHOOL, "2026-09-01", "2026-10-31", "CATEGORY"));
    assertThat(afterVoid.total()).isEqualTo("1716.50");
    assertThat(afterVoid.count()).isEqualTo(5);
    var voidOnly =
        asActor(
            ADMIN,
            () ->
                expenseQueries.expenses(
                    SCHOOL, "2026-10-01", "2026-10-31", "VOID", "", null, 0, 10));
    assertThat(voidOnly.total()).isEqualTo(1);
    assertThat(voidOnly.rows().get(0).id()).isEqualTo(other);

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseCommands.voidExpense(
                            crossSchoolExpense, new VoidExpense(UUID.randomUUID(), "跨校作废", null))))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该学校的支出维护权限");
  }

  @Test
  @Order(6)
  void lockedMonthBlocksRecordingAndVoidingButAllowsQueries() throws Exception {
    asActor(
        ADMIN,
        () ->
            periodCommands.lock(
                LOCKED_SCHOOL, new LockPeriod(LOCKED_SCHOOL, "2026-11", "月末结账", null)));

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseCommands.record(
                            new RecordExpense(
                                UUID.randomUUID(),
                                LOCKED_SCHOOL,
                                null,
                                "RENT",
                                "100.00",
                                "2026-11-05",
                                null,
                                null,
                                null))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseCommands.voidExpense(
                            lockedExpense, new VoidExpense(UUID.randomUUID(), "锁月作废", null))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");

    var lockedList =
        asActor(
            ADMIN,
            () ->
                expenseQueries.expenses(
                    LOCKED_SCHOOL, "2026-11-01", "2026-11-30", "", "", null, 0, 10));
    assertThat(lockedList.total()).isEqualTo(1);
    assertThat(lockedList.rows().get(0).id()).isEqualTo(lockedExpense);
    var lockedSummary =
        asActor(
            ADMIN,
            () -> expenseQueries.summary(LOCKED_SCHOOL, "2026-11-01", "2026-11-30", "CATEGORY"));
    assertThat(lockedSummary.total()).isEqualTo("999.00");
  }

  @Test
  @Order(7)
  void exportPublishesBomHeaderTotalAndGuardsFormulas() {
    var csv =
        asActor(
            ADMIN,
            () -> expenseQueries.exportCsv(SCHOOL, "2026-10-01", "2026-10-31", "", "", null));
    assertThat(csv).startsWith("\ufeff");
    assertThat(csv).contains("发生日期,学校,校区,类别,金额,供应商,凭证号,摘要,状态,作废原因");
    assertThat(csv).contains("'=cmd");
    assertThat(csv).contains("合计,,,,,1566.50,,,,");
    assertThat(csv).contains("房租");
    // 不带状态过滤时导出全部状态：作废单必须以 VOID + 作废原因留痕，而不是从报表里消失。
    assertThat(csv).contains("VOID,重复报销");

    var onlyVoided =
        asActor(
            ADMIN,
            () -> expenseQueries.exportCsv(SCHOOL, "2026-10-01", "2026-10-31", "VOID", "", null));
    assertThat(onlyVoided).contains("重复报销");
    assertThat(onlyVoided).contains("合计,,,,,0.00,,,,");

    var audited = asActor(ADMIN, () -> auditCount("EXPENSE_EXPORTED", SCHOOL));
    assertThat(audited).isGreaterThanOrEqualTo(2);
  }

  @Test
  @Order(8)
  void exportOverLimitIsRejected() throws Exception {
    var requestPrefix = "bulk-" + UUID.randomUUID().toString().substring(0, 8) + "-";
    EngineeringTest.update(
        "insert into finance.expense(tenant_id,school_id,category,amount,occurred_on,status,created_by,"
            + "request_id,fingerprint) select ?::uuid,?::uuid,'OTHER',1.00,'2026-08-15','RECORDED',?::uuid,"
            + "?||g,repeat('b',64) from generate_series(1,5001) g",
        TENANT,
        SCHOOL,
        ADMIN,
        requestPrefix);

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        expenseQueries.exportCsv(SCHOOL, "2026-08-01", "2026-08-31", "", "", null)))
        .isInstanceOf(ExportLimitExceeded.class);
    var page =
        asActor(
            ADMIN,
            () ->
                expenseQueries.expenses(SCHOOL, "2026-08-01", "2026-08-31", "", "", null, 0, 100));
    assertThat(page.total()).isEqualTo(5001);
    assertThat(page.rows()).hasSize(100);
    var seen = new java.util.HashSet<UUID>();
    page.rows().forEach(row -> assertThat(seen.add(row.id())).isTrue());
    long started = System.nanoTime();
    for (int index = 1; index <= 50; index++) {
      int offsetPage = index;
      var next =
          asActor(
              ADMIN,
              () ->
                  expenseQueries.expenses(
                      SCHOOL, "2026-08-01", "2026-08-31", "", "", null, offsetPage, 100));
      assertThat(next.total()).isEqualTo(5001);
      assertThat(next.rows()).hasSize(index == 50 ? 1 : 100);
      next.rows().forEach(row -> assertThat(seen.add(row.id())).isTrue());
    }
    assertThat(seen).hasSize(5001);
    System.out.printf(
        "Expense pagination 50 pages: %d ms%n", (System.nanoTime() - started) / 1000000);
  }

  private void assertInvalidRecord(String amount, String message) {
    assertThatThrownBy(
            () ->
                asActor(ADMIN, () -> expenseCommands.record(command("RENT", amount, "2026-10-01"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(message);
  }

  private static RecordExpense command(String category, String amount, String occurredOn) {
    return new RecordExpense(
        UUID.randomUUID(), SCHOOL, EAST, category, amount, occurredOn, null, null, null);
  }

  private <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  private long auditCount(String action, UUID schoolId) {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.funds_event where tenant_id=?::uuid and school_id=?::uuid"
                    + " and action=?")) {
      s.setString(1, TENANT.toString());
      s.setString(2, schoolId.toString());
      s.setString(3, action);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    } catch (Exception error) {
      throw new RuntimeException(error);
    }
  }

  private static String loginName(String base) {
    return base + "-" + TENANT.toString().substring(0, 8);
  }

  private static void grant(UUID account, UUID schoolId, String... actions) throws Exception {
    for (var action : actions)
      EngineeringTest.update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          account,
          TENANT,
          schoolId,
          action);
  }

  private static UUID insertExpense(
      UUID schoolId,
      UUID campusId,
      String category,
      String amount,
      String occurredOn,
      String memo,
      String requestIdSuffix)
      throws Exception {
    var id = UUID.randomUUID();
    EngineeringTest.update(
        "insert into finance.expense(id,tenant_id,school_id,campus_id,category,amount,occurred_on,"
            + "memo,status,created_by,request_id,fingerprint) values"
            + " (?,?,?,?,?,?::numeric,?::date,?,'RECORDED',?,?,repeat('c',64))",
        id,
        TENANT,
        schoolId,
        campusId,
        category,
        amount,
        LocalDate.parse(occurredOn),
        memo,
        ADMIN,
        "seed-" + requestIdSuffix + "-" + TENANT.toString().substring(0, 8));
    return id;
  }
}
