package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import org.teraschool.admissions.api.CampusTrialCourses;
import org.teraschool.admissions.api.CampusTrialCourses.CampusTrialCourseView;
import org.teraschool.admissions.api.CampusTrialCourses.SaveCampusTrialCourses;
import org.teraschool.admissions.api.TrialConflict;

/** 校区可预约试听课程范围：初始为空、集合替换、跨校/不存在/重复课程、非校区、权限与 HTTP 契约。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CampusTrialCoursesTest {
  static final UUID TENANT = UUID.randomUUID();
  static final UUID OTHER_TENANT = UUID.randomUUID();
  static final UUID ADMIN = UUID.randomUUID();
  static final UUID READER = UUID.randomUUID();
  static final UUID OUTSIDER = UUID.randomUUID();
  static final UUID OTHER_TENANT_CAMPUS = UUID.randomUUID();

  @Autowired CampusTrialCourses courses;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?),(?,?)", TENANT, "校区试听机构", OTHER_TENANT, "别家机构");
    for (var user : List.of(ADMIN, READER, OUTSIDER)) {
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,'unused')",
          user,
          TENANT,
          "campus-trial-" + user);
    }
    var otherSchool = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','别家学校')",
        otherSchool,
        OTHER_TENANT,
        otherSchool);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','别家校区')",
        OTHER_TENANT_CAMPUS,
        OTHER_TENANT,
        otherSchool);
  }

  @Test
  void initialEmptyThenSaveTwoAndReadSelected() throws Exception {
    var school = newSchool();
    var campus = newCampus(school, true);
    var active = newCourse(school, "试听甲", "ACTIVE");
    var inactive = newCourse(school, "试听乙", "INACTIVE");

    var before = as(ADMIN, () -> courses.list(campus));
    assertThat(before.campusId()).isEqualTo(campus);
    assertThat(before.campusName()).isNotBlank();
    assertThat(before.items())
        .extracting(CampusTrialCourseView::trialCourseId)
        .contains(active, inactive);
    assertThat(before.items()).noneMatch(CampusTrialCourseView::selected);

    var saved =
        as(
            ADMIN,
            () ->
                courses.save(campus, new SaveCampusTrialCourses(List.of(active, inactive))));
    assertThat(saved.items())
        .filteredOn(CampusTrialCourseView::selected)
        .extracting(CampusTrialCourseView::trialCourseId)
        .containsExactlyInAnyOrder(active, inactive);
    assertThat(count("select count(*) from admissions.campus_trial_course where tenant_id=? and campus_id=?", TENANT, campus))
        .isEqualTo(2);
    assertThat(
            count(
                "select count(*) from audit.trial_event where tenant_id=? and school_id=? and action='CAMPUS_TRIAL_COURSES_UPDATED'",
                TENANT,
                school))
        .isEqualTo(1);
  }

  @Test
  void secondSaveReplacesOldAssociationsAndEmptyClears() throws Exception {
    var school = newSchool();
    var campus = newCampus(school, true);
    var first = newCourse(school, "试听一", "ACTIVE");
    var second = newCourse(school, "试听二", "ACTIVE");
    as(ADMIN, () -> courses.save(campus, new SaveCampusTrialCourses(List.of(first, second))));

    var replaced = as(ADMIN, () -> courses.save(campus, new SaveCampusTrialCourses(List.of(second))));
    assertThat(replaced.items())
        .filteredOn(CampusTrialCourseView::selected)
        .extracting(CampusTrialCourseView::trialCourseId)
        .containsExactly(second);
    assertThat(count("select count(*) from admissions.campus_trial_course where tenant_id=? and campus_id=?", TENANT, campus))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from admissions.campus_trial_course where tenant_id=? and campus_id=? and trial_course_id=?",
                TENANT,
                campus,
                first))
        .isZero();

    var cleared = as(ADMIN, () -> courses.save(campus, new SaveCampusTrialCourses(List.of())));
    assertThat(cleared.items()).noneMatch(CampusTrialCourseView::selected);
    assertThat(count("select count(*) from admissions.campus_trial_course where tenant_id=? and campus_id=?", TENANT, campus))
        .isZero();
  }

  @Test
  void rejectsCrossSchoolUnknownAndDuplicateCourseIds() throws Exception {
    var school = newSchool();
    var otherSchool = newSchool();
    var campus = newCampus(school, true);
    var own = newCourse(school, "本校课程", "ACTIVE");
    var foreign = newCourse(otherSchool, "他校课程", "ACTIVE");

    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        courses.save(campus, new SaveCampusTrialCourses(List.of(foreign)))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_COURSE_NOT_FOUND");
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        courses.save(
                            campus,
                            new SaveCampusTrialCourses(List.of(UUID.randomUUID())))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_COURSE_NOT_FOUND");
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        courses.save(campus, new SaveCampusTrialCourses(List.of(own, own)))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("DUPLICATE_TRIAL_COURSE");
    assertThat(count("select count(*) from admissions.campus_trial_course where tenant_id=? and campus_id=?", TENANT, campus))
        .isZero();
  }

  @Test
  void rejectsNonCampusAndInactiveCampus() throws Exception {
    var school = newSchool();
    var campus = newCampus(school, true);
    var department = newDepartment(school);
    var course = newCourse(school, "试听课程", "ACTIVE");

    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        courses.save(department, new SaveCampusTrialCourses(List.of(course)))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("所选组织不是校区");
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        courses.list(school)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("所选组织不是校区");

    var inactiveCampus = newCampus(school, false);
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        courses.save(
                            inactiveCampus,
                            new SaveCampusTrialCourses(List.of(course)))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("CAMPUS_INACTIVE");
    assertThatThrownBy(() -> as(ADMIN, () -> courses.list(inactiveCampus)))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("CAMPUS_INACTIVE");
    assertThat(as(ADMIN, () -> courses.list(campus)).campusId()).isEqualTo(campus);
  }

  @Test
  void requiresTrialReadAndMaintainAndSchoolVisibility() throws Exception {
    var school = newSchool();
    var campus = newCampus(school, true);
    var course = newCourse(school, "只读课程", "ACTIVE");

    assertThat(as(READER, () -> courses.list(campus)).items())
        .extracting(CampusTrialCourseView::trialCourseId)
        .contains(course);
    assertThatThrownBy(
            () ->
                as(
                    READER,
                    () ->
                        courses.save(campus, new SaveCampusTrialCourses(List.of(course)))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> as(OUTSIDER, () -> courses.list(campus)))
        .isInstanceOf(AccessDeniedException.class);

    // 别的租户的校区在 RLS 下不可见，按不存在处理。
    assertThatThrownBy(() -> as(ADMIN, () -> courses.list(OTHER_TENANT_CAMPUS)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        courses.save(
                            OTHER_TENANT_CAMPUS,
                            new SaveCampusTrialCourses(List.of(course)))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void httpReadsNoStoreAndReturnsLatestView() throws Exception {
    var school = newSchool();
    var campus = newCampus(school, true);
    var course = newCourse(school, "接口课程", "ACTIVE");
    var http = new CampusTrialCourseHttp(courses);

    var response = as(ADMIN, () -> http.list(campus));
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().items())
        .extracting(CampusTrialCourseView::trialCourseId)
        .contains(course);

    var saved =
        as(
            ADMIN,
            () -> http.save(campus, new SaveCampusTrialCourses(List.of(course))));
    assertThat(saved.items())
        .filteredOn(CampusTrialCourseView::selected)
        .extracting(CampusTrialCourseView::trialCourseId)
        .containsExactly(course);
  }

  static UUID newSchool() throws Exception {
    var school = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','试听学校')",
        school,
        TENANT,
        school);
    grant(ADMIN, school, "TRIAL_READ");
    grant(ADMIN, school, "TRIAL_MAINTAIN");
    grant(READER, school, "TRIAL_READ");
    return school;
  }

  static void grant(UUID account, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW') on conflict do nothing",
        TENANT,
        account,
        school,
        action);
  }

  static UUID newCampus(UUID school, boolean active) throws Exception {
    var campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,active)"
            + " values (?,?,?,'CAMPUS',?,?)",
        campus,
        TENANT,
        school,
        "试听校区" + campus.toString().substring(0, 4),
        active);
    return campus;
  }

  static UUID newDepartment(UUID school) throws Exception {
    var department = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'DEPARTMENT','试听部门')",
        department,
        TENANT,
        school);
    return department;
  }

  static UUID newCourse(UUID school, String name, String status) throws Exception {
    var course = UUID.randomUUID();
    update(
        "insert into admissions.trial_course"
            + "(id,tenant_id,school_id,name,subject,duration_minutes,capacity,status,version,created_by,request_id,fingerprint)"
            + " values (?,?,?,?,'数学',60,8,?,0,?,?,?)",
        course,
        TENANT,
        school,
        name,
        status,
        ADMIN,
        UUID.randomUUID(),
        "0".repeat(64));
    return course;
  }

  <T> T as(UUID user, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(EngineeringTest.principal(user), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  private long count(String query, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }
}
