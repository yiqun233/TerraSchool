package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.*;
import org.teraschool.identity.api.*;
import org.teraschool.identity.api.AuthorizationManagement.*;
import org.teraschool.organization.api.*;
import org.teraschool.organization.api.ResourceManagement.*;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SchoolAndResourcesTest {
  @Autowired SchoolManagement schools;
  @Autowired ResourceManagement resources;
  @Autowired RoleTemplateManagement roles;
  @Autowired RoomAdministration rooms;
  @Autowired AuthorizationManagement authorization;
  @Autowired CurrentActor actors;
  @Autowired AccountLifecycle lifecycle;
  @Autowired TeacherQualifications qualifications;
  @Autowired EmployeeAccountLinks links;
  @Autowired EmployeeAssignments employeeAssignments;
  @Autowired EmployeeSharing employeeSharing;
  @Autowired PersonnelManagement personnel;
  @Autowired OrganizationCommands organization;
  @Autowired OrganizationQueries organizationQueries;
  @Autowired TenantTransactions tx;
  @Autowired org.teraschool.teaching.api.TeachingCommands teaching;
  @Autowired org.teraschool.teaching.api.TeachingQueries teachingQueries;
  @org.springframework.boot.test.web.server.LocalServerPort int port;
  AuthorizationManagementTest f;
  UUID campus, department, foreignCampus;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    f = new AuthorizationManagementTest();
    f.seed();
    campus = UUID.randomUUID();
    department = UUID.randomUUID();
    foreignCampus = UUID.randomUUID();
    for (var row :
        List.of(
            new Object[] {campus, f.tenant, f.a, "CAMPUS"},
            new Object[] {department, f.tenant, f.a, "DEPARTMENT"},
            new Object[] {foreignCampus, f.other, f.foreignSchool, "CAMPUS"}))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,?,?)",
          row[0],
          row[1],
          row[2],
          row[3],
          "资源夹具");
    for (var kind : Kind.values())
      for (String suffix : List.of("_READ", "_MAINTAIN"))
        f.grant(f.root, kind.name() + suffix, f.a, "ALLOW");
  }

  @AfterEach
  void clear() {
    f.clear();
  }

  CreateResource input(
      UUID request,
      UUID school,
      String name,
      UUID campus,
      UUID dept,
      UUID employee,
      Integer capacity) {
    return new CreateResource(
        request, school, name, campus, dept, employee, capacity, null, null, null);
  }

  CreateResource employeeInput(
      UUID request,
      UUID school,
      String name,
      UUID campus,
      UUID dept,
      UUID employee,
      Integer capacity) {
    return new CreateResource(
        request,
        school,
        name,
        campus,
        dept,
        employee,
        capacity,
        null,
        null,
        "OFFICIAL",
        LocalDate.of(2026, 1, 1));
  }

  /** 真实 HTTP 客户端：复用会话 Cookie，验证 Controller 参数映射和错误状态。 */
  HttpClient httpClient() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  HttpResponse<String> httpGet(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> httpPost(HttpClient client, String path, String data) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(data))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  /** 用夹具账号真实登录并保留 Cookie；密码只从测试夹具读取，不写入文档。 */
  HttpClient httpLogin(UUID account) throws Exception {
    var client = httpClient();
    var mapper = JsonMapper.builder().build();
    var csrf = mapper.readTree(httpGet(client, "/api/session/csrf").body());
    var body =
        "username="
            + URLEncoder.encode(account.toString(), StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(AuthorizationManagementTest.PASSWORD, StandardCharsets.UTF_8)
            + "&"
            + csrf.get("parameterName").asText()
            + "="
            + URLEncoder.encode(csrf.get("token").asText(), StandardCharsets.UTF_8);
    assertThat(httpPost(client, "/api/session/login", body).statusCode()).isEqualTo(204);
    return client;
  }

  @Test
  void savingTeachingCoursesDoesNotEnableSchoolWideCheck() throws Exception {
    f.grant(f.root, "TEACHING_READ", f.a, "ALLOW");
    f.grant(f.root, "TEACHING_MAINTAIN", f.a, "ALLOW");
    var course = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'数学')",
        course,
        f.tenant,
        f.a);
    var first =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "甲教师", null, null, null, null));
    var second =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "乙教师", null, null, null, null));
    var saved =
        qualifications.updateQualification(
            first.id(), new TeacherQualifications.UpdateQualification(0L, "", List.of(course)));
    assertThat(saved.curriculumIds()).containsExactly(course);
    assertThat(saved.courseCheck()).isFalse();
    // 开关只在学校级明确设置后影响教师候选与后续排课校验。
    update("update organization.unit set teacher_course_check=true where id=?", f.a);
    assertThat(qualifications.getQualification(first.id()).courseCheck()).isTrue();
    var clazz =
        teaching.createClass(
            new org.teraschool.teaching.api.CreateClass(UUID.randomUUID(), f.a, course, "师资校验班"));
    activateTestClass(clazz.id());
    assertThat(teachingQueries.teacherOptions(clazz.id(), "2026-07-25", "09:00", "10:00", course))
        .extracting(org.teraschool.teaching.api.TeacherOption::id)
        .containsExactly(first.id());
    assertThatThrownBy(
            () ->
                teaching.createLesson(
                    new org.teraschool.teaching.api.CreateLesson(
                        UUID.randomUUID(),
                        clazz.id(),
                        "2026-07-25",
                        "09:00",
                        "10:00",
                        null,
                        null,
                        null,
                        "1",
                        second.id(),
                        null)))
        .isInstanceOf(org.teraschool.teaching.api.TeachingConflict.class)
        .hasMessage("TEACHER_NOT_QUALIFIED_FOR_COURSE");
    var lesson =
        teaching.createLesson(
            new org.teraschool.teaching.api.CreateLesson(
                UUID.randomUUID(),
                clazz.id(),
                "2026-07-25",
                "09:00",
                "10:00",
                null,
                null,
                null,
                "1",
                first.id(),
                null));
    var otherLesson =
        teaching.createLesson(
            new org.teraschool.teaching.api.CreateLesson(
                UUID.randomUUID(),
                clazz.id(),
                "2026-07-25",
                "11:00",
                "12:00",
                null,
                null,
                null,
                "1",
                first.id(),
                null));
    var published =
        teaching.publishLesson(
            otherLesson.id(), new org.teraschool.teaching.api.LessonVersion(otherLesson.version()));
    assertThatThrownBy(
            () ->
                teaching.assignLessonResources(
                    published.id(),
                    new org.teraschool.teaching.api.AssignLessonResources(
                        UUID.randomUUID(), published.version(), null, null, course)))
        .isInstanceOf(org.teraschool.teaching.api.TeachingConflict.class)
        .hasMessage("PUBLISHED_LESSON_RESOURCES_REQUIRED");
    qualifications.updateQualification(
        first.id(), new TeacherQualifications.UpdateQualification(saved.version(), "", List.of()));
    assertThat(teachingQueries.teacherOptions(clazz.id(), "2026-07-25", "09:00", "10:00", course))
        .isEmpty();
    assertThatThrownBy(
            () ->
                teaching.publishLesson(
                    lesson.id(), new org.teraschool.teaching.api.LessonVersion(lesson.version())))
        .isInstanceOf(org.teraschool.teaching.api.TeachingConflict.class)
        .hasMessage("TEACHER_NOT_QUALIFIED_FOR_COURSE");
  }

  @Test
  void schoolCourseCheckPreviewBlocksUntilFutureLessonsAreQualified() throws Exception {
    f.grant(f.root, "TEACHING_READ", f.a, "ALLOW");
    f.grant(f.root, "TEACHING_MAINTAIN", f.a, "ALLOW");
    var course = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'英语')",
        course,
        f.tenant,
        f.a);
    var teacher =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "待补资质教师", null, null, null, null));
    var clazz =
        teaching.createClass(
            new org.teraschool.teaching.api.CreateClass(UUID.randomUUID(), f.a, course, "资质门禁班"));
    activateTestClass(clazz.id());
    var lessonDate = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(5);
    var lesson =
        teaching.createLesson(
            new org.teraschool.teaching.api.CreateLesson(
                UUID.randomUUID(),
                clazz.id(),
                lessonDate.toString(),
                "09:00",
                "10:00",
                null,
                null,
                null,
                "1",
                teacher.id(),
                null));

    var preview = qualifications.previewCourseCheck(f.a, true);
    assertThat(preview.currentEnabled()).isFalse();
    assertThat(preview.detailsVisible()).isTrue();
    assertThat(preview.affectedLessonCount()).isEqualTo(1L);
    assertThat(preview.lessons())
        .extracting(TeacherQualificationProjection.FutureLesson::lessonId)
        .containsExactly(lesson.id());
    assertThatThrownBy(
            () ->
                qualifications.updateCourseCheck(
                    f.a,
                    new TeacherQualifications.UpdateCourseCheck(
                        preview.version(), true, preview.impactToken())))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("COURSE_CHECK_HAS_UNQUALIFIED_FUTURE_LESSONS");
    assertThat(qualifications.getCourseCheck(f.a).enabled()).isFalse();

    var saved =
        qualifications.updateQualification(
            teacher.id(), new TeacherQualifications.UpdateQualification(0L, "", List.of(course)));
    assertThatThrownBy(
            () ->
                qualifications.updateCourseCheck(
                    f.a,
                    new TeacherQualifications.UpdateCourseCheck(
                        preview.version(), true, preview.impactToken())))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("COURSE_CHECK_IMPACT_CHANGED");
    var clearPreview = qualifications.previewCourseCheck(f.a, true);
    assertThat(clearPreview.affectedLessonCount()).isZero();
    var enabled =
        qualifications.updateCourseCheck(
            f.a,
            new TeacherQualifications.UpdateCourseCheck(
                clearPreview.version(), true, clearPreview.impactToken()));
    assertThat(enabled.enabled()).isTrue();
    assertThat(qualifications.getQualification(teacher.id()).courseCheck()).isTrue();

    var disablePreview = qualifications.previewCourseCheck(f.a, false);
    var disabled =
        qualifications.updateCourseCheck(
            f.a,
            new TeacherQualifications.UpdateCourseCheck(
                disablePreview.version(), false, disablePreview.impactToken()));
    assertThat(disabled.enabled()).isFalse();
    assertThat(disabled.version()).isGreaterThan(saved.version());
  }

  @Test
  void removingTeacherCourseIsBlockedWhileQualifiedFutureLessonUsesIt() throws Exception {
    f.grant(f.root, "TEACHING_READ", f.a, "ALLOW");
    f.grant(f.root, "TEACHING_MAINTAIN", f.a, "ALLOW");
    var course = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'科学')",
        course,
        f.tenant,
        f.a);
    var teacher =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "资质变更教师", null, null, null, null));
    var saved =
        qualifications.updateQualification(
            teacher.id(), new TeacherQualifications.UpdateQualification(0L, "", List.of(course)));
    var clazz =
        teaching.createClass(
            new org.teraschool.teaching.api.CreateClass(UUID.randomUUID(), f.a, course, "资质变更班"));
    activateTestClass(clazz.id());
    var lessonDate = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(6);
    var lesson =
        teaching.createLesson(
            new org.teraschool.teaching.api.CreateLesson(
                UUID.randomUUID(),
                clazz.id(),
                lessonDate.toString(),
                "13:00",
                "14:00",
                null,
                null,
                null,
                "1",
                teacher.id(),
                null));
    var checkPreview = qualifications.previewCourseCheck(f.a, true);
    qualifications.updateCourseCheck(
        f.a,
        new TeacherQualifications.UpdateCourseCheck(
            checkPreview.version(), true, checkPreview.impactToken()));

    assertThatThrownBy(
            () ->
                qualifications.updateQualification(
                    teacher.id(),
                    new TeacherQualifications.UpdateQualification(saved.version(), "", List.of())))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("TEACHER_COURSE_HAS_FUTURE_LESSONS");
    assertThat(qualifications.getQualification(teacher.id()).curriculumIds())
        .containsExactly(course);

    update("update teaching.lesson set teacher_id=null,version=version+1 where id=?", lesson.id());
    var changed =
        qualifications.updateQualification(
            teacher.id(),
            new TeacherQualifications.UpdateQualification(saved.version(), "", List.of()));
    assertThat(changed.curriculumIds()).isEmpty();
  }

  @Test
  void teacherDeactivationPreviewsAndBlocksFutureLessonsUntilAdjusted() throws Exception {
    f.grant(f.root, "TEACHING_READ", f.a, "ALLOW");
    f.grant(f.root, "TEACHING_MAINTAIN", f.a, "ALLOW");
    var course = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'音乐')",
        course,
        f.tenant,
        f.a);
    var teacher =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "待停用教师", null, null, null, null));

    var clearPreview =
        resources.previewTeacherLifecycle(
            teacher.id(), new TeacherLifecyclePreviewRequest(teacher.version(), false));
    assertThat(clearPreview.hasAffectedLessons()).isFalse();

    var clazz =
        teaching.createClass(
            new org.teraschool.teaching.api.CreateClass(UUID.randomUUID(), f.a, course, "停用门禁班"));
    activateTestClass(clazz.id());
    var lessonDate = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(7);
    var lesson =
        teaching.createLesson(
            new org.teraschool.teaching.api.CreateLesson(
                UUID.randomUUID(),
                clazz.id(),
                lessonDate.toString(),
                "15:00",
                "16:00",
                null,
                null,
                null,
                "1",
                teacher.id(),
                null));

    var preview =
        resources.previewTeacherLifecycle(
            teacher.id(), new TeacherLifecyclePreviewRequest(teacher.version(), false));
    assertThat(preview.hasAffectedLessons()).isTrue();
    assertThat(preview.detailsVisible()).isTrue();
    assertThat(preview.affectedLessonCount()).isEqualTo(1L);
    assertThat(preview.lessons())
        .extracting(TeacherQualificationProjection.FutureLesson::lessonId)
        .containsExactly(lesson.id());
    var deactivation =
        new UpdateResource(
            teacher.version(),
            teacher.name(),
            null,
            null,
            null,
            null,
            false,
            teacher.code(),
            null,
            teacher.type());
    assertThatThrownBy(() -> resources.update(Kind.TEACHER, teacher.id(), deactivation))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("TEACHER_HAS_FUTURE_LESSONS");
    assertThat(resources.list(Kind.TEACHER, f.a, 0, 50).items())
        .filteredOn(item -> item.id().equals(teacher.id()))
        .singleElement()
        .satisfies(item -> assertThat(item.active()).isTrue());

    update(
        "update teaching.lesson set status='CANCELLED',version=version+1 where id=?", lesson.id());
    var adjusted =
        resources.update(
            Kind.TEACHER,
            teacher.id(),
            new UpdateResource(
                teacher.version(),
                teacher.name(),
                null,
                null,
                null,
                null,
                false,
                teacher.code(),
                null,
                teacher.type()));
    assertThat(adjusted.active()).isFalse();
  }

  @Test
  void teacherCourseBatchContinuesBlockedItemsAndReplaysSuccessfulItems() throws Exception {
    f.grant(f.root, "TEACHING_READ", f.a, "ALLOW");
    f.grant(f.root, "TEACHING_MAINTAIN", f.a, "ALLOW");
    var course = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'艺术')",
        course,
        f.tenant,
        f.a);
    var teacher =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "批量资质教师", null, null, null, null));
    var saved =
        qualifications.updateQualification(
            teacher.id(), new TeacherQualifications.UpdateQualification(0L, "", List.of(course)));
    var clazz =
        teaching.createClass(
            new org.teraschool.teaching.api.CreateClass(UUID.randomUUID(), f.a, course, "批量资质班"));
    activateTestClass(clazz.id());
    var lessonDate = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(7);
    teaching.createLesson(
        new org.teraschool.teaching.api.CreateLesson(
            UUID.randomUUID(),
            clazz.id(),
            lessonDate.toString(),
            "15:00",
            "16:00",
            null,
            null,
            null,
            "1",
            teacher.id(),
            null));
    var checkPreview = qualifications.previewCourseCheck(f.a, true);
    qualifications.updateCourseCheck(
        f.a,
        new TeacherQualifications.UpdateCourseCheck(
            checkPreview.version(), true, checkPreview.impactToken()));

    var requestId = UUID.randomUUID();
    var request =
        new TeacherQualifications.CourseBatchRequest(
            requestId,
            List.of(new TeacherQualifications.CourseBatchMember(teacher.id(), saved.version())),
            TeacherQualifications.CourseBatchOperation.REMOVE,
            List.of(course),
            1L);
    var blocked = qualifications.batchUpdateCourses(f.a, request);
    assertThat(blocked.failed()).isEqualTo(1);
    assertThat(blocked.items().getFirst().code()).isEqualTo("TEACHER_COURSE_HAS_FUTURE_LESSONS");
    assertThat(qualifications.getQualification(teacher.id()).curriculumIds())
        .containsExactly(course);

    update(
        "update teaching.lesson set teacher_id=null,version=version+1 where class_id=?",
        clazz.id());
    var resumed = qualifications.batchUpdateCourses(f.a, request);
    assertThat(resumed.succeeded()).isEqualTo(1);
    assertThat(resumed.items().getFirst().curriculumIds()).isEmpty();
    long completedVersion = resumed.items().getFirst().version();
    var replayed = qualifications.batchUpdateCourses(f.a, request);
    assertThat(replayed.items()).containsExactlyElementsOf(resumed.items());
    assertThat(qualifications.getQualification(teacher.id()).version()).isEqualTo(completedVersion);
    assertThatThrownBy(
            () ->
                qualifications.batchUpdateCourses(
                    f.a,
                    new TeacherQualifications.CourseBatchRequest(
                        requestId,
                        request.teachers(),
                        TeacherQualifications.CourseBatchOperation.ADD,
                        request.curriculumIds(),
                        request.expectedCount())))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void teacherDirectoryFiltersWithinReadableSchoolsAndReadOnlySchoolOptions() throws Exception {
    var fullTime =
        resources.create(
            Kind.TEACHER,
            new CreateResource(
                UUID.randomUUID(),
                f.a,
                "筛选教师甲",
                null,
                null,
                null,
                null,
                "T-101",
                null,
                "FULL_TIME"));
    var partTime =
        resources.create(
            Kind.TEACHER,
            new CreateResource(
                UUID.randomUUID(),
                f.a,
                "筛选教师乙",
                null,
                null,
                null,
                null,
                "T-102",
                null,
                "PART_TIME"));
    update("update organization.teacher set active=false where id=?", partTime.id());
    var unreadableTeacher = UUID.randomUUID();
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name,teacher_type) values (?,?,?,'其他学校教师','FULL_TIME')",
        unreadableTeacher,
        f.tenant,
        f.b);
    f.grant(f.target, "TEACHER_READ", f.a, "ALLOW");
    f.as(f.target);

    var filtered =
        resources.listTeachers(new TeacherFilter("T-10", f.a, "PART_TIME", false), 0, 20);
    assertThat(filtered.total()).isEqualTo(1);
    assertThat(filtered.items()).extracting(ResourceView::id).containsExactly(partTime.id());
    var allReadable = resources.listTeachers(new TeacherFilter(null, null, null, null), 0, 20);
    assertThat(allReadable.items())
        .extracting(ResourceView::id)
        .contains(fullTime.id(), partTime.id())
        .doesNotContain(unreadableTeacher);
    assertThat(resources.options(Kind.TEACHER, "SCHOOL", null, ""))
        .extracting(ResourceOption::id)
        .containsExactly(f.a);
    assertThatThrownBy(
            () -> resources.listTeachers(new TeacherFilter(null, f.b, null, null), 0, 20))
        .isInstanceOf(AccessDeniedException.class);

    var client = httpLogin(f.target);
    var httpResult =
        httpGet(
            client,
            "/api/organization/resources/TEACHER?search=T-10&schoolId="
                + f.a
                + "&type=PART_TIME&active=false");
    assertThat(httpResult.statusCode()).isEqualTo(200);
    assertThat(JsonMapper.builder().build().readTree(httpResult.body()).get("total").asLong())
        .isEqualTo(1);
    var schoolOptions = httpGet(client, "/api/organization/resources/TEACHER/options?type=SCHOOL");
    assertThat(schoolOptions.statusCode()).isEqualTo(200);
    assertThat(JsonMapper.builder().build().readTree(schoolOptions.body()).toString())
        .contains(f.a.toString())
        .doesNotContain(f.b.toString());
  }

  @Test
  void schoolCreationIsIdempotentAndPreservesFullAdministrator() throws Exception {
    var request = new SchoolManagement.CreateSchool(UUID.randomUUID(), "新学校");
    var first = schools.createSchool(request);
    assertThat(schools.createSchool(request)).isEqualTo(first);
    assertThatThrownBy(
            () ->
                schools.createSchool(
                    new SchoolManagement.CreateSchool(request.requestId(), "不同学校")))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(actors.permissions().manageableSchoolIds())
        .containsExactlyInAnyOrder(f.a, f.b, first.id());
    for (var kind : Kind.values())
      assertThat(resources.capabilities(kind).editableSchoolIds()).contains(first.id());
    // 委派管理员（非租户管理员）不能借建校升权：只铺他本来就有动作的子集。
    assertThat(
            f.count(
                "select count(*) from identity.account_permission where account_id=? and school_id=? and action='REFUND_PAY'",
                f.root,
                first.id()))
        .as("建校不应给委派管理员额外授予退款付款")
        .isZero();
    assertThat(
            f.count(
                "select count(*) from audit.business_event where action='SCHOOL_CREATED' and resource_id=?",
                first.id()))
        .isEqualTo(1);
    assertThat(
            f.count(
                "select count(*) from audit.authorization_event where target_account_id=?", f.root))
        .isEqualTo(1);
    f.as(f.delegate);
    assertThat(schools.canCreate()).isFalse();
    assertThatThrownBy(
            () -> schools.createSchool(new SchoolManagement.CreateSchool(UUID.randomUUID(), "越权")))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void resourceWriteSeesSessionRevocationWithinTheSameOuterTransaction() {
    var teacher =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "撤销资质测试", null, null, null, null));
    assertThatThrownBy(
            () ->
                tx.execute(
                    f.tenant,
                    () -> {
                      lifecycle.revokeSessions(
                          f.root, new AccountLifecycle.RevokeAccountSessions(0L));
                      resources.create(
                          Kind.ROOM,
                          input(UUID.randomUUID(), f.a, "撤销后教室", campus, null, null, 10));
                      return null;
                    }))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                tx.execute(
                    f.tenant,
                    () -> {
                      lifecycle.revokeSessions(
                          f.root, new AccountLifecycle.RevokeAccountSessions(0L));
                      qualifications.getQualification(teacher.id());
                      return null;
                    }))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void schoolSuspendBlocksWritesAndResumePreservesHistory() throws Exception {
    f.grant(f.root, "ORGANIZATION_READ", f.a, "ALLOW");
    f.grant(f.root, "ORGANIZATION_MAINTAIN", f.a, "ALLOW");
    var teacher =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "教师甲", null, null, null, null));
    var qualification =
        qualifications.updateQualification(
            teacher.id(), new TeacherQualifications.UpdateQualification(0L, "数学教学资质"));
    assertThat(qualification.version()).isEqualTo(1);
    assertThatThrownBy(
            () ->
                qualifications.updateQualification(
                    teacher.id(), new TeacherQualifications.UpdateQualification(0L, "过期")))
        .isInstanceOf(OrganizationConflict.class);
    var original = new CreateOrganizationUnit(UUID.randomUUID(), f.a, "CAMPUS", "历史校区");
    var child = organization.createChild(original);
    var school = schools.getSchool(f.a);
    schools.updateStatus(f.a, new SchoolManagement.UpdateSchoolStatus(school.version(), false));
    assertThat(qualifications.getQualification(teacher.id()).qualification()).isEqualTo("数学教学资质");
    assertThatThrownBy(
            () ->
                qualifications.updateQualification(
                    teacher.id(), new TeacherQualifications.UpdateQualification(1L, "不应写入")))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.ROOM, input(UUID.randomUUID(), f.a, "停用学校教室", campus, null, null, 10)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> organization.createChild(original))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> organization.rename(child.id(), new RenameOrganizationUnit(0L, "不应修改")))
        .isInstanceOf(AccessDeniedException.class);
    var suspended = schools.getSchool(f.a);
    schools.updateStatus(f.a, new SchoolManagement.UpdateSchoolStatus(suspended.version(), true));
    assertThat(
            qualifications
                .updateQualification(
                    teacher.id(), new TeacherQualifications.UpdateQualification(1L, "恢复后"))
                .version())
        .isEqualTo(2);
  }

  @Test
  void linkingEmployeeRequiresBothAuthoritiesAndEnforcesUniqueness() {
    var first =
        resources.create(
            Kind.EMPLOYEE, employeeInput(UUID.randomUUID(), f.a, "员工甲", null, null, null, null));
    var second =
        resources.create(
            Kind.EMPLOYEE, employeeInput(UUID.randomUUID(), f.a, "员工乙", null, null, null, null));
    var linked =
        links.changeLink(first.id(), new EmployeeAccountLinks.ChangeAccountLink(0L, f.target));
    assertThat(linked.accountId()).isEqualTo(f.target);
    assertThatThrownBy(
            () ->
                links.changeLink(
                    second.id(), new EmployeeAccountLinks.ChangeAccountLink(0L, f.target)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("ACCOUNT_ALREADY_LINKED");
    assertThatThrownBy(
            () ->
                links.changeLink(
                    second.id(), new EmployeeAccountLinks.ChangeAccountLink(0L, f.foreignUser)))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(
            links
                .changeLink(
                    first.id(), new EmployeeAccountLinks.ChangeAccountLink(linked.version(), null))
                .accountId())
        .isNull();
    f.as(f.delegate);
    assertThatThrownBy(() -> links.getLink(first.id())).isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void personnelDataRequiresSeparatePermissionAndDoesNotEnterAudit() throws Exception {
    f.grant(f.root, "PERSONNEL_READ", f.a, "ALLOW");
    f.grant(f.root, "PERSONNEL_MAINTAIN", f.a, "ALLOW");
    var employee =
        resources.create(
            Kind.EMPLOYEE, employeeInput(UUID.randomUUID(), f.a, "档案员工", null, null, null, null));
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    var teacher =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "教师日志测试", null, null, null, null));
    var data =
        mapper.readValue(
            "{\"idNumber\":\"sensitive-test-id\",\"baseSalary\":\"12000.00\",\"contractStart\":\"2026-01-01\",\"contractEnd\":\"2026-12-31\",\"entryDate\":\"2026-02-01\"}",
            PersonnelManagement.PersonnelData.class);
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.jooq");
    var previousLevel = logger.getLevel();
    var captured =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    captured.list = new java.util.concurrent.CopyOnWriteArrayList<>();
    captured.start();
    logger.addAppender(captured);
    logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
    try {
      var result =
          personnel.updatePersonnel(
              employee.id(), new PersonnelManagement.UpdatePersonnel(0L, data));
      assertThat(result.version()).isEqualTo(1);
      assertThat(result.data().entryDate()).isEqualTo("2026-02-01");
      assertThat(
              resources
                  .listEmployees(
                      new EmployeeFilter("档案员工", f.a, null, null, null, true, null), 0, 20)
                  .items()
                  .getFirst()
                  .hireDate())
          .isEqualTo(LocalDate.of(2026, 2, 1));
      assertThat(personnel.getPersonnel(employee.id()).data().idNumber())
          .isEqualTo("sensitive-test-id");
      qualifications.updateQualification(
          teacher.id(),
          new TeacherQualifications.UpdateQualification(0L, "private-qualification-sentinel"));
      assertThat(qualifications.getQualification(teacher.id()).qualification())
          .isEqualTo("private-qualification-sentinel");
      assertThat(
              captured.list.stream()
                  .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage))
          .noneMatch(value -> value.contains("sensitive-test-id"));
      assertThat(
              captured.list.stream()
                  .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage))
          .noneMatch(value -> value.contains("private-qualification-sentinel"));
    } finally {
      logger.detachAppender(captured);
      logger.setLevel(previousLevel);
      captured.stop();
    }
    assertThat(
            f.count(
                "select count(*) from audit.resource_event where resource_id=? and (before_json::text like '%sensitive-test-id%' or after_json::text like '%sensitive-test-id%')",
                employee.id()))
        .isZero();
    var invalid =
        mapper.readValue("{\"baseSalary\":\"1E+100\"}", PersonnelManagement.PersonnelData.class);
    assertThatThrownBy(
            () ->
                personnel.updatePersonnel(
                    employee.id(), new PersonnelManagement.UpdatePersonnel(1L, invalid)))
        .isInstanceOf(IllegalArgumentException.class);
    f.as(f.target);
    assertThatThrownBy(() -> personnel.getPersonnel(employee.id()))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void queuedResourceWriteObservesConcurrentSchoolSuspension() throws Exception {
    var held = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var holder =
          pool.submit(
              () -> {
                f.as(f.root);
                try {
                  return tx.execute(
                      f.tenant,
                      () -> {
                        var school = schools.getSchool(f.a);
                        schools.updateStatus(
                            f.a, new SchoolManagement.UpdateSchoolStatus(school.version(), false));
                        held.countDown();
                        try {
                          if (!release.await(20, TimeUnit.SECONDS))
                            throw new IllegalStateException("等待超时");
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(interrupted);
                        }
                        return true;
                      });
                } finally {
                  f.clear();
                }
              });
      assertThat(held.await(20, TimeUnit.SECONDS)).isTrue();
      var waiting =
          pool.submit(
              () -> {
                f.as(f.root);
                try {
                  try {
                    resources.create(
                        Kind.ROOM, input(UUID.randomUUID(), f.a, "排队写入", campus, null, null, 5));
                    return false;
                  } catch (AccessDeniedException denied) {
                    return true;
                  }
                } finally {
                  f.clear();
                }
              });
      boolean locked = false;
      for (int n = 0; n < 100; n++) {
        if (f.count(
                "select count(*) from pg_stat_activity where usename='ts_app' and wait_event='advisory' and query like '%pg_advisory_xact_lock%'")
            > 0) {
          locked = true;
          break;
        }
        Thread.sleep(25);
      }
      assertThat(locked).isTrue();
      release.countDown();
      assertThat(holder.get(20, TimeUnit.SECONDS)).isTrue();
      assertThat(waiting.get(20, TimeUnit.SECONDS)).isTrue();
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void schoolCreationAndConcurrentAdministratorRemovalCannotLeaveNoFullAdmin() throws Exception {
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var create =
          pool.submit(
              () -> {
                f.as(f.root);
                try {
                  start.await();
                  return schools.createSchool(
                      new SchoolManagement.CreateSchool(UUID.randomUUID(), "并发学校"));
                } finally {
                  f.clear();
                }
              });
      var revoke =
          pool.submit(
              () -> {
                f.as(f.root);
                try {
                  start.await();
                  authorization.replace(f.root, new Replacement(0L, List.of(), List.of()));
                  return false;
                } catch (AuthorizationConflict denied) {
                  return true;
                } finally {
                  f.clear();
                }
              });
      start.countDown();
      var result = create.get(20, TimeUnit.SECONDS);
      assertThat(revoke.get(20, TimeUnit.SECONDS)).isTrue();
      assertThat(actors.permissions().manageableSchoolIds()).contains(result.id(), f.a, f.b);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void resourcesRequireTheirOwnActionAndLimitSchoolsBeforePagination() throws Exception {
    var item =
        resources.create(
            Kind.EMPLOYEE,
            employeeInput(UUID.randomUUID(), f.a, "员工甲", campus, department, null, null));
    assertThat(resources.list(Kind.EMPLOYEE, null, 0, 20).items())
        .extracting(ResourceView::id)
        .contains(item.id());
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.EMPLOYEE,
                    employeeInput(UUID.randomUUID(), f.b, "越界员工", null, null, null, null)))
        .isInstanceOf(AccessDeniedException.class);
    f.as(f.target);
    assertThatThrownBy(() -> resources.list(Kind.EMPLOYEE, null, 0, 20))
        .isInstanceOf(AccessDeniedException.class);
    f.grant(f.target, "EMPLOYEE_READ", f.a, "ALLOW");
    assertThat(resources.list(Kind.EMPLOYEE, null, 0, 20).total()).isEqualTo(1);
    assertThatThrownBy(
            () ->
                resources.update(
                    Kind.EMPLOYEE,
                    item.id(),
                    new UpdateResource(
                        0L, "无权", campus, department, null, null, true, null, null, null)))
        .isInstanceOf(AccessDeniedException.class);
    f.grant(f.target, "EMPLOYEE_MAINTAIN", f.a, "ALLOW");
    f.grant(f.target, "EMPLOYEE_MAINTAIN", f.a, "DENY");
    assertThat(resources.capabilities(Kind.EMPLOYEE).editableSchoolIds()).isEmpty();
    assertThatThrownBy(() -> resources.list(Kind.TEACHER, null, 0, 20))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void employeeDepartmentScopesFilterDirectoryAndGuardWrites() throws Exception {
    var parent = UUID.randomUUID();
    var child = UUID.randomUUID();
    var outside = UUID.randomUUID();
    var outsideCampus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'DEPARTMENT','部门甲'),(?,?,?,'DEPARTMENT','部门乙')",
        parent,
        f.tenant,
        f.a,
        outside,
        f.tenant,
        f.a);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,parent_id,parent_kind) values (?,?,?,'DEPARTMENT','子部门',?,'DEPARTMENT')",
        child,
        f.tenant,
        f.a,
        parent);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','范围外校区')",
        outsideCampus,
        f.tenant,
        f.a);
    var parentEmployee =
        resources.create(
            Kind.EMPLOYEE,
            employeeInput(UUID.randomUUID(), f.a, "部门甲员工", campus, parent, null, null));
    var childEmployee =
        resources.create(
            Kind.EMPLOYEE,
            employeeInput(UUID.randomUUID(), f.a, "子部门员工", campus, child, null, null));
    var outsideEmployee =
        resources.create(
            Kind.EMPLOYEE,
            employeeInput(UUID.randomUUID(), f.a, "部门乙员工", campus, outside, null, null));
    var outsideCampusEmployee =
        resources.create(
            Kind.EMPLOYEE,
            employeeInput(UUID.randomUUID(), f.a, "范围外校区员工", outsideCampus, child, null, null));
    resources.create(
        Kind.EMPLOYEE, employeeInput(UUID.randomUUID(), f.a, "未归属员工", campus, null, null, null));

    var role =
        roles.createRole(
            new RoleTemplateManagement.CreateRole(
                UUID.randomUUID(),
                "EMPLOYEE_DEPARTMENT_ACCESS_"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 10),
                "员工部门访问",
                List.of(
                    new RoleTemplateManagement.RoleAction("EMPLOYEE_READ", "ALLOW"),
                    new RoleTemplateManagement.RoleAction("EMPLOYEE_MAINTAIN", "ALLOW"),
                    new RoleTemplateManagement.RoleAction("PERSONNEL_READ", "ALLOW")),
                List.of(),
                List.of(
                    new RoleTemplateManagement.CampusScope(
                        "EMPLOYEE", f.a, "SELECTED", List.of(campus), "SELECTED", List.of(campus))),
                List.of(
                    new RoleTemplateManagement.DepartmentScope(
                        "EMPLOYEE",
                        f.a,
                        "SELECTED",
                        List.of(parent),
                        true,
                        "SELECTED",
                        List.of(child),
                        false))));
    var current = authorization.get(f.target);
    authorization.replace(
        f.target,
        new Replacement(
            current.version(),
            current.rules(),
            List.of(new Assignment(role.id(), f.a, role.version()))));

    f.as(f.target);
    var page =
        resources.listEmployees(new EmployeeFilter("", f.a, null, null, null, null, null), 0, 20);
    assertThat(page.total()).isEqualTo(2);
    assertThat(page.items())
        .extracting(ResourceView::id)
        .containsExactlyInAnyOrder(parentEmployee.id(), childEmployee.id());
    assertThat(
            organizationQueries.overview().schools().stream()
                .filter(school -> school.id().equals(f.a))
                .findFirst()
                .orElseThrow()
                .employees())
        .isEqualTo(2);
    assertThat(resources.options(Kind.EMPLOYEE, "DEPARTMENT", f.a, ""))
        .extracting(ResourceOption::id)
        .containsExactlyInAnyOrder(parent, child)
        .doesNotContain(outside);
    assertThat(page.items())
        .extracting(ResourceView::id)
        .doesNotContain(outsideEmployee.id(), outsideCampusEmployee.id());
    assertThat(resources.options(Kind.EMPLOYEE, "EMPLOYEE", f.a, ""))
        .extracting(ResourceOption::id)
        .containsExactlyInAnyOrder(parentEmployee.id(), childEmployee.id())
        .doesNotContain(outsideEmployee.id(), outsideCampusEmployee.id());
    var updatedChild =
        resources.update(
            Kind.EMPLOYEE,
            childEmployee.id(),
            new UpdateResource(
                0L,
                "子部门员工已更新",
                campus,
                child,
                null,
                null,
                true,
                null,
                null,
                "OFFICIAL",
                null,
                null));
    assertThat(updatedChild).extracting(ResourceView::name).isEqualTo("子部门员工已更新");
    assertThatThrownBy(
            () ->
                resources.update(
                    Kind.EMPLOYEE,
                    childEmployee.id(),
                    new UpdateResource(
                        updatedChild.version(),
                        "越权改校区",
                        outsideCampus,
                        child,
                        null,
                        null,
                        true,
                        null,
                        null,
                        "OFFICIAL",
                        null,
                        null)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.EMPLOYEE,
                    employeeInput(
                        UUID.randomUUID(), f.a, "越权新增校区员工", outsideCampus, child, null, null)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                resources.update(
                    Kind.EMPLOYEE,
                    parentEmployee.id(),
                    new UpdateResource(
                        0L,
                        "不可维护",
                        campus,
                        parent,
                        null,
                        null,
                        true,
                        null,
                        null,
                        "OFFICIAL",
                        null,
                        null)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.EMPLOYEE,
                    employeeInput(UUID.randomUUID(), f.a, "超出维护部门", campus, parent, null, null)))
        .isInstanceOf(AccessDeniedException.class);
    EmployeeAssignments.EmployeeAssignmentResult movedOutsideDepartment;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      movedOutsideDepartment =
          employeeAssignments.assign(
              new EmployeeAssignments.EmployeeAssignmentRequest(
                  UUID.randomUUID(),
                  f.a,
                  List.of(
                      new EmployeeAssignments.EmployeeAssignmentMember(
                          childEmployee.id(), updatedChild.version())),
                  false,
                  null,
                  true,
                  parent,
                  1L));
    }
    assertThat(movedOutsideDepartment.succeeded()).isZero();
    assertThat(movedOutsideDepartment.items().getFirst().code()).isEqualTo("ACCESS_DENIED");
    EmployeeAssignments.EmployeeAssignmentResult movedOutsideCampus;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      movedOutsideCampus =
          employeeAssignments.assign(
              new EmployeeAssignments.EmployeeAssignmentRequest(
                  UUID.randomUUID(),
                  f.a,
                  List.of(
                      new EmployeeAssignments.EmployeeAssignmentMember(
                          childEmployee.id(), updatedChild.version())),
                  true,
                  outsideCampus,
                  false,
                  null,
                  1L));
    }
    assertThat(movedOutsideCampus.succeeded()).isZero();
    assertThat(movedOutsideCampus.items().getFirst().code()).isEqualTo("ACCESS_DENIED");
    assertThat(
            resources
                .listEmployees(new EmployeeFilter("", f.a, null, null, null, null, null), 0, 20)
                .items()
                .stream()
                .filter(item -> item.id().equals(childEmployee.id()))
                .findFirst()
                .orElseThrow()
                .campusId())
        .isEqualTo(campus);
    assertThatThrownBy(() -> personnel.getPersonnel(outsideEmployee.id()))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> employeeSharing.shares(outsideEmployee.id()))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void overviewGroupsDirectChildrenAndCountsReadableResources() throws Exception {
    f.grant(f.root, "ORGANIZATION_READ", f.a, "ALLOW");
    var employee =
        resources.create(
            Kind.EMPLOYEE,
            employeeInput(UUID.randomUUID(), f.a, "员工甲", campus, department, null, null));
    resources.create(
        Kind.EMPLOYEE,
        employeeInput(UUID.randomUUID(), f.a, "员工乙", campus, department, null, null));
    var overview = organizationQueries.overview();
    assertThat(overview.schools())
        .extracting(OrganizationQueries.SchoolOverview::id)
        .contains(f.a)
        .doesNotContain(f.b, f.foreignSchool);
    var school =
        overview.schools().stream().filter(node -> node.id().equals(f.a)).findFirst().orElseThrow();
    assertThat(school.campuses()).extracting(OrganizationUnit::id).containsExactly(campus);
    assertThat(school.departments()).extracting(OrganizationUnit::id).containsExactly(department);
    assertThat(school.employees()).isEqualTo(2);
    assertThat(school.teachers()).isZero();
    assertThat(school.rooms()).isZero();
    assertThat(resources.list(Kind.EMPLOYEE, f.a, 0, 20).items())
        .extracting(ResourceView::id)
        .contains(employee.id());
    assertThatThrownBy(() -> resources.list(Kind.EMPLOYEE, f.foreignSchool, 0, 20))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void directorySearchCombinesFiltersAndNeverLeaksUnreadableSchools() throws Exception {
    f.grant(f.root, "ORGANIZATION_READ", f.a, "ALLOW");
    var marker = "检索" + UUID.randomUUID().toString().substring(0, 8);
    var campusA = UUID.randomUUID();
    var departmentA = UUID.randomUUID();
    var campusB = UUID.randomUUID();
    var campusForeign = UUID.randomUUID();
    update("update organization.unit set name=? where id=?", marker + "总校", f.a);
    for (var row :
        List.of(
            new Object[] {campusA, f.tenant, f.a, "CAMPUS", marker + "东校区"},
            new Object[] {departmentA, f.tenant, f.a, "DEPARTMENT", marker + "教学部"},
            new Object[] {campusB, f.tenant, f.b, "CAMPUS", marker + "无权校区"},
            new Object[] {campusForeign, f.other, f.foreignSchool, "CAMPUS", marker + "外机构校区"}))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,?,?)",
          row[0],
          row[1],
          row[2],
          row[3],
          row[4]);

    // 名称搜索只返回可读学校 a 的节点，b 与外机构同关键词也不出现在条目或总数中。
    var all = organizationQueries.directory(marker, null, null, null, 0, 100);
    assertThat(all.total()).isEqualTo(3);
    assertThat(all.items())
        .extracting(OrganizationQueries.DirectoryHit::id)
        .containsExactlyInAnyOrder(f.a, campusA, departmentA);
    assertThat(all.items())
        .filteredOn(hit -> hit.id().equals(campusA))
        .singleElement()
        .satisfies(
            hit -> {
              assertThat(hit.schoolId()).isEqualTo(f.a);
              assertThat(hit.schoolName()).isEqualTo(marker + "总校");
              assertThat(hit.kind()).isEqualTo("CAMPUS");
            });

    // 组合条件：同校 + 校区 + 可用，三项同时生效。
    var combined = organizationQueries.directory(marker, f.a, "CAMPUS", true, 0, 100);
    assertThat(combined.total()).isEqualTo(1);
    assertThat(combined.items())
        .extracting(OrganizationQueries.DirectoryHit::id)
        .containsExactly(campusA);

    // 停用筛选按节点自身的启停状态工作，不会把无权学校带出来。
    update("update organization.unit set active=false where id=?", campusA);
    assertThat(organizationQueries.directory(marker, f.a, "CAMPUS", true, 0, 100).total()).isZero();
    var inactive = organizationQueries.directory(marker, f.a, "CAMPUS", false, 0, 100);
    assertThat(inactive.items())
        .extracting(OrganizationQueries.DirectoryHit::id)
        .containsExactly(campusA);

    // 显式传入不可读学校按越权拒绝，不能借筛选探测该学校是否存在。
    assertThatThrownBy(() -> organizationQueries.directory(marker, f.b, null, null, 0, 20))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> organizationQueries.directory(marker, f.foreignSchool, null, null, 0, 20))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> organizationQueries.directory(marker, null, "TEACHER", null, 0, 20))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void directoryPaginationKeepsTotalAndPagesDoNotOverlap() throws Exception {
    f.grant(f.root, "ORGANIZATION_READ", f.a, "ALLOW");
    var marker = "分页" + UUID.randomUUID().toString().substring(0, 8);
    for (int i = 0; i < 5; i++)
      update(
          "insert into organization.unit(tenant_id,school_id,kind,name) values (?,?,'CAMPUS',?)",
          f.tenant,
          f.a,
          marker + "校区" + i);
    // 同租户但不可读的学校也放一条同关键词数据，确认 total 不把越权数据算进来。
    update(
        "insert into organization.unit(tenant_id,school_id,kind,name) values (?,?,'CAMPUS',?)",
        f.tenant,
        f.b,
        marker + "越权校区");

    var first = organizationQueries.directory(marker, f.a, "CAMPUS", null, 0, 2);
    var second = organizationQueries.directory(marker, f.a, "CAMPUS", null, 1, 2);
    var third = organizationQueries.directory(marker, f.a, "CAMPUS", null, 2, 2);
    var beyond = organizationQueries.directory(marker, f.a, "CAMPUS", null, 3, 2);
    assertThat(List.of(first, second, third, beyond))
        .allSatisfy(page -> assertThat(page.total()).isEqualTo(5));
    assertThat(first.items())
        .extracting(OrganizationQueries.DirectoryHit::name)
        .containsExactly(marker + "校区0", marker + "校区1");
    assertThat(second.items())
        .extracting(OrganizationQueries.DirectoryHit::name)
        .containsExactly(marker + "校区2", marker + "校区3");
    assertThat(third.items())
        .extracting(OrganizationQueries.DirectoryHit::name)
        .containsExactly(marker + "校区4");
    assertThat(beyond.items()).isEmpty();
    // 三页 id 不重复，且覆盖全部 5 条。
    var ids = new HashSet<UUID>();
    for (var page : List.of(first, second, third))
      page.items().forEach(hit -> assertThat(ids.add(hit.id())).isTrue());
    assertThat(ids).hasSize(5);

    // 页码/页大小/检索长度/组织类型边界由应用服务入口直接拒绝。
    assertThatThrownBy(() -> organizationQueries.directory(marker, null, null, null, -1, 20))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> organizationQueries.directory(marker, null, null, null, 100001, 20))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> organizationQueries.directory(marker, null, null, null, 0, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> organizationQueries.directory(marker, null, null, null, 0, 101))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> organizationQueries.directory("x".repeat(101), null, null, null, 0, 20))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> organizationQueries.directory(marker, null, "teacher", null, 0, 20))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void directoryRequiresOrganizationReadAtApplicationEntry() {
    // delegate 只有授权管理，没有 ORGANIZATION_READ；目录和总览都必须拒绝。
    f.as(f.delegate);
    assertThatThrownBy(() -> organizationQueries.directory("", null, null, null, 0, 20))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> organizationQueries.overview())
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void directoryHttpMapsPagingAndRejectsInvalidOrUnreadableFilters() throws Exception {
    var marker = "HTTP检索" + UUID.randomUUID().toString().substring(0, 8);
    for (int i = 0; i < 3; i++)
      update(
          "insert into organization.unit(tenant_id,school_id,kind,name) values (?,?,'CAMPUS',?)",
          f.tenant,
          f.a,
          marker + "校区" + i);
    var mapper = JsonMapper.builder().build();
    // target 在夹具里只有学校 a 的 ORGANIZATION_READ，能真实经过会话和 HTTP 入口。
    var client = httpLogin(f.target);
    var first =
        httpGet(
            client,
            "/api/organization/directory/search?search="
                + URLEncoder.encode(marker, StandardCharsets.UTF_8)
                + "&page=0&size=1");
    assertThat(first.statusCode()).isEqualTo(200);
    var firstJson = mapper.readTree(first.body());
    assertThat(firstJson.get("total").asLong()).isEqualTo(3);
    assertThat(firstJson.get("page").asInt()).isZero();
    assertThat(firstJson.get("size").asInt()).isEqualTo(1);
    assertThat(firstJson.get("items").size()).isEqualTo(1);

    var second =
        httpGet(
            client,
            "/api/organization/directory/search?search="
                + URLEncoder.encode(marker, StandardCharsets.UTF_8)
                + "&page=1&size=1");
    assertThat(second.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(second.body()).get("total").asLong()).isEqualTo(3);
    assertThat(
            mapper
                .readTree(second.body())
                .get("items")
                .get(0)
                .get("id")
                .asText()
                .equals(firstJson.get("items").get(0).get("id").asText()))
        .isFalse();

    // 合法筛选参数通过 HTTP 映射到应用服务：学校 + 类型 + 启停。
    var combined =
        httpGet(
            client,
            "/api/organization/directory/search?search="
                + URLEncoder.encode(marker, StandardCharsets.UTF_8)
                + "&schoolId="
                + f.a
                + "&kind=CAMPUS&active=true&size=100");
    assertThat(combined.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(combined.body()).get("total").asLong()).isEqualTo(3);

    // 非法页码、页大小、类型、UUID 和极限检索长度都由 HTTP 层映射为 400。
    assertThat(httpGet(client, "/api/organization/directory/search?page=-1").statusCode())
        .isEqualTo(400);
    assertThat(httpGet(client, "/api/organization/directory/search?size=0").statusCode())
        .isEqualTo(400);
    assertThat(httpGet(client, "/api/organization/directory/search?size=101").statusCode())
        .isEqualTo(400);
    assertThat(httpGet(client, "/api/organization/directory/search?kind=TEACHER").statusCode())
        .isEqualTo(400);
    assertThat(
            httpGet(client, "/api/organization/directory/search?schoolId=not-a-uuid").statusCode())
        .isEqualTo(400);
    assertThat(
            httpGet(client, "/api/organization/directory/search?search=" + "x".repeat(101))
                .statusCode())
        .isEqualTo(400);
    // 不可读学校按 403 拒绝，不借筛选探测存在性。
    assertThat(httpGet(client, "/api/organization/directory/search?schoolId=" + f.b).statusCode())
        .isEqualTo(403);
    // 没有 ORGANIZATION_READ 的账号连空检索也拒绝。
    assertThat(
            httpGet(httpLogin(f.delegate), "/api/organization/directory/search?search=anything")
                .statusCode())
        .isEqualTo(403);
  }

  @Test
  void campusDistanceMatrixSavesOnePairBothWaysAndCapsAtOneDay() throws Exception {
    f.grant(f.root, "ORGANIZATION_READ", f.a, "ALLOW");
    f.grant(f.root, "ORGANIZATION_MAINTAIN", f.a, "ALLOW");
    var other = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,?,?)",
        other,
        f.tenant,
        f.a,
        "CAMPUS",
        "望京校区");
    assertThat(organizationQueries.campusDistanceMatrix(f.a).campuses())
        .extracting(CampusDistanceMatrix.Campus::id)
        .containsExactlyInAnyOrder(campus, other);

    organization.saveCampusDistance(new SaveCampusDistance(UUID.randomUUID(), campus, other, 25));
    assertThat(organizationQueries.campusDistanceMatrix(f.a).entries())
        .singleElement()
        .satisfies(entry -> assertThat(entry.minutes()).isEqualTo(25));
    // 一行表示一对，从任一侧读都是同一份距离。
    assertThat(organizationQueries.campusDistances(other))
        .anySatisfy(row -> assertThat(row.minutes()).isEqualTo(25));

    assertThatThrownBy(
            () ->
                organization.saveCampusDistance(
                    new SaveCampusDistance(UUID.randomUUID(), campus, other, 1441)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("1440");

    organization.saveCampusDistance(new SaveCampusDistance(UUID.randomUUID(), campus, other, 0));
    assertThat(organizationQueries.campusDistanceMatrix(f.a).entries()).isEmpty();

    // 跨租户的校区对外不可见，按“不存在”处理，不泄露存在性。
    assertThatThrownBy(
            () ->
                organization.saveCampusDistance(
                    new SaveCampusDistance(UUID.randomUUID(), campus, foreignCampus, 10)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("校区不存在");
    // 同租户但不在可写范围的校区，明确按越权拒绝。
    var unreachable = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,?,?)",
        unreachable,
        f.tenant,
        f.b,
        "CAMPUS",
        "无权校区");
    assertThatThrownBy(
            () ->
                organization.saveCampusDistance(
                    new SaveCampusDistance(UUID.randomUUID(), campus, unreachable, 10)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                organization.saveCampusDistance(
                    new SaveCampusDistance(UUID.randomUUID(), campus, campus, 10)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("同一校区");
  }

  @Test
  void resourceCreationReplayVersionAndAuditAreConsistent() throws Exception {
    UUID request = UUID.randomUUID();
    var payload = employeeInput(request, f.a, "员工甲", campus, department, null, null);
    var created = resources.create(Kind.EMPLOYEE, payload);
    assertThat(resources.create(Kind.EMPLOYEE, payload)).isEqualTo(created);
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.EMPLOYEE,
                    employeeInput(request, f.a, "其他", campus, department, null, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    var changed =
        resources.update(
            Kind.EMPLOYEE,
            created.id(),
            new UpdateResource(
                0L,
                "员工改名",
                campus,
                department,
                null,
                null,
                false,
                null,
                null,
                "OFFICIAL",
                null,
                null,
                null,
                LocalDate.of(2026, 6, 30)));
    assertThat(changed.version()).isEqualTo(1);
    assertThat(changed.active()).isFalse();
    assertThatThrownBy(
            () ->
                resources.update(
                    Kind.EMPLOYEE,
                    created.id(),
                    new UpdateResource(
                        0L, "旧版", campus, department, null, null, true, null, null, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThat(
            f.count("select count(*) from audit.resource_event where resource_id=?", created.id()))
        .isEqualTo(2);
    assertThatThrownBy(
            () ->
                tx.execute(
                    f.tenant,
                    () -> {
                      resources.create(
                          Kind.ROOM, input(UUID.randomUUID(), f.a, "回滚教室", campus, null, null, 20));
                      throw new IllegalStateException("rollback");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(
            f.count(
                "select count(*) from audit.resource_event where school_id=? and kind='ROOM'", f.a))
        .isZero();
    assertThat(
            f.count(
                "select count(*) from audit.operation_failure where tenant_id=? and action='ROOM_CREATE' and code='TRANSACTION_ROLLED_BACK'",
                f.tenant))
        .isEqualTo(1);
  }

  @Test
  void newEmployeeRequiresHireDateAndReturnsItInResourceView() {
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.EMPLOYEE,
                    input(UUID.randomUUID(), f.a, "缺少入职日期", campus, department, null, null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("新增员工需要入职日期");

    var created =
        resources.create(
            Kind.EMPLOYEE,
            employeeInput(UUID.randomUUID(), f.a, "有入职日期", campus, department, null, null));
    assertThat(created.hireDate()).isEqualTo(LocalDate.of(2026, 1, 1));
    assertThat(created.terminationDate()).isNull();
  }

  @Test
  void employeeOffboardingAndRehireKeepOneProfileAndDoNotReactivateLinkedAccount()
      throws Exception {
    f.grant(f.root, "PERSONNEL_READ", f.a, "ALLOW");
    f.grant(f.root, "PERSONNEL_MAINTAIN", f.a, "ALLOW");
    var account =
        lifecycle.createAccount(
            new AccountLifecycle.CreateAccount(
                "rehire-" + UUID.randomUUID(), "long-enough-test-password"));
    var employee =
        resources.create(
            Kind.EMPLOYEE,
            employeeInput(UUID.randomUUID(), f.a, "复职员工", campus, department, null, null));
    assertThat(employee.hireDate()).isEqualTo(LocalDate.of(2026, 1, 1));
    links.changeLink(employee.id(), new EmployeeAccountLinks.ChangeAccountLink(0L, account.id()));
    var profileData =
        JsonMapper.builder()
            .build()
            .readValue(
                "{\"post\":\"授课教师\",\"entryDate\":\"2026-01-01\"}",
                PersonnelManagement.PersonnelData.class);
    personnel.updatePersonnel(
        employee.id(), new PersonnelManagement.UpdatePersonnel(1L, profileData));
    var linked =
        resources
            .listEmployees(new EmployeeFilter("复职员工", f.a, null, null, null, true, true), 0, 20)
            .items()
            .getFirst();
    var disabledAccount =
        lifecycle.changeStatus(
            account.id(), new AccountLifecycle.ChangeAccountStatus(account.version(), false));

    var missingTermination =
        new UpdateResource(
            linked.version(),
            linked.name(),
            linked.campusId(),
            linked.departmentId(),
            null,
            null,
            false,
            linked.code(),
            linked.jobNumber(),
            linked.type());
    assertThatThrownBy(() -> resources.update(Kind.EMPLOYEE, linked.id(), missingTermination))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("员工停用需要离职日期");

    var terminated =
        resources.update(
            Kind.EMPLOYEE,
            linked.id(),
            new UpdateResource(
                linked.version(),
                linked.name(),
                linked.campusId(),
                linked.departmentId(),
                null,
                null,
                false,
                linked.code(),
                linked.jobNumber(),
                linked.type(),
                null,
                null,
                null,
                LocalDate.of(2026, 6, 30)));
    assertThat(terminated.active()).isFalse();
    assertThat(terminated.terminationDate()).isEqualTo(LocalDate.of(2026, 6, 30));
    assertThat(personnel.getPersonnel(employee.id()).data().entryDate()).isEqualTo("2026-01-01");
    assertThat(personnel.getPersonnel(employee.id()).data().leaveDate()).isEqualTo("2026-06-30");

    var sameDayRehire =
        new UpdateResource(
            terminated.version(),
            terminated.name(),
            terminated.campusId(),
            terminated.departmentId(),
            null,
            null,
            true,
            terminated.code(),
            terminated.jobNumber(),
            terminated.type(),
            null,
            null,
            LocalDate.of(2026, 6, 30),
            null);
    assertThatThrownBy(() -> resources.update(Kind.EMPLOYEE, terminated.id(), sameDayRehire))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("重新入职日期须晚于上次离职日期");

    var rehired =
        resources.update(
            Kind.EMPLOYEE,
            terminated.id(),
            new UpdateResource(
                terminated.version(),
                terminated.name(),
                terminated.campusId(),
                terminated.departmentId(),
                null,
                null,
                true,
                terminated.code(),
                terminated.jobNumber(),
                terminated.type(),
                null,
                null,
                LocalDate.of(2026, 7, 1),
                null));
    assertThat(rehired.id()).isEqualTo(employee.id());
    assertThat(rehired.active()).isTrue();
    assertThat(rehired.hireDate()).isEqualTo(LocalDate.of(2026, 7, 1));
    assertThat(rehired.terminationDate()).isNull();
    assertThat(personnel.getPersonnel(employee.id()).data().entryDate()).isEqualTo("2026-07-01");
    assertThat(personnel.getPersonnel(employee.id()).data().leaveDate()).isNull();
    assertThat(lifecycle.getAccount(account.id())).isEqualTo(disabledAccount);
  }

  @Test
  void teachersAreIndependentAndOptionalEmployeeLinkIsSchoolBound() throws Exception {
    var employee =
        resources.create(
            Kind.EMPLOYEE,
            employeeInput(UUID.randomUUID(), f.a, "员工", campus, department, null, null));
    var linked =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "教师姓名", null, null, employee.id(), null));
    var independent =
        resources.create(
            Kind.TEACHER, input(UUID.randomUUID(), f.a, "独立教师", null, null, null, null));
    assertThat(linked.employeeId()).isEqualTo(employee.id());
    assertThat(independent.employeeId()).isNull();
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.TEACHER,
                    input(UUID.randomUUID(), f.a, "重复关联", null, null, employee.id(), null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("EMPLOYEE_ALREADY_TEACHER");
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.EMPLOYEE,
                    employeeInput(UUID.randomUUID(), f.a, "错校区", foreignCampus, null, null, null)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                update(
                    "insert into organization.teacher(tenant_id,school_id,name,employee_id) values (?,?,?,?)",
                    f.other,
                    f.foreignSchool,
                    "跨租户",
                    employee.id()))
        .isInstanceOf(SQLException.class);
    assertThatThrownBy(
            () ->
                update(
                    "insert into organization.employee(tenant_id,school_id,name,campus_id) values (?,?,?,?)",
                    f.tenant,
                    f.a,
                    "错学校",
                    foreignCampus))
        .isInstanceOf(SQLException.class);
    f.as(f.target);
    f.grant(f.target, "TEACHER_READ", f.a, "ALLOW");
    f.grant(f.target, "TEACHER_MAINTAIN", f.a, "ALLOW");
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.TEACHER,
                    input(UUID.randomUUID(), f.a, "无权关联", null, null, employee.id(), null)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void roomCapacityStatusAndLocationsAreValidated() {
    var room =
        resources.create(Kind.ROOM, input(UUID.randomUUID(), f.a, "多媒体教室", campus, null, null, 30));
    assertThat(room.capacity()).isEqualTo(30);
    assertThatThrownBy(
            () ->
                resources.update(
                    Kind.ROOM,
                    room.id(),
                    new UpdateResource(0L, "异常", campus, null, null, -1, true, null, null, null)))
        .isInstanceOf(IllegalArgumentException.class);
    var result =
        resources.update(
            Kind.ROOM,
            room.id(),
            new UpdateResource(0L, "可容纳40人", campus, null, null, 40, false, null, null, null));
    assertThat(result.capacity()).isEqualTo(40);
    assertThat(result.active()).isFalse();
    assertThat(resources.options(Kind.ROOM, "CAMPUS", f.a, ""))
        .extracting(ResourceOption::id)
        .contains(campus)
        .doesNotContain(foreignCampus);
  }

  @Test
  void roomCampusScopeFiltersDirectoriesAndGuardsMaintenanceTargets() throws Exception {
    var outsideCampus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','教室范围外')",
        outsideCampus,
        f.tenant,
        f.a);
    var included =
        resources.create(Kind.ROOM, input(UUID.randomUUID(), f.a, "范围内教室", campus, null, null, 20));
    var excluded =
        resources.create(
            Kind.ROOM, input(UUID.randomUUID(), f.a, "范围外教室", outsideCampus, null, null, 20));
    var role =
        roles.createRole(
            new RoleTemplateManagement.CreateRole(
                UUID.randomUUID(),
                "ROOM_CAMPUS_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                "教室校区范围",
                List.of(
                    new RoleTemplateManagement.RoleAction("ROOM_READ", "ALLOW"),
                    new RoleTemplateManagement.RoleAction("ROOM_MAINTAIN", "ALLOW")),
                List.of(),
                List.of(
                    new RoleTemplateManagement.CampusScope(
                        "ROOM", f.a, "SELECTED", List.of(campus), "SELECTED", List.of(campus))),
                List.of()));
    var current = authorization.get(f.target);
    authorization.replace(
        f.target,
        new Replacement(
            current.version(),
            current.rules(),
            List.of(new Assignment(role.id(), f.a, role.version()))));

    f.as(f.target);
    assertThat(resources.list(Kind.ROOM, f.a, 0, 20).items())
        .extracting(ResourceView::id)
        .containsExactly(included.id())
        .doesNotContain(excluded.id());
    assertThat(rooms.list(f.a, null, 0, 20).items())
        .extracting(ResourceView::id)
        .containsExactly(included.id())
        .doesNotContain(excluded.id());
    assertThat(rooms.campuses(f.a, "")).extracting(ResourceOption::id).containsExactly(campus);
    assertThatThrownBy(
            () ->
                rooms.preview(
                    new RoomAdministration.RoomCapacityPreviewRequest(
                        f.a, List.of(excluded.id()), null, 10)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                resources.update(
                    Kind.ROOM,
                    included.id(),
                    new UpdateResource(
                        included.version(),
                        "越权移入其他校区",
                        outsideCampus,
                        null,
                        null,
                        20,
                        true,
                        null,
                        null,
                        null)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.ROOM,
                    input(UUID.randomUUID(), f.a, "越权新增教室", outsideCampus, null, null, 20)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> {
              try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
                rooms.batch(
                    new RoomAdministration.RoomBatchRequest(
                        UUID.randomUUID(),
                        f.a,
                        List.of(
                            new RoomAdministration.RoomBatchTarget(
                                included.id(), included.version(), null)),
                        outsideCampus,
                        null));
              }
            })
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void roomArchiveDistinguishesSameNameAndKeepsLegacyAnomaliesReadable() throws Exception {
    var campus2 = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','第二校区')",
        campus2,
        f.tenant,
        f.a);
    var first =
        resources.create(
            Kind.ROOM,
            new CreateResource(
                UUID.randomUUID(), f.a, "同名教室", campus, null, null, 10, "R-101", null, null));
    var second =
        resources.create(
            Kind.ROOM,
            new CreateResource(
                UUID.randomUUID(), f.a, "同名教室", campus2, null, null, null, "R-102", null, null));
    var hits =
        rooms.list(
            f.a,
            new RoomAdministration.RoomFilter("同名", null, null, null, null, null, null),
            0,
            20);
    assertThat(hits.total()).isEqualTo(2);
    assertThat(hits.items())
        .extracting(ResourceView::id, ResourceView::campusName)
        .contains(tuple(first.id(), "资源夹具"), tuple(second.id(), "第二校区"));
    var byCampus =
        rooms.list(
            f.a,
            new RoomAdministration.RoomFilter("同名", campus2, null, null, null, null, null),
            0,
            20);
    assertThat(byCampus.items())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.id()).isEqualTo(second.id());
              assertThat(row.code()).isEqualTo("R-102");
              assertThat(row.campusName()).isEqualTo("第二校区");
              assertThat(row.capacityStatus()).isEqualTo("UNMAINTAINED");
            });
    assertThat(
            rooms
                .list(
                    f.a,
                    new RoomAdministration.RoomFilter(
                        null, null, null, "UNMAINTAINED", null, null, null),
                    0,
                    20)
                .items())
        .extracting(ResourceView::id)
        .contains(second.id())
        .doesNotContain(first.id());

    var legacyId = UUID.randomUUID();
    update(
        "insert into organization.room(id,tenant_id,school_id,name,capacity)"
            + " values (?,?,?,'佚失校区旧教室',0)",
        legacyId,
        f.tenant,
        f.a);
    var legacy =
        rooms.list(
            f.a,
            new RoomAdministration.RoomFilter("佚失", null, null, "LEGACY_ZERO", true, null, null),
            0,
            20);
    assertThat(legacy.items())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.id()).isEqualTo(legacyId);
              assertThat(row.capacity()).isZero();
              assertThat(row.capacityStatus()).isEqualTo("LEGACY_ZERO");
              assertThat(row.campusId()).isNull();
              assertThat(row.campusName()).isNull();
              assertThat(row.campusStatus()).isEqualTo("MISSING");
            });
    var preserved =
        resources.update(
            Kind.ROOM,
            legacyId,
            new UpdateResource(0L, "佚失校区旧教室", campus, null, null, 0, true, null, null, null));
    assertThat(preserved.capacity()).isZero();
    assertThat(preserved.campusId()).isEqualTo(campus);
    var repaired =
        resources.update(
            Kind.ROOM,
            legacyId,
            new UpdateResource(
                preserved.version(),
                "佚失校区旧教室",
                campus,
                null,
                null,
                5,
                true,
                "LEGACY-1",
                null,
                null));
    assertThat(repaired.capacity()).isEqualTo(5);
    assertThat(repaired.capacityStatus()).isEqualTo("MAINTAINED");
    assertThat(repaired.code()).isEqualTo("LEGACY-1");

    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.ROOM,
                    new CreateResource(
                        UUID.randomUUID(),
                        f.a,
                        "零容量新教室",
                        campus,
                        null,
                        null,
                        0,
                        "R-ZERO",
                        null,
                        null)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.ROOM,
                    new CreateResource(
                        UUID.randomUUID(),
                        f.a,
                        "无校区新教室",
                        null,
                        null,
                        null,
                        10,
                        "R-NONE",
                        null,
                        null)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                resources.create(
                    Kind.ROOM,
                    new CreateResource(
                        UUID.randomUUID(),
                        f.a,
                        "重复编码",
                        campus,
                        null,
                        null,
                        10,
                        "R-101",
                        null,
                        null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("CODE_DUPLICATED");
  }

  @Test
  void roomBatchOnlyChangesSelectedFieldsAndReplaysPartialSuccess() throws Exception {
    var campus2 = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','批量第二校区')",
        campus2,
        f.tenant,
        f.a);
    var first =
        resources.create(
            Kind.ROOM,
            new CreateResource(
                UUID.randomUUID(), f.a, "批量教室甲", campus, null, null, 10, "B-1", null, null));
    var second =
        resources.create(
            Kind.ROOM,
            new CreateResource(
                UUID.randomUUID(), f.a, "批量教室乙", campus, null, null, 20, "B-2", null, null));
    var moveRequest =
        new RoomAdministration.RoomBatchRequest(
            UUID.randomUUID(),
            f.a,
            List.of(
                new RoomAdministration.RoomBatchTarget(first.id(), first.version(), null),
                new RoomAdministration.RoomBatchTarget(second.id(), second.version(), null)),
            campus2,
            null);
    var moved = rooms.batch(moveRequest);
    assertThat(moved.succeeded()).isEqualTo(2);
    assertThat(moved.failed()).isZero();
    assertThat(moved.items())
        .allSatisfy(
            item -> {
              assertThat(item.ok()).isTrue();
              assertThat(item.campusId()).isEqualTo(campus2);
              assertThat(item.version()).isEqualTo(1);
            });
    assertThat(moved.items())
        .extracting(RoomAdministration.RoomBatchItem::capacity)
        .containsExactlyInAnyOrder(10, 20);

    var replayed = rooms.batch(moveRequest);
    assertThat(replayed.succeeded()).isEqualTo(2);
    assertThat(replayed.items())
        .allSatisfy(
            item -> {
              assertThat(item.ok()).isTrue();
              assertThat(item.version()).isEqualTo(1);
            });

    var partialRequest =
        new RoomAdministration.RoomBatchRequest(
            UUID.randomUUID(),
            f.a,
            List.of(
                new RoomAdministration.RoomBatchTarget(first.id(), 1L, null),
                new RoomAdministration.RoomBatchTarget(second.id(), 999L, null)),
            null,
            12);
    var partial = rooms.batch(partialRequest);
    assertThat(partial.succeeded()).isEqualTo(1);
    assertThat(partial.failed()).isEqualTo(1);
    assertThat(partial.items())
        .filteredOn(RoomAdministration.RoomBatchItem::ok)
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.roomId()).isEqualTo(first.id());
              assertThat(item.version()).isEqualTo(2);
              assertThat(item.capacity()).isEqualTo(12);
            });
    assertThat(partial.items())
        .filteredOn(item -> !item.ok())
        .singleElement()
        .satisfies(item -> assertThat(item.code()).isEqualTo("VERSION_CONFLICT"));

    var partialReplay = rooms.batch(partialRequest);
    assertThat(partialReplay.succeeded()).isEqualTo(1);
    assertThat(partialReplay.items())
        .filteredOn(RoomAdministration.RoomBatchItem::ok)
        .singleElement()
        .satisfies(item -> assertThat(item.version()).isEqualTo(2));

    var otherSchoolRoom = UUID.randomUUID();
    update(
        "insert into organization.room(id,tenant_id,school_id,name)" + " values (?,?,?,'他校教室')",
        otherSchoolRoom,
        f.tenant,
        f.b);
    assertThatThrownBy(
            () ->
                rooms.batch(
                    new RoomAdministration.RoomBatchRequest(
                        UUID.randomUUID(),
                        f.a,
                        List.of(new RoomAdministration.RoomBatchTarget(otherSchoolRoom, 0L, null)),
                        null,
                        5)))
        .isInstanceOf(AccessDeniedException.class);
    var foreignRoom = UUID.randomUUID();
    update(
        "insert into organization.room(id,tenant_id,school_id,name)" + " values (?,?,?,'跨租户教室')",
        foreignRoom,
        f.other,
        f.foreignSchool);
    assertThatThrownBy(
            () ->
                rooms.batch(
                    new RoomAdministration.RoomBatchRequest(
                        UUID.randomUUID(),
                        f.a,
                        List.of(new RoomAdministration.RoomBatchTarget(foreignRoom, 0L, null)),
                        null,
                        5)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void httpSchoolAndRoomRespectCsrfAndReturnActualResources() throws Exception {
    var helper = new AccountLifecycleTest();
    helper.port = port;
    var client = helper.client();
    assertThat(helper.login(client, f.root, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    String body =
        mapper.writeValueAsString(input(UUID.randomUUID(), f.a, "HTTP教室", campus, null, null, 20));
    var uri = java.net.URI.create("http://127.0.0.1:" + port + "/api/organization/resources/ROOM");
    var unsafe =
        java.net.http.HttpRequest.newBuilder(uri)
            .header("Content-Type", "application/json")
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
            .build();
    assertThat(client.send(unsafe, java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(403);
    String token =
        mapper.readTree(helper.get(client, "/api/session/csrf").body()).get("token").asText();
    var request =
        java.net.http.HttpRequest.newBuilder(uri)
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
            .build();
    assertThat(
            client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(201);
    assertThat(helper.get(client, "/api/organization/resources/ROOM").body()).contains("HTTP教室");
    var school =
        java.net.http.HttpRequest.newBuilder(
                java.net.URI.create("http://127.0.0.1:" + port + "/api/organization/schools"))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(
                java.net.http.HttpRequest.BodyPublishers.ofString(
                    mapper.writeValueAsString(
                        new SchoolManagement.CreateSchool(UUID.randomUUID(), "HTTP学校"))))
            .build();
    assertThat(client.send(school, java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(201);
  }
}
