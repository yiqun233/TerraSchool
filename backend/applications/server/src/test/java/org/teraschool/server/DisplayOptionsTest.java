package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.archive.api.CreateStudent;
import org.teraschool.archive.api.StudentCommands;
import org.teraschool.archive.api.StudentContactInput;
import org.teraschool.archive.api.StudentQueries;
import org.teraschool.enrollment.api.CreateEnrollment;
import org.teraschool.enrollment.api.CustomQuotes;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.identity.api.AuthorizationConflict;
import org.teraschool.identity.api.DisplayOptions;

/** A25-01 管理员界面与业务选项：五个开关按学校保存、角色覆盖优先，并在学员编号、跨校区报名、家长手机号、 工作台模块与移动端入口五个真实生效点验证，同时覆盖幂等、版本冲突与权限拒绝。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DisplayOptionsTest {
  static final UUID TENANT = UUID.randomUUID(),
      S_DEFAULT = UUID.randomUUID(),
      S_SCHOOL = UUID.randomUUID(),
      S_ROLE = UUID.randomUUID(),
      S_STUDENT_NO = UUID.randomUUID(),
      S_PHONE = UUID.randomUUID(),
      S_CROSS = UUID.randomUUID(),
      S_WORKBENCH = UUID.randomUUID(),
      CROSS_A = UUID.randomUUID(),
      CROSS_B = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      READONLY = UUID.randomUUID(),
      PLAIN = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      ROLE_OVERRIDE = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      CROSS_STUDENT = UUID.randomUUID();

  static final List<UUID> SCHOOLS =
      List.of(S_DEFAULT, S_SCHOOL, S_ROLE, S_STUDENT_NO, S_PHONE, S_CROSS, S_WORKBENCH);

  @Autowired DisplayOptions options;
  @Autowired StudentCommands students;
  @Autowired StudentQueries queries;
  @Autowired CustomQuotes quotes;
  @Autowired EnrollmentCommands enrollments;
  @Autowired WorkbenchService workbench;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "选项机构");
    for (var school : SCHOOLS)
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          school,
          TENANT,
          school,
          "选项学校" + school.toString().substring(0, 4));
    for (var campus : new UUID[][] {{CROSS_A, S_CROSS}, {CROSS_B, S_CROSS}})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS',?)",
          campus[0],
          TENANT,
          campus[1],
          "跨校校区" + campus[0].toString().substring(0, 4));
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var pair :
        Map.of(
                ADMIN,
                "options-admin",
                READONLY,
                "options-readonly",
                PLAIN,
                "options-plain",
                OPS,
                "options-ops")
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          pair.getKey(),
          TENANT,
          pair.getValue(),
          encoder.encode("p" + UUID.randomUUID()));
    for (var school : SCHOOLS)
      for (var action : new String[] {"SETTING_READ", "SETTING_MAINTAIN"})
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
                + " values (?,?,?,?,'ALLOW')",
            TENANT,
            ADMIN,
            school,
            action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'SETTING_READ','ALLOW')",
        TENANT,
        READONLY,
        S_DEFAULT);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'STUDENT_READ','ALLOW')",
        TENANT,
        PLAIN,
        S_DEFAULT);
    for (var school : new UUID[] {S_STUDENT_NO, S_PHONE, S_CROSS})
      for (var action : new String[] {"STUDENT_READ", "STUDENT_MAINTAIN"})
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
                + " values (?,?,?,?,'ALLOW')",
            TENANT,
            OPS,
            school,
            action);
    for (var school : new UUID[] {S_CROSS, S_WORKBENCH})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'ENROLLMENT_READ','ALLOW')",
          TENANT,
          OPS,
          school);
    for (var action : new String[] {"ENROLLMENT_MAINTAIN", "ENROLLMENT_CUSTOM_QUOTE"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          S_CROSS,
          action);
    for (var field : new String[] {"STUDENT_PHONE", "CONTACT_PHONE"})
      update(
          "insert into identity.field_grant(tenant_id,account_id,school_id,field_key,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          S_PHONE,
          field);
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        ROLE_OVERRIDE,
        TENANT,
        "DISPLAY_OVERRIDE_ROLE",
        "首页模块收紧岗位");
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        OPS,
        ROLE_OVERRIDE,
        S_ROLE);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        CURRICULUM,
        TENANT,
        S_CROSS,
        "跨校课程");
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'跨校产品',1)",
        PRODUCT,
        TENANT,
        S_CROSS,
        CURRICULUM);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id)"
            + " values (?,?,?,?,'MALE',?,?)",
        CROSS_STUDENT,
        TENANT,
        "CROSS-0001",
        "跨校学员",
        S_CROSS,
        CROSS_A);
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

  void runAs(UUID account, Runnable work) {
    asActor(
        account,
        () -> {
          work.run();
          return null;
        });
  }

  static long auditEvents(String action, UUID school) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select count(*) from audit.setting_event"
                    + " where tenant_id=? and action=? and school_id=?")) {
      statement.setObject(1, TENANT);
      statement.setString(2, action);
      statement.setObject(3, school);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  DisplayOptions.Choice choice(
      boolean studentNoAuto,
      boolean crossCampus,
      boolean guardianPhone,
      List<String> modules,
      boolean mobileEntry) {
    return new DisplayOptions.Choice(
        studentNoAuto, crossCampus, guardianPhone, modules, mobileEntry);
  }

  DisplayOptions.View saveSchool(
      UUID school, UUID requestId, Long expected, DisplayOptions.Choice choice) {
    return asActor(
        ADMIN,
        () ->
            options.saveSchool(new DisplayOptions.SaveSchool(school, requestId, expected, choice)));
  }

  CreateStudent studentCommand(
      UUID school, String name, String studentNo, StudentContactInput... contacts) {
    return new CreateStudent(
        UUID.randomUUID(),
        school,
        null,
        name,
        null,
        "FEMALE",
        "2015-03-04",
        null,
        null,
        "13900001111",
        null,
        List.of(contacts),
        false,
        studentNo);
  }

  @Test
  void unconfiguredSchoolFallsBackToDefaultsAndChecksPermissions() {
    var effective = options.effective(TENANT, OPS, S_DEFAULT);
    assertThat(effective.source()).isEqualTo("DEFAULT");
    assertThat(effective.version()).isZero();
    assertThat(effective.choice()).isEqualTo(DisplayOptions.Choice.defaults());

    var view = asActor(ADMIN, () -> options.view(S_DEFAULT));
    assertThat(view.schoolVersion()).isNull();
    assertThat(view.effectiveSource()).isEqualTo("DEFAULT");
    assertThat(view.overrides()).isEmpty();
    assertThat(view.roles()).extracting(role -> role.id()).contains(ROLE_OVERRIDE);

    var readOnlyView = asActor(READONLY, () -> options.view(S_DEFAULT));
    assertThat(readOnlyView.effectiveSource()).isEqualTo("DEFAULT");

    assertThatThrownBy(() -> asActor(PLAIN, () -> options.view(S_DEFAULT)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    READONLY,
                    () ->
                        options.saveSchool(
                            new DisplayOptions.SaveSchool(
                                S_DEFAULT,
                                UUID.randomUUID(),
                                null,
                                DisplayOptions.Choice.defaults()))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void savesSchoolOptionsWithIdempotencyVersionAndAudit() throws Exception {
    var first = UUID.randomUUID();
    var choiceA =
        choice(
            false,
            true,
            false,
            List.of(DisplayOptions.TO_AUDIT, DisplayOptions.BATCH_ENTRIES),
            false);
    var saved = saveSchool(S_SCHOOL, first, null, choiceA);
    assertThat(saved.schoolVersion()).isEqualTo(1L);
    assertThat(saved.school().studentNoAuto()).isFalse();
    assertThat(saved.school().guardianPhoneVisible()).isFalse();
    assertThat(saved.school().mobileEntryEnabled()).isFalse();
    assertThat(saved.school().workbenchModules())
        .containsExactly(DisplayOptions.TO_AUDIT, DisplayOptions.BATCH_ENTRIES);
    assertThat(auditEvents("DISPLAY_OPTION_UPDATED", S_SCHOOL)).isEqualTo(1);

    var replay = saveSchool(S_SCHOOL, first, null, choiceA);
    assertThat(replay.schoolVersion()).isEqualTo(1L);
    assertThat(auditEvents("DISPLAY_OPTION_UPDATED", S_SCHOOL)).isEqualTo(1);

    assertThatThrownBy(
            () ->
                saveSchool(
                    S_SCHOOL,
                    first,
                    null,
                    choice(false, true, true, List.of(DisplayOptions.TO_AUDIT), false)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("请求标识已用于不同设置参数");

    assertThatThrownBy(
            () ->
                saveSchool(
                    S_SCHOOL,
                    UUID.randomUUID(),
                    0L,
                    choice(false, true, true, List.of(DisplayOptions.TO_AUDIT), false)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("DISPLAY_OPTION_VERSION_CONFLICT");

    var choiceB = choice(true, true, true, DisplayOptions.MODULES, true);
    var updated = saveSchool(S_SCHOOL, UUID.randomUUID(), 1L, choiceB);
    assertThat(updated.schoolVersion()).isEqualTo(2L);
    assertThat(updated.school()).isEqualTo(DisplayOptions.Choice.defaults());
    assertThat(auditEvents("DISPLAY_OPTION_UPDATED", S_SCHOOL)).isEqualTo(2);
  }

  @Test
  void roleOverrideTakesPrecedenceOverSchoolAndResets() throws Exception {
    saveSchool(S_ROLE, UUID.randomUUID(), null, DisplayOptions.Choice.defaults());
    assertThat(options.effective(TENANT, OPS, S_ROLE).source()).isEqualTo("SCHOOL");
    assertThat(options.effective(TENANT, OPS, S_ROLE).choice().studentNoAuto()).isTrue();

    var roleChoice = choice(false, true, true, List.of(DisplayOptions.TO_COLLECT), false);
    var view =
        asActor(
            ADMIN,
            () ->
                options.saveRole(
                    new DisplayOptions.SaveRole(
                        S_ROLE, ROLE_OVERRIDE, UUID.randomUUID(), null, roleChoice)));
    assertThat(view.overrides()).hasSize(1);
    assertThat(view.overrides().getFirst().roleId()).isEqualTo(ROLE_OVERRIDE);
    assertThat(view.overrides().getFirst().version()).isEqualTo(1L);

    var effective = options.effective(TENANT, OPS, S_ROLE);
    assertThat(effective.source()).isEqualTo("ROLE");
    assertThat(effective.choice().studentNoAuto()).isFalse();
    assertThat(effective.choice().mobileEntryEnabled()).isFalse();
    assertThat(effective.choice().shows(DisplayOptions.TO_COLLECT)).isTrue();
    assertThat(effective.choice().shows(DisplayOptions.TO_AUDIT)).isFalse();
    assertThat(options.effective(TENANT, ADMIN, S_ROLE).source()).isEqualTo("SCHOOL");
    assertThat(options.effective(TENANT, ADMIN, S_ROLE).choice().studentNoAuto()).isTrue();
    assertThat(auditEvents("DISPLAY_OPTION_ROLE_UPDATED", S_ROLE)).isEqualTo(1);

    runAs(ADMIN, () -> options.deleteRole(S_ROLE, ROLE_OVERRIDE));
    assertThat(options.effective(TENANT, OPS, S_ROLE).source()).isEqualTo("SCHOOL");
    assertThat(options.effective(TENANT, OPS, S_ROLE).choice().studentNoAuto()).isTrue();
    assertThat(auditEvents("DISPLAY_OPTION_ROLE_RESET", S_ROLE)).isEqualTo(1);
  }

  @Test
  void studentNumberSwitchControlsManualOrAutomatic() throws Exception {
    saveSchool(
        S_STUDENT_NO,
        UUID.randomUUID(),
        null,
        choice(false, true, true, DisplayOptions.MODULES, true));

    var manual =
        asActor(OPS, () -> students.create(studentCommand(S_STUDENT_NO, "手填编号学员", "MAN-0001")));
    assertThat(manual.profile().studentNo()).isEqualTo("MAN-0001");

    assertThatThrownBy(
            () ->
                asActor(
                    OPS, () -> students.create(studentCommand(S_STUDENT_NO, "重复编号学员", "MAN-0001"))))
        .isInstanceOf(org.teraschool.archive.api.StudentConflict.class)
        .hasMessage("DUPLICATE_STUDENT_NO");

    assertThatThrownBy(
            () -> asActor(OPS, () -> students.create(studentCommand(S_STUDENT_NO, "缺编号学员", null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("学员编号必填");

    saveSchool(
        S_STUDENT_NO,
        UUID.randomUUID(),
        1L,
        choice(true, true, true, DisplayOptions.MODULES, true));

    assertThatThrownBy(
            () ->
                asActor(
                    OPS, () -> students.create(studentCommand(S_STUDENT_NO, "禁止手填学员", "MAN-0002"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("学员编号由系统自动生成，不能手填");

    var automatic =
        asActor(OPS, () -> students.create(studentCommand(S_STUDENT_NO, "自动编号学员", null)));
    assertThat(automatic.profile().studentNo()).isNotBlank();
    assertThat(automatic.profile().studentNo()).isNotEqualTo("MAN-0001");
  }

  @Test
  void guardianPhoneSwitchMasksContactPhoneAfterFieldPermission() throws Exception {
    var contact = new StudentContactInput("家长甲", "MOTHER", "13800001111", null, null, null, true);
    var created =
        asActor(OPS, () -> students.create(studentCommand(S_PHONE, "手机号学员", null, contact)));
    var studentId = created.profile().id();

    var visible = asActor(OPS, () -> queries.detail(studentId));
    assertThat(visible.contacts()).hasSize(1);
    assertThat(visible.contacts().getFirst().phone()).isEqualTo("13800001111");
    assertThat(visible.maskedFields()).doesNotContain("CONTACT_PHONE");

    saveSchool(
        S_PHONE, UUID.randomUUID(), null, choice(true, true, false, DisplayOptions.MODULES, true));

    var masked = asActor(OPS, () -> queries.detail(studentId));
    assertThat(masked.contacts().getFirst().phone()).isEqualTo("138****1111");
    assertThat(masked.maskedFields()).contains("CONTACT_PHONE");
  }

  @Test
  void crossCampusEnrollmentNeedsSwitch() throws Exception {
    saveSchool(
        S_CROSS, UUID.randomUUID(), null, choice(true, false, true, DisplayOptions.MODULES, true));
    var quote =
        asActor(
            OPS,
            () ->
                quotes.create(
                    new CustomQuotes.CreateCustomQuote(
                        UUID.randomUUID(),
                        S_CROSS,
                        CROSS_STUDENT,
                        CURRICULUM,
                        "12",
                        "150.00",
                        "跨校报名")));
    var confirmed =
        asActor(
            OPS,
            () ->
                quotes.confirm(quote.id(), new CustomQuotes.ConfirmCustomQuote(UUID.randomUUID())));
    assertThat(confirmed.status()).isEqualTo("CONFIRMED");

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        enrollments.create(
                            new CreateEnrollment(
                                UUID.randomUUID(),
                                CROSS_STUDENT,
                                null,
                                "2026-03-01",
                                null,
                                CROSS_B,
                                null,
                                quote.id()))))
        .isInstanceOf(org.teraschool.enrollment.api.EnrollmentConflict.class)
        .hasMessage("CROSS_CAMPUS_ENROLLMENT_DISABLED");

    saveSchool(
        S_CROSS, UUID.randomUUID(), 1L, choice(true, true, true, DisplayOptions.MODULES, true));

    var enrollment =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(
                        UUID.randomUUID(),
                        CROSS_STUDENT,
                        null,
                        "2026-03-01",
                        null,
                        CROSS_B,
                        null,
                        quote.id())));
    assertThat(enrollment.campusId()).isEqualTo(CROSS_B);
  }

  @Test
  void workbenchRespectsModulesBatchEntriesAndMobileEntry() throws Exception {
    saveSchool(
        S_WORKBENCH,
        UUID.randomUUID(),
        null,
        choice(true, true, true, List.of(DisplayOptions.TO_AUDIT), false));

    var view = asActor(OPS, () -> workbench.view(S_WORKBENCH));
    assertThat(view.sections()).hasSize(4);
    var auditSection =
        view.sections().stream()
            .filter(section -> section.kind().equals(DisplayOptions.TO_AUDIT))
            .findFirst()
            .orElseThrow();
    assertThat(auditSection.visible()).isTrue();
    for (var section : view.sections()) {
      if (section.kind().equals(DisplayOptions.TO_AUDIT)) continue;
      assertThat(section.visible()).isFalse();
      assertThat(section.reason()).isEqualTo("管理员已隐藏该模块");
    }
    assertThat(view.batchEntries()).isEmpty();
    assertThat(view.mobileEntry().enabled()).isFalse();
    assertThat(view.mobileEntry().portalPath()).isEqualTo("/portal/timetable");
    assertThat(view.mobileEntry().reason()).isEqualTo("管理员已关闭移动端入口");

    saveSchool(
        S_WORKBENCH, UUID.randomUUID(), 1L, choice(true, true, true, DisplayOptions.MODULES, true));
    var reopened = asActor(OPS, () -> workbench.view(S_WORKBENCH));
    assertThat(reopened.mobileEntry().enabled()).isTrue();
    assertThat(reopened.mobileEntry().reason()).isNull();
    assertThat(reopened.batchEntries()).hasSize(3);
    assertThat(
            reopened.sections().stream()
                .filter(section -> section.kind().equals(DisplayOptions.TO_AUDIT))
                .findFirst()
                .orElseThrow()
                .visible())
        .isTrue();
  }
}
