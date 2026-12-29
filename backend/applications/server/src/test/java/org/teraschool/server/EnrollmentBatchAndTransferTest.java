package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.*;
import org.teraschool.funds.api.FundsQueries;
import org.teraschool.teaching.api.*;
import org.teraschool.teaching.api.TransferPlan;

/**
 * 按班独立报名（D04-01）与跨课程转班差价（D13-01）：逐班一条报名、逐班收费，转班按差价补收/退差。
 *
 * <p>这里的班级与报名用直连 SQL 构造，绕开审核与排课，只验证本批新增的“按班生成独立报名 + 逐班收款”和 “转班差额落台账”两条主路径及其拒绝路径。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EnrollmentBatchAndTransferTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      OTHER_CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      OTHER_PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OTHER_PRICE = UUID.randomUUID(),
      CLERK = UUID.randomUUID(),
      READER = UUID.randomUUID();

  @Autowired EnrollmentCommands enrollments;
  @Autowired ClassEnrollmentBatches batches;
  @Autowired ClassBatchCollections collections;
  @Autowired TeachingCommands teaching;
  @Autowired FundsQueries funds;
  @Autowired org.teraschool.platform.api.TenantTransactions tx;
  @Autowired org.jooq.DSLContext sql;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "按班报名机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','按班报名学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    for (var entry :
        List.of(new Object[] {CURRICULUM, "按班课程"}, new Object[] {OTHER_CURRICULUM, "差价课程"}))
      update(
          "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
          entry[0],
          TENANT,
          SCHOOL,
          entry[1]);
    for (var entry :
        List.of(
            new Object[] {PRODUCT, CURRICULUM, "按班产品"},
            new Object[] {OTHER_PRODUCT, OTHER_CURRICULUM, "差价产品"}))
      update(
          "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
              + " values (?,?,?,?,?,1)",
          entry[0],
          TENANT,
          SCHOOL,
          entry[1],
          entry[2]);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1500.00,12.00,0,1,'2026-01-01')",
        OTHER_PRICE,
        TENANT,
        OTHER_PRODUCT);
    // 跨课转班即使差价低于阈值也须审批。
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below,active)"
            + " values (?,?,'ENROLLMENT_TRANSFER',1000.00,true)",
        TENANT,
        SCHOOL);
    for (var entry :
        List.of(new Object[] {CLERK, "batch-clerk"}, new Object[] {READER, "batch-reader"}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[1],
          "{noop}not-used");
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "FUNDS_READ",
          "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          CLERK,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'ENROLLMENT_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'RECEIPT_REVIEW','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
  }

  <T> T asActor(UUID account, Supplier<T> work) {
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

  UUID freshStudent() throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        id,
        TENANT,
        "BT" + id.toString().replace("-", "").substring(0, 6),
        "按班学员" + id.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    return id;
  }

  UUID newClass(UUID curriculumId, String name) throws Exception {
    var created =
        asActor(
            CLERK,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, curriculumId, name, "NORMAL", false, 20)));
    update("update teaching.class set status='ACTIVE' where id=?", created.id());
    return created.id();
  }

  /** 已审核报名：直接落库，避免测试反复走审核与审批链。 */
  UUID activeEnrollment() throws Exception {
    var id = UUID.randomUUID();
    var student = freshStudent();
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + " price_version_id,curriculum_name,product_name,price,hours,service_fee,settlement_mode,status)"
            + " values (?,?,?,?,?,?,'按班课程','按班产品',1000.00,10.00,0,1,'ACTIVE')",
        id,
        TENANT,
        SCHOOL,
        student,
        PRODUCT,
        PRICE);
    update(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount)"
            + " values (?,?,'ORIGINAL',1000.00)",
        TENANT,
        id);
    update(
        "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount)"
            + " values (?,?,?,10.00,1000.00)",
        TENANT,
        id,
        CURRICULUM);
    return id;
  }

  @Test
  void classBatchCreatesOneEnrollmentPerClassAndCollectsPerClass() throws Exception {
    var student = freshStudent();
    var first = newClass(CURRICULUM, "按班一班");
    var second = newClass(CURRICULUM, "按班二班");
    var requestId = UUID.randomUUID();
    var batch =
        asActor(
            CLERK,
            () ->
                batches.create(
                    new ClassEnrollmentBatches.CreateClassBatch(
                        requestId,
                        student,
                        null,
                        null,
                        "2026-03-01",
                        List.of(
                            new ClassEnrollmentBatches.ClassBatchItem(first, PRICE, List.of()),
                            new ClassEnrollmentBatches.ClassBatchItem(second, PRICE, List.of())))));
    assertThat(batch.items()).hasSize(2);
    assertThat(batch.items()).extracting("classId").containsExactly(first, second);
    assertThat(batch.items()).extracting("amount").containsOnly("1000.00");
    assertThat(batch.items()).extracting("enrollmentId").doesNotHaveDuplicates();
    assertThat(batch.items()).extracting("status").containsOnly("PENDING_AUDIT");
    assertThat(batch.studentName()).isNotBlank();
    // 幂等重放：同一请求号返回同一批次，不再多生成报名。
    var replay =
        asActor(
            CLERK,
            () ->
                batches.create(
                    new ClassEnrollmentBatches.CreateClassBatch(
                        requestId,
                        student,
                        null,
                        null,
                        "2026-03-01",
                        List.of(
                            new ClassEnrollmentBatches.ClassBatchItem(first, PRICE, List.of()),
                            new ClassEnrollmentBatches.ClassBatchItem(second, PRICE, List.of())))));
    assertThat(replay.id()).isEqualTo(batch.id());
    assertThat(count("select count(*) from enrollment.enrollment where student_id=?", student))
        .isEqualTo(2);
    var listed = asActor(CLERK, () -> batches.list(SCHOOL, "2026-01-01", "2026-12-31", 0, 10));
    assertThat(listed.items()).as("批次列表=%s", listed.items()).extracting("id").contains(batch.id());
    // 同班重复选择、数量不足与课程不匹配都要拒绝。
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        batches.create(
                            new ClassEnrollmentBatches.CreateClassBatch(
                                UUID.randomUUID(),
                                student,
                                null,
                                null,
                                "2026-03-01",
                                List.of(
                                    new ClassEnrollmentBatches.ClassBatchItem(
                                        first, PRICE, List.of()),
                                    new ClassEnrollmentBatches.ClassBatchItem(
                                        first, PRICE, List.of()))))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("CLASS_BATCH_DUPLICATE_CLASS");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        batches.create(
                            new ClassEnrollmentBatches.CreateClassBatch(
                                UUID.randomUUID(),
                                student,
                                null,
                                null,
                                "2026-03-01",
                                List.of(
                                    new ClassEnrollmentBatches.ClassBatchItem(
                                        first, PRICE, List.of()))))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("CLASS_BATCH_SIZE_INVALID");
    var otherClass = newClass(OTHER_CURRICULUM, "差价一班");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        batches.create(
                            new ClassEnrollmentBatches.CreateClassBatch(
                                UUID.randomUUID(),
                                student,
                                null,
                                null,
                                "2026-03-01",
                                List.of(
                                    new ClassEnrollmentBatches.ClassBatchItem(
                                        first, PRICE, List.of()),
                                    new ClassEnrollmentBatches.ClassBatchItem(
                                        otherClass, PRICE, List.of()))))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("CLASS_BATCH_CURRICULUM_MISMATCH");
    // 未审核报名先挂收款单、不分配；审核通过后同一请求号幂等分配。
    var openEnrollment = batch.items().get(0).enrollmentId();
    var accepted = batch.items().get(1).enrollmentId();
    update("update enrollment.enrollment set status='ACTIVE' where id=?", accepted);
    var validLine =
        new ClassBatchCollections.CollectItem(
            accepted, "10", "CASH", "2026-03-01", null, null, null, null);
    var unrelated =
        new ClassBatchCollections.CollectItem(
            UUID.randomUUID(), "10", "CASH", "2026-03-01", null, null, null, null);
    for (var invalid : List.of(List.of(unrelated), List.of(validLine, validLine))) {
      assertThatThrownBy(
              () ->
                  asActor(
                      CLERK,
                      () ->
                          collections.collect(
                              batch.id(),
                              new ClassBatchCollections.CollectClassBatch(
                                  UUID.randomUUID(), invalid))))
          .isInstanceOf(EnrollmentConflict.class)
          .hasMessageContaining("CLASS_BATCH_ITEM_MISMATCH");
    }
    assertThat(asActor(CLERK, () -> funds.allocations(accepted))).isEmpty();
    var collectRequest = UUID.randomUUID();
    var collected =
        asActor(
            CLERK,
            () ->
                collections.collect(
                    batch.id(),
                    new ClassBatchCollections.CollectClassBatch(
                        collectRequest,
                        List.of(
                            new ClassBatchCollections.CollectItem(
                                openEnrollment,
                                "300",
                                "CASH",
                                "2026-03-01",
                                null,
                                null,
                                null,
                                null),
                            new ClassBatchCollections.CollectItem(
                                accepted, "400", "CASH", "2026-03-01", null, null, null, null)))));
    assertThat(collected.stream().map(ClassBatchCollections.CollectResult::status).toList())
        .containsExactly("RECEIPT_ONLY", "COLLECTED");
    assertThat(asActor(CLERK, () -> funds.allocations(openEnrollment))).isEmpty();
    assertThat(asActor(CLERK, () -> funds.allocations(accepted))).hasSize(1);
    assertThat(asActor(CLERK, () -> funds.allocations(accepted)).getFirst().amount())
        .isEqualTo("400.00");
    var repaid =
        asActor(
            CLERK,
            () ->
                collections.collect(
                    batch.id(),
                    new ClassBatchCollections.CollectClassBatch(
                        collectRequest,
                        List.of(
                            new ClassBatchCollections.CollectItem(
                                accepted, "400", "CASH", "2026-03-01", null, null, null, null)))));
    assertThat(repaid.getFirst().receiptId()).isEqualTo(collected.get(1).receiptId());
    assertThat(asActor(CLERK, () -> funds.allocations(accepted))).hasSize(1);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        collections.collect(
                            batch.id(),
                            new ClassBatchCollections.CollectClassBatch(
                                UUID.randomUUID(),
                                List.of(
                                    new ClassBatchCollections.CollectItem(
                                        accepted,
                                        "10",
                                        "CASH",
                                        "2026-03-01",
                                        null,
                                        null,
                                        null,
                                        null))))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void transferAcrossCurriculumRecordsDifferenceAndSameCurriculumStaysFree() throws Exception {
    var enrollment = activeEnrollment();
    var fromClass = newClass(CURRICULUM, "转班原班");
    var sameCurriculum = newClass(CURRICULUM, "转班同课程班");
    var otherCurriculum = newClass(OTHER_CURRICULUM, "转班跨课程班");
    asActor(CLERK, () -> teaching.addMember(fromClass, new AddClassMember(enrollment)));
    // 跨课程必须给出目标价格版本，否则无法计算差价。
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        teaching.transferMember(
                            enrollment,
                            new TransferClassMember(
                                UUID.randomUUID(),
                                fromClass,
                                otherCurriculum,
                                null,
                                null,
                                "跨课程转班"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessageContaining("TRANSFER_PRICE_VERSION_REQUIRED");
    // 目标价格版本的课程必须与目标班一致。
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        teaching.transferMember(
                            enrollment,
                            new TransferClassMember(
                                UUID.randomUUID(),
                                fromClass,
                                otherCurriculum,
                                PRICE,
                                null,
                                "跨课程转班"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessageContaining("TRANSFER_PRICE_VERSION_MISMATCH");
    var approval = UUID.randomUUID();
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        teaching.transferMember(
                            enrollment,
                            new TransferClassMember(
                                UUID.randomUUID(),
                                fromClass,
                                otherCurriculum,
                                OTHER_PRICE,
                                null,
                                "跨课程转班"))))
        .hasMessageContaining("APPROVAL_REQUIRED");
    update(
        "insert into enrollment.discount(tenant_id,enrollment_id,amount,reason,created_by,version_no,previous_total,new_total,action) values (?,?,100,'成交优惠',?,1,0,100,'PROMOTION')",
        TENANT,
        enrollment,
        CLERK);
    update(
        "insert into teaching.consumption(tenant_id,enrollment_id,lesson_id,hours,amount,settlement_mode,price_snapshot,hours_snapshot,source,opening_occurred_on) values (?,?,null,2,180,1,1000,10,'OPENING',CURRENT_DATE)",
        TENANT,
        enrollment);
    update(
        "insert into enrollment.hours_cancellation(tenant_id,enrollment_id,hours,amount,reason) values (?,?,1,90,'已退')",
        TENANT,
        enrollment);
    update(
        "insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,reason,status,requested_by,decided_by,decided_at) values (?,?,?,'ENROLLMENT_TRANSFER',?,870,'跨课程转班','APPROVED',?,?,CURRENT_TIMESTAMP)",
        approval,
        TENANT,
        SCHOOL,
        enrollment,
        CLERK,
        READER);
    // 差额 870 元，按补收方向落差额台账，转班单保存金额与审批金额。
    var receiving = UUID.randomUUID();
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,curriculum_name,product_name,price,hours,service_fee,settlement_mode,status) select ?,tenant_id,school_id,student_id,?,?,'差价课程','差价产品',1500,12,0,1,'ACTIVE' from enrollment.enrollment where id=?",
        receiving,
        OTHER_PRODUCT,
        OTHER_PRICE,
        enrollment);
    update(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount) values (?,?,'ORIGINAL',1500)",
        TENANT,
        receiving);
    update(
        "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount) values (?,?,?,12,1500)",
        TENANT,
        receiving,
        OTHER_CURRICULUM);
    var command =
        new TransferClassMember(
            UUID.randomUUID(), fromClass, otherCurriculum, OTHER_PRICE, approval, "跨课程转班");
    var plan =
        new TransferPlan(
            command, receiving, null, java.time.LocalDate.now(), "PACKAGE", null, false, "");
    var staged = asActor(CLERK, () -> teaching.planTransfer(enrollment, plan));
    assertThat(staged.state()).isEqualTo("REVIEW");
    assertThat(staged.paidCredit()).isZero();
    assertThat(staged.credit()).isEqualByComparingTo("630");
    var execute = new TransferPlan.TransferDecision("EXECUTE", null);
    assertThatThrownBy(() -> asActor(CLERK, () -> teaching.decideTransfer(staged.id(), execute)))
        .hasMessageContaining("TRANSFER_REVIEW_REQUIRED");
    asActor(
        READER,
        () ->
            teaching.decideTransfer(
                staged.id(), new TransferPlan.TransferDecision("APPROVE", null)));
    var posted = asActor(CLERK, () -> teaching.decideTransfer(staged.id(), execute));
    assertThat(asActor(CLERK, () -> teaching.decideTransfer(staged.id(), execute)))
        .isEqualTo(posted);
    assertThat(
            count(
                "select count(*) from enrollment.hours_cancellation where enrollment_id=? and transfer_out",
                enrollment))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from enrollment.charge where enrollment_id=? and amount=-630",
                receiving))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from teaching.enrollment_class where enrollment_id=? and active",
                receiving))
        .isEqualTo(1);
    var transfer =
        fetch(
            "select id,from_class_id,to_class_id,to_price_version_id,fee_delta,"
                + " settlement_direction,approval_amount,difference_id"
                + " from teaching.class_transfer where enrollment_id=? order by created_at desc",
            enrollment);
    assertThat(transfer.get("fee_delta", java.math.BigDecimal.class))
        .isEqualByComparingTo("870.00");
    assertThat(transfer.get("settlement_direction", String.class)).isEqualTo("CHARGE");
    assertThat(transfer.get("approval_amount", java.math.BigDecimal.class))
        .isEqualByComparingTo("870.00");
    assertThat(transfer.get("difference_id", UUID.class)).isNotNull();
    var difference =
        fetch(
            "select source_type,amount_delta,hours_delta,status,reason from"
                + " finance.difference_ledger where source_id=?",
            transfer.get("id", UUID.class));
    assertThat(difference.get("source_type", String.class)).isEqualTo("CLASS_TRANSFER");
    assertThat(difference.get("amount_delta", java.math.BigDecimal.class))
        .isEqualByComparingTo("870.00");
    assertThat(difference.get("hours_delta", java.math.BigDecimal.class))
        .isEqualByComparingTo("5.00");
    assertThat(difference.get("status", String.class)).isEqualTo("PENDING");
    assertThat(difference.get("reason", String.class)).contains("转班差价");
    // 同校同课程且不换价格版本：0 元路径保持，不产生差额台账。
    var second = activeEnrollment();
    var secondFrom = newClass(CURRICULUM, "免差价原班");
    asActor(CLERK, () -> teaching.addMember(secondFrom, new AddClassMember(second)));
    asActor(
        CLERK,
        () ->
            teaching.transferMember(
                second,
                new TransferClassMember(
                    UUID.randomUUID(), secondFrom, sameCurriculum, null, null, "同课程转班")));
    var freeTransfer =
        fetch(
            "select id,fee_delta,settlement_direction,difference_id from teaching.class_transfer"
                + " where enrollment_id=? order by created_at desc",
            second);
    assertThat(freeTransfer.get("fee_delta", java.math.BigDecimal.class))
        .isEqualByComparingTo("0.00");
    assertThat(freeTransfer.get("settlement_direction", String.class)).isEqualTo("NONE");
    assertThat(freeTransfer.get("difference_id", UUID.class)).isNull();
    assertThat(
            count(
                "select count(*) from finance.difference_ledger where source_id=?",
                freeTransfer.get("id", UUID.class)))
        .isZero();
  }

  @Test
  void futureMoveKeepsSourceUntilDue() throws Exception {
    var id = activeEnrollment();
    var from = newClass(CURRICULUM, "预约原班");
    var to = newClass(CURRICULUM, "预约目标班");
    asActor(CLERK, () -> teaching.addMember(from, new AddClassMember(id)));
    var c = new TransferClassMember(UUID.randomUUID(), from, to, null, null, "预约");
    var plan =
        new TransferPlan(
            c, null, null, java.time.LocalDate.now().plusDays(2), "MOVE", null, false, "");
    var staged = asActor(CLERK, () -> teaching.planTransfer(id, plan));
    assertThat(staged.state()).isEqualTo("READY");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        teaching.decideTransfer(
                            staged.id(), new TransferPlan.TransferDecision("EXECUTE", null))))
        .hasMessageContaining("TRANSFER_EFFECTIVE_DATE");
    assertThat(
            count(
                "select count(*) from teaching.enrollment_class where enrollment_id=? and class_id=? and active",
                id,
                from))
        .isOne();
    assertThat(
            asActor(
                    CLERK,
                    () ->
                        teaching.decideTransfer(
                            staged.id(), new TransferPlan.TransferDecision("CANCEL", null)))
                .state())
        .isEqualTo("REJECTED");
  }

  UUID transferApproval(UUID school, UUID enrollment, int amount) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,reason,status,requested_by,decided_by,decided_at) values (?,?,?,'ENROLLMENT_TRANSFER',?,?,'跨校审批','APPROVED',?,?,CURRENT_TIMESTAMP)",
        id,
        TENANT,
        school,
        enrollment,
        amount,
        CLERK,
        READER);
    return id;
  }

  @Test
  void crossSchoolPartialRequiresDebtExceptionAndManualSettlement() throws Exception {
    var school = UUID.randomUUID();
    var curriculum = UUID.randomUUID();
    var product = UUID.randomUUID();
    var price = UUID.randomUUID();
    var to = UUID.randomUUID();
    var receiving = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','转入校')",
        school,
        TENANT,
        school);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'转入课程')",
        curriculum,
        TENANT,
        school);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode) values (?,?,?,?,'转入产品',1)",
        product,
        TENANT,
        school,
        curriculum);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,service_fee,settlement_mode,effective_from) values (?,?,?,1,'PUBLISHED',500,5,0,1,'2026-01-01')",
        price,
        TENANT,
        product);
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below,active) values (?,?,'ENROLLMENT_TRANSFER',1000,true)",
        TENANT,
        school);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) select tenant_id,account_id,?,action,effect from identity.account_permission where tenant_id=? and school_id=?",
        school,
        TENANT,
        SCHOOL);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,status) values (?,?,?,?,'转入班','ACTIVE')",
        to,
        TENANT,
        school,
        curriculum);
    var id = activeEnrollment();
    var from = newClass(CURRICULUM, "跨校原班");
    asActor(CLERK, () -> teaching.addMember(from, new AddClassMember(id)));
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,curriculum_name,product_name,price,hours,service_fee,settlement_mode,status) select ?,tenant_id,?,student_id,?,?,'转入课程','转入产品',500,5,0,1,'ACTIVE' from enrollment.enrollment where id=?",
        receiving,
        school,
        product,
        price,
        id);
    update(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount) values (?,?,'ORIGINAL',500)",
        TENANT,
        receiving);
    update(
        "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount) values (?,?,?,5,500)",
        TENANT,
        receiving,
        curriculum);
    var c =
        new TransferClassMember(
            UUID.randomUUID(), from, to, price, transferApproval(SCHOOL, id, 0), "跨校部分转班");
    var incoming = transferApproval(school, receiving, 0);
    var date = java.time.LocalDate.now();
    var hours = new java.math.BigDecimal("5");
    var blocked = new TransferPlan(c, receiving, incoming, date, "HOURS", hours, true, "已核合同及身份");
    assertThatThrownBy(() -> asActor(CLERK, () -> teaching.planTransfer(id, blocked)))
        .hasMessageContaining("TRANSFER_DEBT_OUTSTANDING");
    var approved =
        new TransferPlan(
            c,
            receiving,
            incoming,
            date,
            "HOURS",
            hours,
            true,
            "已核合同及身份",
            transferApproval(SCHOOL, id, 1000),
            "原校负责催收及收款，承担欠费",
            hours.multiply(java.math.BigDecimal.valueOf(100)));
    var v = asActor(CLERK, () -> teaching.planTransfer(id, approved));
    asActor(
        READER,
        () -> teaching.decideTransfer(v.id(), new TransferPlan.TransferDecision("APPROVE", null)));
    var result =
        asActor(
            CLERK,
            () ->
                teaching.decideTransfer(
                    v.id(), new TransferPlan.TransferDecision("EXECUTE", null)));
    assertThat(result.paidCredit()).isZero();
    assertThat(result.releasable()).isZero();
    assertThat(
            count(
                "select count(*) from teaching.enrollment_class where enrollment_id=? and active",
                id))
        .isOne();
    assertThat(
            count(
                "select count(*) from teaching.enrollment_class where enrollment_id=? and active",
                receiving))
        .isOne();
    assertThat(count("select count(*) from funds.allocation where enrollment_id=?", receiving))
        .isZero();
    assertThat(
            asActor(
                    READER,
                    () ->
                        teaching.decideTransfer(
                            v.id(), new TransferPlan.TransferDecision("SETTLE", "内部对账001")))
                .state())
        .isEqualTo("SETTLED");
  }

  @Test
  void valueConversionRechecksAfterReview() throws Exception {
    var enrollment = activeEnrollment();
    var from = newClass(CURRICULUM, "保金额原班");
    var to = newClass(OTHER_CURRICULUM, "保金额目标");
    asActor(CLERK, () -> teaching.addMember(from, new AddClassMember(enrollment)));
    var receiving = UUID.randomUUID();
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,curriculum_name,product_name,price,hours,service_fee,settlement_mode,status) select ?,tenant_id,school_id,student_id,?,?,'差价课程','差价产品',1000,8,0,1,'ACTIVE' from enrollment.enrollment where id=?",
        receiving,
        OTHER_PRODUCT,
        OTHER_PRICE,
        enrollment);
    update(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount) values (?,?,'ORIGINAL',1000)",
        TENANT,
        receiving);
    update(
        "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount) values (?,?,?,8,1000)",
        TENANT,
        receiving,
        OTHER_CURRICULUM);

    var approval = transferApproval(SCHOOL, enrollment, 0);
    var c = new TransferClassMember(UUID.randomUUID(), from, to, OTHER_PRICE, approval, "保金额");
    var plan =
        new TransferPlan(c, receiving, null, java.time.LocalDate.now(), "VALUE", null, false, "");
    var staged = asActor(CLERK, () -> teaching.planTransfer(enrollment, plan));
    assertThat(staged.inHours()).isEqualByComparingTo("8.00");
    assertThat(staged.delta()).isZero();
    asActor(
        READER,
        () ->
            teaching.decideTransfer(
                staged.id(), new TransferPlan.TransferDecision("APPROVE", null)));
    update("update teaching.class set version=version+1 where id=?", to);
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        teaching.decideTransfer(
                            staged.id(), new TransferPlan.TransferDecision("EXECUTE", null))))
        .hasMessageContaining("TRANSFER_PLAN_CHANGED");
    assertThat(
            count("select count(*) from approval.request where id=? and used_at is null", approval))
        .isOne();
    assertThat(
            count(
                "select count(*) from teaching.enrollment_class where enrollment_id=? and active",
                enrollment))
        .isOne();
  }

  long count(String sqlText, Object... args) {
    return fetch(sqlText, args).get(0, Long.class);
  }

  org.jooq.Record fetch(String sqlText, Object... args) {
    var row = tx.execute(TENANT, () -> sql.fetchOne(sqlText, args));
    assertThat(row).as("SQL 应有结果: %s", sqlText).isNotNull();
    return row;
  }
}
