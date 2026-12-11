package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.*;
import org.teraschool.teaching.api.CreateLesson;
import org.teraschool.teaching.api.TeachingCommands;
import tools.jackson.databind.json.JsonMapper;

/**
 * 第二批 2A 的真实 PostgreSQL 集成：学校档案、城市大区、校区负责人和停恢复阻断。
 *
 * <p>每个用例建自己的租户/学校，避免依赖执行顺序；预置数据只用于隔离测试库，不进入产品初始化。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrganizationLifecycleTest {
  static final String PASSWORD = "lifecycle-" + UUID.randomUUID();

  @LocalServerPort int port;
  @Autowired SchoolManagement schools;
  @Autowired Geography geography;
  @Autowired CampusLifecycle campuses;
  @Autowired OrganizationQueries queries;
  @Autowired org.jooq.DSLContext sql;
  @Autowired OrganizationCommands organizationCommands;
  @Autowired TeachingCommands teaching;
  @Autowired org.teraschool.platform.api.TenantTransactions tx;
  @Autowired org.teraschool.organization.internal.SchoolWriteGuard schoolGuard;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  UUID tenant;
  UUID school;
  UUID otherSchool;
  UUID campusA;
  UUID campusB;
  UUID campusC;
  UUID user;

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    school = UUID.randomUUID();
    otherSchool = UUID.randomUUID();
    campusA = UUID.randomUUID();
    campusB = UUID.randomUUID();
    campusC = UUID.randomUUID();
    user = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?, '生命周期测试机构')", tenant);
    for (var id : List.of(school, otherSchool))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','同名学校')",
          id,
          tenant,
          id);
    for (var id : List.of(campusA, campusB, campusC))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','校区')",
          id,
          tenant,
          school);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin) values (?,?,?,?,true)",
        user,
        tenant,
        "lifecycle-" + user,
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(PASSWORD));
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                EngineeringTest.principal(user), null, List.of()));
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void schoolProfileAndCityMappingKeepMissingValuesAndSameNameDistinctByCode() throws Exception {
    city("310000", "上海", "华东", true);
    city("320000", "南京", "华东", false);
    var first =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                0L, "同名学校", true, "SCH-A", "甲简称", "同名学校全称", "上海", "310000", "甲校长", "TRUE",
                "OLD-A"));
    assertThat(first.code()).isEqualTo("SCH-A");
    assertThat(first.shortName()).isEqualTo("甲简称");
    assertThat(first.fullName()).isEqualTo("同名学校全称");
    assertThat(first.cityMaintained()).isTrue();
    assertThat(first.largeZoneName()).isEqualTo("华东");
    assertThat(first.k12()).isTrue();
    assertThat(first.legacyCodeB()).isEqualTo("OLD-A");

    var second =
        schools.updateSchool(
            otherSchool,
            new SchoolManagement.UpdateSchool(
                0L, "同名学校", true, "SCH-B", null, null, "旧城原值", null, null, "UNKNOWN", null));
    assertThat(second.code()).isEqualTo("SCH-B");
    assertThat(second.city()).isEqualTo("旧城原值");
    assertThat(second.cityMaintained()).isFalse();
    assertThat(second.largeZoneName()).isNull();
    assertThat(second.k12()).isNull();
    assertThat(second.schoolmaster()).isNull();

    var byName = queries.directory("同名学校", null, "SCHOOL", null, 0, 20);
    assertThat(byName.items())
        .extracting(OrganizationQueries.DirectoryHit::code)
        .containsExactlyInAnyOrder("SCH-A", "SCH-B");
    var byCode = queries.directory("SCH-B", null, "SCHOOL", null, 0, 20);
    assertThat(byCode.items())
        .extracting(OrganizationQueries.DirectoryHit::id)
        .containsExactly(otherSchool);

    assertThatThrownBy(
            () ->
                schools.updateSchool(
                    otherSchool,
                    new SchoolManagement.UpdateSchool(
                        1L, "同名学校", true, "SCH-A", null, null, null, null, null, null, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SCHOOL_CODE_EXISTS");
    assertThatThrownBy(
            () ->
                schools.updateSchool(
                    otherSchool,
                    new SchoolManagement.UpdateSchool(
                        1L, "同名学校", true, null, null, null, "南京", "320000", null, null, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SCHOOL_CITY_INACTIVE");
  }

  @Test
  void schoolCitySwitchUsesNewDictionaryNameAndUnknownK12ClearsOnlyWhenSubmitted()
      throws Exception {
    city("310000", "上海", "华东", true);
    city("320000", "南京", "华东", true);
    var first =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                0L, "同名学校", true, "SCH-CITY", null, null, "上海", "310000", null, "TRUE", null));
    assertThat(first.city()).isEqualTo("上海");
    assertThat(first.k12()).isTrue();

    // UI 换城市只提交新 cityCode，不提交旧 city 文本；K12 显式 UNKNOWN 必须清回未维护。
    var switched =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                first.version(),
                "同名学校",
                true,
                "SCH-CITY",
                null,
                null,
                null,
                "320000",
                null,
                "UNKNOWN",
                null));
    assertThat(switched.city()).isEqualTo("南京");
    assertThat(switched.cityCode()).isEqualTo("320000");
    assertThat(switched.cityMaintained()).isTrue();
    assertThat(switched.largeZoneName()).isEqualTo("华东");
    assertThat(switched.k12()).isNull();

    var marked =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                switched.version(),
                "同名学校",
                true,
                "SCH-CITY",
                null,
                null,
                null,
                null,
                null,
                "TRUE",
                null));
    assertThat(marked.k12()).isTrue();
    // 不提交 K12 时保留旧值，不能把缺失当成 UNKNOWN 或 false。
    var omitted =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                marked.version(),
                "同名学校",
                true,
                "SCH-CITY",
                null,
                null,
                null,
                null,
                null,
                null,
                null));
    assertThat(omitted.k12()).isTrue();
    assertThat(omitted.city()).isEqualTo("南京");
  }

  @Test
  void deactivatedSchoolHistoryStaysVisibleAndCityCanBeDeactivatedWithoutLosingDisplay()
      throws Exception {
    city("330000", "杭州", "华东", true);
    schools.updateSchool(
        school,
        new SchoolManagement.UpdateSchool(
            0L, "同名学校", true, "SCH-C", null, null, "杭州", "330000", null, null, null));
    var city = geography.city("330000");
    geography.updateCity(
        new Geography.UpdateCity(
            city.version(), "330000", "杭州", null, null, "310000", "华东", false));
    var view = schools.getSchool(school);
    assertThat(view.cityName()).isEqualTo("杭州");
    assertThat(view.cityActive()).isFalse();
    assertThat(view.cityMaintained()).isTrue();
    assertThat(view.largeZoneName()).isEqualTo("华东");
  }

  @Test
  void schoolStatusChecksRefundsAndOpenLessonsThenKeepsCampusAndAccountState() throws Exception {
    var classId = UUID.randomUUID();
    var lessonId = UUID.randomUUID();
    var enrollmentId = UUID.randomUUID();
    var reservationId = UUID.randomUUID();
    var refundId = UUID.randomUUID();
    var approvalId = UUID.randomUUID();
    var curriculumId = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?, '测试课程')",
        curriculumId,
        tenant,
        school);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,campus_id) values (?,?,?,?, '测试班',?)",
        classId,
        tenant,
        school,
        curriculumId,
        campusA);
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,hours,status,curriculum_id)"
            + " values (?,?,?,?,?,?,1,'DRAFT',?)",
        lessonId,
        tenant,
        classId,
        LocalDate.now().plusDays(1),
        LocalTime.of(9, 0),
        LocalTime.of(10, 0),
        curriculumId);
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
            + "curriculum_name,product_name,price,hours,service_fee,settlement_mode,status,campus_id)"
            + " values (?,?,?,?,?,?, '测试课程','测试产品',100,10,0,1,'ACTIVE',?)",
        enrollmentId,
        tenant,
        school,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        campusA);
    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,refund_id) values (?,?,?,100,?)",
        reservationId,
        tenant,
        UUID.randomUUID(),
        enrollmentId);
    update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,reservation_id,amount,status)"
            + " values (?,?,?,?,?,?,100,'PREPARED')",
        refundId,
        tenant,
        school,
        UUID.randomUUID(),
        enrollmentId,
        reservationId);
    update(
        "insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,requested_by,status)"
            + " values (?,?,?,'CASH_REFUND',?,50,?,'PENDING')",
        approvalId,
        tenant,
        school,
        enrollmentId,
        user);
    update("update organization.unit set active=false where id=?", campusB);

    var blockers = schools.blockers(school).items();
    assertThat(blockers)
        .extracting(OrganizationStateCheck.Blocker::category)
        .contains("CASH_REFUND_PREPARED", "REFUND_APPROVAL_PENDING", "LESSON_OPEN");
    assertThat(blockers)
        .filteredOn(item -> "CASH_REFUND_PREPARED".equals(item.category()))
        .extracting(OrganizationStateCheck.Blocker::resourceId)
        .contains(refundId);
    assertThat(blockers)
        .filteredOn(item -> "LESSON_OPEN".equals(item.category()))
        .extracting(OrganizationStateCheck.Blocker::resourceId)
        .contains(lessonId);

    assertThatThrownBy(
            () -> schools.updateStatus(school, new SchoolManagement.UpdateSchoolStatus(0L, false)))
        .isInstanceOfSatisfying(
            OrganizationBlocked.class, error -> assertThat(error.blockers()).isNotEmpty());
    assertThat(schools.getSchool(school).active()).isTrue();

    update("update teaching.lesson set status='CLOSED' where id=?", lessonId);
    update("update funds.cash_refund set status='CANCELLED' where id=?", refundId);
    update("update approval.request set status='REJECTED' where id=?", approvalId);
    assertThat(schools.blockers(school).items()).isEmpty();

    var deactivated =
        schools.updateStatus(school, new SchoolManagement.UpdateSchoolStatus(0L, false));
    assertThat(deactivated.active()).isFalse();
    assertThat(active("organization.unit", campusA)).isTrue();
    assertThat(active("organization.unit", campusB)).isFalse();
    assertThat(active("identity.account", user)).isTrue();
    assertThatThrownBy(
            () ->
                schools.updateSchool(
                    school,
                    new SchoolManagement.UpdateSchool(
                        deactivated.version(),
                        "同名学校",
                        true,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("USE_SCHOOL_STATUS_ACTION");

    var reactivated =
        schools.updateStatus(
            school, new SchoolManagement.UpdateSchoolStatus(deactivated.version(), true));
    assertThat(reactivated.active()).isTrue();
    assertThat(active("organization.unit", campusB)).isFalse();
  }

  @Test
  void campusProfileLinksEmployeeAndPreservesOriginalNameAfterEmployeeStops() throws Exception {
    var employee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,active) values (?,?,?,'负责人甲',true)",
        employee,
        tenant,
        school);
    var updated =
        campuses.updateCampusStatus(campusA, new CampusLifecycle.UpdateCampusStatus(0L, true));
    assertThat(updated.active()).isTrue();
    var linked =
        organizationCommands.rename(
            campusA,
            new RenameOrganizationUnit(
                0L,
                "校区东",
                null,
                "地址",
                "200000",
                "1路",
                null,
                null,
                null,
                null,
                "C-A",
                "021-1234",
                employee,
                null));
    assertThat(linked.code()).isEqualTo("C-A");
    assertThat(linked.contactPhone()).isEqualTo("021-1234");
    assertThat(linked.managerEmployeeId()).isEqualTo(employee);
    assertThat(linked.managerName()).isEqualTo("负责人甲");
    assertThat(linked.managerEmployeeName()).isEqualTo("负责人甲");
    assertThatThrownBy(
            () ->
                organizationCommands.rename(
                    campusB,
                    new RenameOrganizationUnit(
                        0L, "校区西", null, null, null, null, null, null, null, null, "C-A", null,
                        null, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("CAMPUS_CODE_EXISTS");
    update("update organization.employee set active=false where id=?", employee);
    var afterStop =
        organizationCommands.rename(
            campusA,
            new RenameOrganizationUnit(
                linked.version(),
                "校区东",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null));
    assertThat(afterStop.managerEmployeeId()).isEqualTo(employee);
    assertThat(afterStop.managerName()).isEqualTo("负责人甲");
    assertThat(afterStop.managerEmployeeName()).isEqualTo("负责人甲");
    assertThatThrownBy(
            () ->
                organizationCommands.rename(
                    campusB,
                    new RenameOrganizationUnit(
                        0L, "校区西", null, null, null, null, null, null, null, null, null, null,
                        employee, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("CAMPUS_MANAGER_INACTIVE");
    var cleared =
        organizationCommands.rename(
            campusA,
            new RenameOrganizationUnit(
                afterStop.version(),
                "校区东",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                true));
    assertThat(cleared.managerEmployeeId()).isNull();
    assertThat(cleared.managerName()).isEqualTo("负责人甲");
  }

  @Test
  void campusBatchIsPerItemRetryableAndRejectsChangedScopeWithoutSideEffects() throws Exception {
    var classId = UUID.randomUUID();
    var curriculumId = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?, ?)",
        curriculumId,
        tenant,
        school,
        "批量基础课程-" + curriculumId);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,campus_id) values (?,?,?,?, '批量班',?)",
        classId,
        tenant,
        school,
        curriculumId,
        campusC);
    update(
        "insert into teaching.lesson(tenant_id,class_id,lesson_date,starts_at,ends_at,hours,status,curriculum_id)"
            + " values (?,?,?,?,?,1,'DRAFT',?)",
        tenant,
        classId,
        LocalDate.now().plusDays(1),
        LocalTime.of(9, 0),
        LocalTime.of(10, 0),
        curriculumId);
    var selected =
        new CampusLifecycle.BatchRequest(
            UUID.randomUUID(),
            "SELECTED",
            List.of(campusA, campusB, campusC),
            null,
            null,
            null,
            false,
            3L);
    var first = campuses.batchStatus(selected);
    assertThat(first.scopeCount()).isEqualTo(3);
    assertThat(first.succeeded()).isEqualTo(2);
    assertThat(first.failed()).isEqualTo(1);
    assertThat(first.items())
        .filteredOn(item -> item.campusId().equals(campusC))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.ok()).isFalse();
              assertThat(item.code()).isEqualTo("CAMPUS_HAS_BLOCKERS");
              assertThat(item.blockers()).isNotEmpty();
            });
    assertThat(auditCount("CAMPUS_DEACTIVATED")).isEqualTo(2);
    assertThatThrownBy(
            () ->
                teaching.createClass(
                    new org.teraschool.teaching.api.CreateClass(
                        UUID.randomUUID(),
                        school,
                        curriculumId,
                        "停用校区新班",
                        "NORMAL",
                        false,
                        null,
                        campusA)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var retry = campuses.batchStatus(selected);
    assertThat(retry.succeeded()).isEqualTo(2);
    assertThat(retry.failed()).isEqualTo(1);
    assertThat(auditCount("CAMPUS_DEACTIVATED")).isEqualTo(2);

    var mismatch =
        new CampusLifecycle.BatchRequest(
            UUID.randomUUID(),
            "FILTERED",
            List.of(campusA, campusB, campusC),
            school,
            null,
            true,
            false,
            3L);
    assertThatThrownBy(() -> campuses.batchStatus(mismatch))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SCOPE_CHANGED");
    assertThat(auditCount("CAMPUS_DEACTIVATED")).isEqualTo(2);

    var activate =
        campuses.batchStatus(
            new CampusLifecycle.BatchRequest(
                UUID.randomUUID(),
                "FILTERED",
                List.of(campusA, campusB),
                school,
                null,
                false,
                true,
                2L));
    assertThat(activate.succeeded()).isEqualTo(2);
    assertThat(active("organization.unit", campusA)).isTrue();
    assertThat(active("organization.unit", campusB)).isTrue();
  }

  @Test
  void batchReplayKeepsStoredSuccessesAndOnlyContinuesUnfinishedItems() throws Exception {
    var batchUser = createAccount("batch-user");
    grant(batchUser, school, "ORGANIZATION_READ");
    grant(batchUser, school, "ORGANIZATION_MAINTAIN");
    var lessonId = seedOpenLesson(campusC);
    var request =
        new CampusLifecycle.BatchRequest(
            UUID.randomUUID(),
            "SELECTED",
            List.of(campusA, campusB, campusC),
            null,
            null,
            null,
            false,
            3L);
    var first = asActor(batchUser, () -> campuses.batchStatus(request));
    assertThat(first.succeeded()).isEqualTo(2);
    var originalA =
        first.items().stream()
            .filter(item -> item.campusId().equals(campusA))
            .findFirst()
            .orElseThrow();
    assertThat(originalA.active()).isFalse();
    assertThat(active("organization.unit", campusA)).isFalse();
    assertThat(auditCount("CAMPUS_DEACTIVATED")).isEqualTo(2);

    // 成功后别人把校区恢复；同请求重放必须返回最初结果，不能再次停用。
    update("update organization.unit set active=true where id=?", campusA);
    var replay = asActor(batchUser, () -> campuses.batchStatus(request));
    assertThat(replay.succeeded()).isEqualTo(2);
    var replayA =
        replay.items().stream()
            .filter(item -> item.campusId().equals(campusA))
            .findFirst()
            .orElseThrow();
    assertThat(replayA.ok()).isTrue();
    assertThat(replayA.active()).isFalse();
    assertThat(replayA.version()).isEqualTo(originalA.version());
    assertThat(active("organization.unit", campusA)).isTrue();
    assertThat(auditCount("CAMPUS_DEACTIVATED")).isEqualTo(2);

    // 处理掉原失败项后重放，只续办它；已成功项保持历史结果。
    update(
        "update teaching.lesson set status='CLOSED',closed_at=current_timestamp where id=?",
        lessonId);
    var finished = asActor(batchUser, () -> campuses.batchStatus(request));
    assertThat(finished.succeeded()).isEqualTo(3);
    assertThat(active("organization.unit", campusC)).isFalse();
    assertThat(active("organization.unit", campusA)).isTrue();
    assertThat(auditCount("CAMPUS_DEACTIVATED")).isEqualTo(3);

    assertThatThrownBy(
            () ->
                asActor(
                    batchUser,
                    () ->
                        campuses.batchStatus(
                            new CampusLifecycle.BatchRequest(
                                request.requestId(),
                                "SELECTED",
                                request.campusIds(),
                                null,
                                null,
                                null,
                                true,
                                3L))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(auditCount("CAMPUS_DEACTIVATED")).isEqualTo(3);

    update(
        "delete from identity.account_permission where account_id=? and school_id=? and action='ORGANIZATION_MAINTAIN'",
        batchUser,
        school);
    try {
      assertThatThrownBy(() -> asActor(batchUser, () -> campuses.batchStatus(request)))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    } finally {
      grant(batchUser, school, "ORGANIZATION_MAINTAIN");
    }
    assertThat(auditCount("CAMPUS_DEACTIVATED")).isEqualTo(3);
  }

  @Test
  void filteredBatchRetryUsesOriginalScopeAfterFilterMembershipChanges() throws Exception {
    var firstCampus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,active) values (?,?,?,'CAMPUS','筛选新校区',false)",
        firstCampus,
        tenant,
        school);
    var request =
        new CampusLifecycle.BatchRequest(
            UUID.randomUUID(), "FILTERED", List.of(firstCampus), school, null, false, true, 1L);
    var first = campuses.batchStatus(request);
    assertThat(first.scopeCount()).isEqualTo(1);
    assertThat(first.succeeded()).isEqualTo(1);
    assertThat(active("organization.unit", firstCampus)).isTrue();

    // 同数量但不同成员：旧实现会按当前筛选改操作新校区。
    var sameCount = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,active) values (?,?,?,'CAMPUS','筛选后来校区',false)",
        sameCount,
        tenant,
        school);
    var replay = campuses.batchStatus(request);
    assertThat(replay.scopeCount()).isEqualTo(1);
    assertThat(replay.succeeded()).isEqualTo(1);
    assertThat(active("organization.unit", sameCount)).isFalse();

    // 数量也变化时，同请求仍沿用原范围，不报 SCOPE_CHANGED。
    var extra = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,active) values (?,?,?,'CAMPUS','筛选再加校区',false)",
        extra,
        tenant,
        school);
    var replayAgain = campuses.batchStatus(request);
    assertThat(replayAgain.scopeCount()).isEqualTo(1);
    assertThat(replayAgain.succeeded()).isEqualTo(1);
    assertThat(active("organization.unit", extra)).isFalse();

    assertThatThrownBy(
            () ->
                campuses.batchStatus(
                    new CampusLifecycle.BatchRequest(
                        request.requestId(),
                        "FILTERED",
                        List.of(firstCampus),
                        school,
                        null,
                        false,
                        true,
                        2L)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void filteredBatchMatchesCampusCodeCaseInsensitively() throws Exception {
    update("update organization.unit set name='城东校区',code='C-ALPHA' where id=?", campusA);
    update("update organization.unit set name='城西校区',code='C-BETA' where id=?", campusB);
    update("update organization.unit set name='城南校区',code='C-GAMMA' where id=?", campusC);
    var byCode =
        new CampusLifecycle.BatchRequest(
            UUID.randomUUID(), "FILTERED", List.of(campusA), school, "c-alpha", null, false, 1L);
    var first = campuses.batchStatus(byCode);
    assertThat(first.scopeCount()).isEqualTo(1);
    assertThat(first.succeeded()).isEqualTo(1);
    assertThat(active("organization.unit", campusA)).isFalse();
    assertThat(active("organization.unit", campusB)).isTrue();

    // 大写输入仍命中同一编码；前后端使用不区分大小写的字面子串。
    var uppercase =
        new CampusLifecycle.BatchRequest(
            UUID.randomUUID(), "FILTERED", List.of(campusB), school, "C-BETA", null, false, 1L);
    var second = campuses.batchStatus(uppercase);
    assertThat(second.succeeded()).isEqualTo(1);
    assertThat(active("organization.unit", campusB)).isFalse();
    assertThat(active("organization.unit", campusC)).isTrue();
  }

  @Test
  void filteredBatchRejectsSameCountDifferentMembers() throws Exception {
    update("update organization.unit set name='城东校区',code='C-ALPHA' where id=?", campusA);
    update("update organization.unit set name='城西校区',code='C-BETA' where id=?", campusB);
    // 筛选只命中 A，但确认框携带的是同数量的另一成员 B；不能因数量相等就操作 A。
    assertThatThrownBy(
            () ->
                campuses.batchStatus(
                    new CampusLifecycle.BatchRequest(
                        UUID.randomUUID(),
                        "FILTERED",
                        List.of(campusB),
                        school,
                        "C-ALPHA",
                        null,
                        false,
                        1L)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SCOPE_CHANGED");
    assertThat(active("organization.unit", campusA)).isTrue();
    assertThat(active("organization.unit", campusB)).isTrue();
    assertThat(auditCount("CAMPUS_DEACTIVATED")).isZero();
  }

  @Test
  void selectedBatchRejectsNullCampusIdBeforeFingerprint() throws Exception {
    assertThatThrownBy(
            () ->
                campuses.batchStatus(
                    new CampusLifecycle.BatchRequest(
                        UUID.randomUUID(),
                        "SELECTED",
                        Arrays.asList(campusA, null),
                        null,
                        null,
                        null,
                        false,
                        2L)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("校区不能为空");
    assertThat(active("organization.unit", campusA)).isTrue();
  }

  @Test
  void lateRetryRechecksCommittedLedgerUnderTenantLock() throws Exception {
    var lessonId = seedOpenLesson(campusA);
    var request =
        new CampusLifecycle.BatchRequest(
            UUID.randomUUID(), "SELECTED", List.of(campusA), null, null, null, false, 1L);
    var blocked = campuses.batchStatus(request);
    assertThat(blocked.succeeded()).isZero();
    assertThat(blocked.failed()).isEqualTo(1);
    update(
        "update teaching.lesson set status='CLOSED',closed_at=current_timestamp where id=?",
        lessonId);

    var lockHeld = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      var holder =
          pool.submit(
              () ->
                  tx.execute(
                      tenant,
                      () -> {
                        schoolGuard.lock(tenant);
                        lockHeld.countDown();
                        try {
                          release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(interrupted);
                        }
                        return null;
                      }));
      assertThat(lockHeld.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      // 迟到重试先读到“尚无成功项”的旧快照，随后在同一机构锁前排队。
      var retry = pool.submit(() -> asActor(() -> campuses.batchStatus(request)));
      awaitAdvisoryWaiter();
      // 模拟另一执行已提交该项、校区随后被独立恢复；历史成功记录仍必须优先于当前状态。
      update(
          "insert into organization.campus_batch_item"
              + "(tenant_id,actor_id,request_id,campus_id,version,active)"
              + " values (?,?,?,?,0,false)",
          tenant,
          user,
          request.requestId(),
          campusA);
      release.countDown();
      var result = retry.get(20, java.util.concurrent.TimeUnit.SECONDS);
      assertThat(holder.get(20, java.util.concurrent.TimeUnit.SECONDS)).isNull();
      assertThat(result.succeeded()).isEqualTo(1);
      assertThat(result.items())
          .singleElement()
          .satisfies(
              item -> {
                assertThat(item.ok()).isTrue();
                assertThat(item.version()).isZero();
                assertThat(item.active()).isFalse();
              });
      assertThat(active("organization.unit", campusA)).isTrue();
      assertThat(auditCount("CAMPUS_DEACTIVATED")).isZero();
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void organizationOnlyMaintainerCannotReadRefundAmountsInBlockers() throws Exception {
    var enrollmentId = seedEnrollment(campusA);
    seedPreparedRefund(enrollmentId, new java.math.BigDecimal("987654.32"));
    seedApproval(enrollmentId, "PENDING", null, new java.math.BigDecimal("876543.21"));
    var limited = createAccount("org-only");
    for (var schoolId : List.of(school, otherSchool)) {
      grant(limited, schoolId, "ORGANIZATION_READ");
      grant(limited, schoolId, "ORGANIZATION_MAINTAIN");
      grant(limited, schoolId, "AUTHORIZATION_MANAGE");
    }
    var items = asActor(limited, () -> schools.blockers(school).items());
    assertThat(items)
        .extracting(OrganizationStateCheck.Blocker::category)
        .contains("CASH_REFUND_PREPARED", "REFUND_APPROVAL_PENDING");
    assertThat(items)
        .allSatisfy(item -> assertThat(item.summary()).doesNotContain("987654.32", "876543.21"));

    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var mapper = JsonMapper.builder().build();
    var csrf = mapper.readTree(get(client, "/api/session/csrf").body()).path("token").asText();
    var login =
        post(
            client,
            "/api/session/login",
            "username=org-only-"
                + limited
                + "&password="
                + URLEncoder.encode(PASSWORD, java.nio.charset.StandardCharsets.UTF_8),
            csrf);
    assertThat(login.statusCode()).isEqualTo(204);
    var response = get(client, "/api/organization/schools/" + school + "/blockers");
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body())
        .contains("CASH_REFUND_PREPARED")
        .doesNotContain("987654.32", "876543.21");

    // 交叉范围：甲校（otherSchool）有资金/审批读取、乙校（school）有组织维护，也不能借乙校阻断摘要读金额。
    var cross = createAccount("cross-scope");
    for (var schoolId : List.of(school, otherSchool)) {
      grant(cross, schoolId, "ORGANIZATION_READ");
      grant(cross, schoolId, "ORGANIZATION_MAINTAIN");
      grant(cross, schoolId, "AUTHORIZATION_MANAGE");
    }
    grant(cross, otherSchool, "FUNDS_READ");
    grant(cross, otherSchool, "APPROVAL_READ");
    var crossItems = asActor(cross, () -> schools.blockers(school).items());
    assertThat(crossItems)
        .extracting(OrganizationStateCheck.Blocker::category)
        .contains("CASH_REFUND_PREPARED", "REFUND_APPROVAL_PENDING");
    assertThat(crossItems)
        .allSatisfy(item -> assertThat(item.summary()).doesNotContain("987654.32", "876543.21"));
  }

  @Test
  void blockersKeepLargePendingSetsBoundedAndTruncated() throws Exception {
    var enrollmentId = seedEnrollment(campusA);
    update(
        """
        with r as (
          insert into funds.reservation(id,tenant_id,student_id,amount,refund_id)
          select uuidv7(), ?, ?, 10, ? from generate_series(1, 201)
          returning id
        )
        insert into funds.cash_refund(tenant_id,school_id,student_id,enrollment_id,reservation_id,amount,status)
        select ?, ?, ?, ?, id, 10, 'PREPARED' from r
        """,
        tenant,
        UUID.randomUUID(),
        enrollmentId,
        tenant,
        school,
        UUID.randomUUID(),
        enrollmentId);
    update(
        """
        with e as (
          insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,
            curriculum_name,product_name,price,hours,service_fee,settlement_mode,status,campus_id)
          select uuidv7(), ?, ?, uuidv7(), uuidv7(), uuidv7(), '截断报名','截断产品',1,1,0,1,'ACTIVE',?
          from generate_series(1, 201)
          returning id
        )
        insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,requested_by,status)
        select uuidv7(), ?, ?, 'CASH_REFUND', id, 1, ?, 'PENDING' from e
        """,
        tenant,
        school,
        campusA,
        tenant,
        school,
        user);

    var items = schools.blockers(school).items();
    var cash =
        items.stream().filter(item -> "CASH_REFUND_PREPARED".equals(item.category())).toList();
    assertThat(cash).hasSize(201);
    assertThat(cash).filteredOn(item -> "CASH_REFUND_PREPARED".equals(item.code())).hasSize(200);
    assertThat(cash)
        .filteredOn(item -> "CASH_REFUND_TRUNCATED".equals(item.code()))
        .singleElement()
        .satisfies(item -> assertThat(item.summary()).contains("还有 1 条"));
    assertThat(cash).allSatisfy(item -> assertThat(item.schoolId()).isEqualTo(school));

    var approvals =
        items.stream().filter(item -> "REFUND_APPROVAL_PENDING".equals(item.category())).toList();
    assertThat(approvals).hasSize(201);
    assertThat(approvals)
        .filteredOn(item -> "REFUND_APPROVAL_TRUNCATED".equals(item.code()))
        .singleElement()
        .satisfies(item -> assertThat(item.summary()).contains("还有 1 条"));
    assertThat(approvals).allSatisfy(item -> assertThat(item.schoolId()).isEqualTo(school));

    update(
        """
        with cur as (
          insert into product.curriculum(id,tenant_id,school_id,name)
          values (uuidv7(), ?, ?, '截断课程')
          returning id
        ), classes as (
          insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,campus_id)
          select uuidv7(), ?, ?, cur.id, '截断班-'||g, ?
          from generate_series(1, 201) g, cur
          returning id,curriculum_id
        )
        insert into teaching.lesson(tenant_id,class_id,lesson_date,starts_at,ends_at,hours,status,curriculum_id)
        select ?, classes.id, current_date+1, time '09:00', time '10:00', 1, 'DRAFT', classes.curriculum_id
        from classes
        """,
        tenant,
        school,
        tenant,
        school,
        campusA,
        tenant);
    var lessons =
        schools.blockers(school).items().stream()
            .filter(item -> "LESSON_OPEN".equals(item.category()))
            .toList();
    assertThat(lessons).hasSize(201);
    assertThat(lessons).filteredOn(item -> "LESSON_DRAFT".equals(item.code())).hasSize(200);
    assertThat(lessons)
        .filteredOn(item -> "LESSON_OPEN_TRUNCATED".equals(item.code()))
        .singleElement()
        .satisfies(item -> assertThat(item.summary()).contains("还有 1 节"));
  }

  @Test
  void cancelledButUnclosedLessonBlocksUntilClosed() throws Exception {
    var open = seedCancelledLesson(campusC, null);
    var closed = seedCancelledLesson(campusC, java.time.OffsetDateTime.now());
    var blockers = schools.blockers(school).items();
    assertThat(blockers)
        .filteredOn(item -> "LESSON_OPEN".equals(item.category()))
        .extracting(OrganizationStateCheck.Blocker::resourceId)
        .contains(open)
        .doesNotContain(closed);
    assertThat(blockers)
        .filteredOn(item -> item.resourceId() != null && item.resourceId().equals(open))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.code()).isEqualTo("LESSON_CANCELLED_OPEN");
              assertThat(item.status()).isEqualTo("CANCELLED");
            });

    update("update teaching.lesson set closed_at=current_timestamp where id=?", open);
    assertThat(schools.blockers(school).items())
        .filteredOn(item -> "LESSON_OPEN".equals(item.category()))
        .isEmpty();
  }

  @Test
  void approvedUnusedRefundApprovalBlocksUntilConsumed() throws Exception {
    var enrollmentId = seedEnrollment(campusA);
    var approved = seedApproval(enrollmentId, "APPROVED", null, new java.math.BigDecimal("111.11"));
    var used =
        seedApproval(
            enrollmentId,
            "APPROVED",
            java.time.OffsetDateTime.now(),
            new java.math.BigDecimal("222.22"));
    var rejected = seedApproval(enrollmentId, "REJECTED", null, new java.math.BigDecimal("333.33"));
    var withdrawn =
        seedApproval(enrollmentId, "WITHDRAWN", null, new java.math.BigDecimal("444.44"));
    var items = schools.blockers(school).items();
    assertThat(items)
        .filteredOn(item -> "REFUND_APPROVAL_PENDING".equals(item.category()))
        .extracting(OrganizationStateCheck.Blocker::resourceId)
        .contains(approved)
        .doesNotContain(used, rejected, withdrawn);
    assertThat(items)
        .filteredOn(item -> approved.equals(item.resourceId()))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.code()).isEqualTo("REFUND_APPROVAL_APPROVED");
              assertThat(item.status()).isEqualTo("APPROVED");
            });

    update("update approval.request set used_at=current_timestamp where id=?", approved);
    assertThat(schools.blockers(school).items())
        .filteredOn(item -> "REFUND_APPROVAL_PENDING".equals(item.category()))
        .isEmpty();
  }

  @Test
  void cityUpdateRechecksTenantAdminAfterWaitingForOrganizationLock() throws Exception {
    var cityCode = "LOCK-" + UUID.randomUUID().toString().substring(0, 8);
    var cityUpdate =
        new Geography.UpdateCity(null, cityCode, "锁定测试城市", null, null, null, "测试大区", true);
    var lockHeld = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      var holder =
          pool.submit(
              () ->
                  tx.execute(
                      tenant,
                      () -> {
                        schoolGuard.lock(tenant);
                        lockHeld.countDown();
                        try {
                          release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(interrupted);
                        }
                        return null;
                      }));
      assertThat(lockHeld.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      var writer =
          pool.submit(
              () ->
                  asActor(
                      () -> {
                        try {
                          geography.updateCity(cityUpdate);
                          return "OK";
                        } catch (org.springframework.security.access.AccessDeniedException denied) {
                          return "DENIED";
                        }
                      }));
      awaitAdvisoryWaiter();
      update("update identity.account set tenant_admin=false where id=?", user);
      release.countDown();
      assertThat(writer.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("DENIED");
      assertThat(holder.get(20, java.util.concurrent.TimeUnit.SECONDS)).isNull();
      assertThat(
              tx.execute(
                  tenant,
                  () ->
                      sql.fetchOne(
                              "select count(*) from organization.geo_city where code=?", cityCode)
                          .get(0, Long.class)))
          .isZero();
    } finally {
      release.countDown();
      pool.shutdownNow();
      update("update identity.account set tenant_admin=true where id=?", user);
    }
  }

  @Test
  void actualHttpExposesProfileBlockersAndStatusWithoutLeakingOtherTenant() throws Exception {
    city("340000", "合肥", "华东", true);
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var mapper = JsonMapper.builder().build();
    var csrf = mapper.readTree(get(client, "/api/session/csrf").body()).path("token").asText();
    var login =
        post(
            client,
            "/api/session/login",
            "username=lifecycle-"
                + user
                + "&password="
                + URLEncoder.encode(PASSWORD, java.nio.charset.StandardCharsets.UTF_8),
            csrf);
    assertThat(login.statusCode()).isEqualTo(204);
    csrf = mapper.readTree(get(client, "/api/session/csrf").body()).path("token").asText();
    var saved =
        post(
            client,
            "/api/organization/schools/" + school + "/update",
            mapper.writeValueAsString(
                new SchoolManagement.UpdateSchool(
                    0L, "同名学校", true, "HTTP-A", null, null, "合肥", "340000", null, "FALSE", null)),
            csrf);
    assertThat(saved.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(saved.body()).path("code").asText()).isEqualTo("HTTP-A");
    assertThat(mapper.readTree(saved.body()).path("largeZoneName").asText()).isEqualTo("华东");
    var detail = get(client, "/api/organization/schools/" + school);
    assertThat(detail.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(detail.body()).path("cityMaintained").asBoolean()).isTrue();
    var other = get(client, "/api/organization/schools/" + UUID.randomUUID());
    assertThat(other.statusCode()).isEqualTo(403);
  }

  @Test
  void campusDeactivationAndNewLessonAreLinearizedByTheSameTenantLock() throws Exception {
    var classId = UUID.randomUUID();
    var curriculumId = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?, '并发课程')",
        curriculumId,
        tenant,
        school);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,campus_id) values (?,?,?,?, '并发班',?)",
        classId,
        tenant,
        school,
        curriculumId,
        campusC);
    activateTestClass(classId);
    var start = new java.util.concurrent.CountDownLatch(1);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      var deactivate =
          pool.submit(
              () -> {
                start.await();
                return asActor(
                    () -> {
                      try {
                        campuses.updateCampusStatus(
                            campusC, new CampusLifecycle.UpdateCampusStatus(0L, false));
                        return "DEACTIVATED";
                      } catch (OrganizationBlocked blocked) {
                        return "BLOCKED";
                      }
                    });
              });
      var lesson =
          pool.submit(
              () -> {
                start.await();
                return asActor(
                    () -> {
                      try {
                        teaching.createLesson(
                            new CreateLesson(
                                UUID.randomUUID(),
                                classId,
                                LocalDate.now().plusDays(2).toString(),
                                "09:00",
                                "10:00",
                                null,
                                null,
                                "并发课次",
                                "1"));
                        return "CREATED";
                      } catch (org.springframework.security.access.AccessDeniedException denied) {
                        return "DENIED";
                      }
                    });
              });
      start.countDown();
      assertThat(java.util.Set.of(deactivate.get(), lesson.get()))
          .isIn(java.util.Set.of("DEACTIVATED", "DENIED"), java.util.Set.of("BLOCKED", "CREATED"));
    } finally {
      pool.shutdownNow();
    }
    boolean active = active("organization.unit", campusC);
    long lessons =
        ((Number) adminScalar("select count(*) from teaching.lesson where class_id=?", classId))
            .longValue();
    if (active) {
      assertThat(lessons).isEqualTo(1);
    } else {
      assertThat(lessons).isZero();
    }
  }

  private Object adminScalar(String query, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getObject(1);
      }
    }
  }

  private <T> T asActor(java.util.function.Supplier<T> work) {
    return asActor(user, work);
  }

  private <T> T asActor(UUID account, java.util.function.Supplier<T> work) {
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

  private UUID createAccount(String prefix) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin) values (?,?,?,?,false)",
        id,
        tenant,
        prefix + "-" + id,
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(PASSWORD));
    return id;
  }

  private void grant(UUID account, UUID schoolId, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        tenant,
        account,
        schoolId,
        action);
  }

  private UUID seedEnrollment(UUID campusId) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
            + "curriculum_name,product_name,price,hours,service_fee,settlement_mode,status,campus_id)"
            + " values (?,?,?,?,?,?, '阻断课程','阻断产品',100,10,0,1,'ACTIVE',?)",
        id,
        tenant,
        school,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        campusId);
    return id;
  }

  private void seedPreparedRefund(UUID enrollmentId, java.math.BigDecimal amount) throws Exception {
    var reservation = UUID.randomUUID();
    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,refund_id) values (?,?,?,?,?)",
        reservation,
        tenant,
        UUID.randomUUID(),
        amount,
        enrollmentId);
    update(
        "insert into funds.cash_refund(tenant_id,school_id,student_id,enrollment_id,reservation_id,amount,status)"
            + " values (?,?,?,?,?,?,'PREPARED')",
        tenant,
        school,
        UUID.randomUUID(),
        enrollmentId,
        reservation,
        amount);
  }

  private UUID seedApproval(
      UUID enrollmentId,
      String status,
      java.time.OffsetDateTime usedAt,
      java.math.BigDecimal amount)
      throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,requested_by,status,used_at)"
            + " values (?,?,?,'CASH_REFUND',?,?,?,?,?)",
        id,
        tenant,
        school,
        enrollmentId,
        amount,
        user,
        status,
        usedAt);
    return id;
  }

  private UUID seedOpenLesson(UUID campusId) throws Exception {
    var curriculum = UUID.randomUUID();
    var classId = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?, ?)",
        curriculum,
        tenant,
        school,
        "批量课程-" + curriculum);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,campus_id) values (?,?,?,?,?,?)",
        classId,
        tenant,
        school,
        curriculum,
        "批量班-" + classId,
        campusId);
    var lesson = UUID.randomUUID();
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,hours,status,curriculum_id)"
            + " values (?,?,?,?,?,?,1,'DRAFT',?)",
        lesson,
        tenant,
        classId,
        LocalDate.now().plusDays(1),
        LocalTime.of(9, 0),
        LocalTime.of(10, 0),
        curriculum);
    return lesson;
  }

  private UUID seedCancelledLesson(UUID campusId, java.time.OffsetDateTime closedAt)
      throws Exception {
    var curriculum = UUID.randomUUID();
    var classId = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?, ?)",
        curriculum,
        tenant,
        school,
        "取消课程-" + curriculum);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,campus_id) values (?,?,?,?,?,?)",
        classId,
        tenant,
        school,
        curriculum,
        "取消班-" + classId,
        campusId);
    var lesson = UUID.randomUUID();
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,hours,status,closed_at,curriculum_id)"
            + " values (?,?,?,?,?,?,1,'CANCELLED',?,?)",
        lesson,
        tenant,
        classId,
        LocalDate.now().plusDays(1),
        LocalTime.of(11, 0),
        LocalTime.of(12, 0),
        closedAt,
        curriculum);
    return lesson;
  }

  private void awaitAdvisoryWaiter() throws Exception {
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      try (var connection = EngineeringTest.admin();
          var statement =
              connection.prepareStatement(
                  "select count(*) from pg_locks l join pg_stat_activity a on a.pid=l.pid"
                      + " where l.locktype='advisory' and not l.granted"
                      + " and a.datname=current_database()")) {
        try (var result = statement.executeQuery()) {
          result.next();
          if (result.getLong(1) > 0) return;
        }
      }
      Thread.sleep(50);
    }
    fail("等待机构锁的请求未出现");
  }

  private long auditCount(String action) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select count(*) from audit.business_event where action=? and tenant_id=?")) {
      statement.setString(1, action);
      statement.setObject(2, tenant);
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  private boolean active(String table, UUID id) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement("select active from " + table + " where id=?")) {
      statement.setObject(1, id);
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getBoolean(1);
      }
    }
  }

  private void city(String code, String name, String zone, boolean active) {
    geography.updateCity(
        new Geography.UpdateCity(null, code, name, null, null, null, zone, active));
  }

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(HttpClient client, String path, String body, String token)
      throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header(
                "Content-Type",
                path.endsWith("login") ? "application/x-www-form-urlencoded" : "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
