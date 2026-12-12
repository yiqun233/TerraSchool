package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.OrganizationCommands;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.organization.api.SaveCampusDistance;
import org.teraschool.organization.api.TeacherSharing;
import org.teraschool.teaching.api.CreateClass;
import org.teraschool.teaching.api.LessonConflict;
import org.teraschool.teaching.api.ScheduleRule;
import org.teraschool.teaching.api.SchedulingOperations;
import org.teraschool.teaching.api.SchoolConflict;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingQueries;

/** 跨校教师共享的权限、课程门禁、未来课次阻断、通勤数据与冲突隐私。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TeacherSharingTest {
  @Autowired TeacherSharing sharing;
  @Autowired OrganizationCommands organizationCommands;
  @Autowired OrganizationQueries organizationQueries;
  @Autowired TeachingQueries teachingQueries;
  @Autowired TeachingCommands teachingCommands;
  @Autowired SchedulingOperations scheduling;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  record Fixture(
      UUID tenant,
      UUID ownerSchool,
      UUID targetSchool,
      UUID ownerCampus,
      UUID targetCampus,
      UUID ownerCurriculum,
      UUID targetCurriculum,
      UUID teacher,
      UUID account) {}

  Fixture fixture() throws Exception {
    var tenant = UUID.randomUUID();
    var ownerSchool = UUID.randomUUID();
    var targetSchool = UUID.randomUUID();
    var ownerCampus = UUID.randomUUID();
    var targetCampus = UUID.randomUUID();
    var ownerCurriculum = UUID.randomUUID();
    var targetCurriculum = UUID.randomUUID();
    var teacher = UUID.randomUUID();
    var account = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,?)", tenant, "跨校教师共享测试机构");
    for (var school : List.of(ownerSchool, targetSchool))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          school,
          tenant,
          school,
          "学校" + school.toString().substring(0, 6));
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS',?), (?,?,?,'CAMPUS',?)",
        ownerCampus,
        tenant,
        ownerSchool,
        "甲校区",
        targetCampus,
        tenant,
        targetSchool,
        "乙校区");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'甲校课程'),(?,?,?,'乙校课程')",
        ownerCurriculum,
        tenant,
        ownerSchool,
        targetCurriculum,
        tenant,
        targetSchool);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'跨校教师')",
        teacher,
        tenant,
        ownerSchool);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        account,
        tenant,
        "teacher-share-" + account,
        PasswordEncoderFactories.createDelegatingPasswordEncoder()
            .encode(UUID.randomUUID().toString()));
    for (var school : List.of(ownerSchool, targetSchool))
      for (var action :
          List.of(
              "TEACHER_READ",
              "TEACHER_MAINTAIN",
              "ORGANIZATION_READ",
              "ORGANIZATION_MAINTAIN",
              "TEACHING_READ",
              "TEACHING_MAINTAIN"))
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
                + " values (?,?,?,?,'ALLOW')",
            tenant,
            account,
            school,
            action);
    return new Fixture(
        tenant,
        ownerSchool,
        targetSchool,
        ownerCampus,
        targetCampus,
        ownerCurriculum,
        targetCurriculum,
        teacher,
        account);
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

  TeacherSharing.Change share(Fixture fixture) {
    return new TeacherSharing.Change(
        UUID.randomUUID(),
        fixture.teacher(),
        0,
        fixture.targetSchool(),
        TeacherSharing.Operation.SHARE);
  }

  void addLesson(Fixture fixture, UUID schoolId, UUID curriculumId, LocalDate date, LocalTime start)
      throws Exception {
    var classId = UUID.randomUUID();
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?)",
        classId,
        fixture.tenant(),
        schoolId,
        curriculumId,
        "共享教师班级" + classId);
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,teacher_id,lesson_date,starts_at,ends_at,hours,status)"
            + " values (?,?,?,?,?,?,?,?,'1.00','DRAFT')",
        UUID.randomUUID(),
        fixture.tenant(),
        classId,
        curriculumId,
        fixture.teacher(),
        date,
        start,
        start.plusHours(1));
  }

  @Test
  void sharesCoursesAndCrossSchoolCommuteAreMaintainedWithoutChangingTeacherOwnership()
      throws Exception {
    var fixture = fixture();
    var request = share(fixture);

    var targets =
        asActor(fixture.account(), () -> sharing.targetTeacherSchools(fixture.ownerSchool()));
    assertThat(targets)
        .extracting(TeacherSharing.TargetSchool::id)
        .contains(fixture.targetSchool());
    var preview =
        asActor(
            fixture.account(),
            () ->
                sharing.preview(
                    fixture.teacher(), fixture.targetSchool(), TeacherSharing.Operation.SHARE, 0L));
    assertThat(preview.shared()).isFalse();
    assertThat(preview.blockers()).isEmpty();
    var result = asActor(fixture.account(), () -> sharing.change(request));
    assertThat(asActor(fixture.account(), () -> sharing.change(request))).isEqualTo(result);
    assertThat(asActor(fixture.account(), () -> sharing.teacherShares(fixture.teacher())).schools())
        .extracting(TeacherSharing.SharedSchool::id)
        .containsExactly(fixture.targetSchool());

    var courses =
        asActor(
            fixture.account(),
            () ->
                sharing.updateCourses(
                    fixture.teacher(),
                    fixture.targetSchool(),
                    new TeacherSharing.UpdateCourses(
                        UUID.randomUUID(), 0L, List.of(fixture.targetCurriculum()))));
    assertThat(courses.curriculumIds()).containsExactly(fixture.targetCurriculum());
    assertThat(courses.shareVersion()).isEqualTo(1L);

    asActor(
        fixture.account(),
        () ->
            organizationCommands.saveCampusDistance(
                new SaveCampusDistance(
                    UUID.randomUUID(), fixture.ownerCampus(), fixture.targetCampus(), 35)));
    var matrix =
        asActor(
            fixture.account(),
            () -> organizationQueries.campusDistanceMatrix(fixture.ownerSchool()));
    assertThat(matrix.campuses())
        .extracting(campus -> campus.schoolId())
        .contains(fixture.ownerSchool(), fixture.targetSchool());
    assertThat(matrix.entries()).anySatisfy(entry -> assertThat(entry.minutes()).isEqualTo(35));

    var revokePreview =
        asActor(
            fixture.account(),
            () ->
                sharing.preview(
                    fixture.teacher(),
                    fixture.targetSchool(),
                    TeacherSharing.Operation.REVOKE,
                    0L));
    assertThat(revokePreview.blockers()).isEmpty();
    asActor(
        fixture.account(),
        () ->
            sharing.change(
                new TeacherSharing.Change(
                    UUID.randomUUID(),
                    fixture.teacher(),
                    0,
                    fixture.targetSchool(),
                    TeacherSharing.Operation.REVOKE)));
    assertThat(asActor(fixture.account(), () -> sharing.teacherShares(fixture.teacher())).schools())
        .isEmpty();
  }

  @Test
  void futureTargetSchoolLessonsBlockCourseRemovalAndShareRevocation() throws Exception {
    var fixture = fixture();
    update(
        "update organization.unit set teacher_course_check=true where id=?",
        fixture.targetSchool());
    addLesson(
        fixture,
        fixture.targetSchool(),
        fixture.targetCurriculum(),
        LocalDate.now().plusDays(5),
        LocalTime.of(9, 0));
    asActor(fixture.account(), () -> sharing.change(share(fixture)));
    asActor(
        fixture.account(),
        () ->
            sharing.updateCourses(
                fixture.teacher(),
                fixture.targetSchool(),
                new TeacherSharing.UpdateCourses(
                    UUID.randomUUID(), 0L, List.of(fixture.targetCurriculum()))));

    assertThatThrownBy(
            () ->
                asActor(
                    fixture.account(),
                    () ->
                        sharing.updateCourses(
                            fixture.teacher(),
                            fixture.targetSchool(),
                            new TeacherSharing.UpdateCourses(UUID.randomUUID(), 1L, List.of()))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessageContaining("TEACHER_SHARED_COURSE_HAS_FUTURE_LESSONS");
    var preview =
        asActor(
            fixture.account(),
            () ->
                sharing.preview(
                    fixture.teacher(),
                    fixture.targetSchool(),
                    TeacherSharing.Operation.REVOKE,
                    0L));
    assertThat(preview.blockers())
        .singleElement()
        .satisfies(blocker -> assertThat(blocker.count()).isEqualTo(1));
    assertThatThrownBy(
            () ->
                asActor(
                    fixture.account(),
                    () ->
                        sharing.change(
                            new TeacherSharing.Change(
                                UUID.randomUUID(),
                                fixture.teacher(),
                                0,
                                fixture.targetSchool(),
                                TeacherSharing.Operation.REVOKE))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessageContaining("TEACHER_SHARE_HAS_FUTURE_LESSONS");
  }

  @Test
  void crossSchoolTeacherConflictsHideOtherSchoolLessonAndClassIdentity() throws Exception {
    var fixture = fixture();
    var date = LocalDate.now().plusDays(2);
    addLesson(fixture, fixture.ownerSchool(), fixture.ownerCurriculum(), date, LocalTime.of(9, 0));
    addLesson(
        fixture, fixture.targetSchool(), fixture.targetCurriculum(), date, LocalTime.of(9, 0));
    asActor(fixture.account(), () -> sharing.change(share(fixture)));
    UUID targetLesson = countLatestTargetLesson(fixture, date);

    var conflicts = asActor(fixture.account(), () -> teachingQueries.lessonConflicts(targetLesson));
    assertThat(conflicts)
        .filteredOn(item -> "TEACHER_CLASH".equals(item.type()))
        .anySatisfy(this::assertCrossSchoolConflictIsPrivate);

    var schoolConflicts =
        asActor(
            fixture.account(),
            () ->
                teachingQueries.schoolConflicts(
                    fixture.targetSchool(),
                    date.toString(),
                    date.toString(),
                    "TEACHER_CLASH",
                    null,
                    null,
                    null,
                    null));
    assertThat(schoolConflicts).anySatisfy(this::assertCrossSchoolConflictIsPrivate);
  }

  @Test
  void targetSchoolSchedulingAcceptsSharedTeacherAndDetectsOwnerSchoolConflict() throws Exception {
    var fixture = fixture();
    update(
        "update organization.unit set teacher_course_check=true where id=?",
        fixture.targetSchool());
    asActor(fixture.account(), () -> sharing.change(share(fixture)));
    asActor(
        fixture.account(),
        () ->
            sharing.updateCourses(
                fixture.teacher(),
                fixture.targetSchool(),
                new TeacherSharing.UpdateCourses(
                    UUID.randomUUID(), 0L, List.of(fixture.targetCurriculum()))));

    var date = LocalDate.now().plusDays(8);
    addLesson(fixture, fixture.ownerSchool(), fixture.ownerCurriculum(), date, LocalTime.of(9, 0));
    var targetClassView =
        asActor(
            fixture.account(),
            () ->
                teachingCommands.createClass(
                    new CreateClass(
                        UUID.randomUUID(),
                        fixture.targetSchool(),
                        fixture.targetCurriculum(),
                        "共享教师排课班级")));
    activateTestClass(targetClassView.id());
    var targetClass = targetClassView.id();

    var fixedTeacherPreview =
        asActor(
            fixture.account(),
            () ->
                scheduling.preview(
                    targetClass,
                    new ScheduleRule(
                        date.toString(),
                        date.toString(),
                        List.of(date.getDayOfWeek().getValue()),
                        "09:00",
                        "10:00",
                        "1.00",
                        null,
                        null,
                        "目标校课程",
                        fixture.teacher(),
                        null)));
    assertThat(fixedTeacherPreview.teacherName()).isEqualTo("跨校教师");
    assertThat(fixedTeacherPreview.slots())
        .singleElement()
        .satisfies(
            slot -> {
              assertThat(slot.available()).isFalse();
              assertThat(slot.reason()).isEqualTo("TEACHER_CLASH");
            });

    var autoAssignedPreview =
        asActor(
            fixture.account(),
            () ->
                scheduling.preview(
                    targetClass,
                    new ScheduleRule(
                        date.toString(),
                        date.toString(),
                        List.of(date.getDayOfWeek().getValue()),
                        "09:00",
                        "10:00",
                        "1.00",
                        null,
                        "临时教室",
                        "目标校课程",
                        null,
                        null,
                        true)));
    assertThat(autoAssignedPreview.teacherName()).isEqualTo("跨校教师");
    assertThat(autoAssignedPreview.slots())
        .singleElement()
        .satisfies(slot -> assertThat(slot.reason()).isEqualTo("TEACHER_CLASH"));
  }

  UUID countLatestTargetLesson(Fixture fixture, LocalDate date) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select l.id from teaching.lesson l join teaching.class c on c.id=l.class_id"
                    + " where c.school_id=? and l.teacher_id=? and l.lesson_date=?")) {
      statement.setObject(1, fixture.targetSchool());
      statement.setObject(2, fixture.teacher());
      statement.setObject(3, date);
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getObject(1, UUID.class);
      }
    }
  }

  void assertCrossSchoolConflictIsPrivate(LessonConflict item) {
    assertThat(item.message()).contains("另一所学校");
    assertThat(item.otherLessonId()).isNull();
    assertThat(item.otherClassName()).isNull();
    assertThat(item.otherLessonDate()).isNull();
    assertThat(item.otherStartsAt()).isNull();
  }

  void assertCrossSchoolConflictIsPrivate(SchoolConflict item) {
    assertThat(item.message()).contains("另一所学校");
    assertThat(item.otherLessonId()).isNull();
    assertThat(item.otherClassName()).isNull();
    assertThat(item.otherLessonDate()).isNull();
    assertThat(item.otherStartsAt()).isNull();
  }
}
