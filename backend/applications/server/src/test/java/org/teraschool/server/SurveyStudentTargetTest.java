package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import java.sql.PreparedStatement;
import java.time.OffsetDateTime;
import java.time.ZoneId;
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
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.Survey;
import org.teraschool.organization.api.SurveyCommands;
import org.teraschool.organization.api.SurveyCommands.AnswerInput;
import org.teraschool.organization.api.SurveyCommands.QuestionInput;
import org.teraschool.organization.api.SurveyCommands.SurveyCreate;
import org.teraschool.organization.api.SurveyCommands.SurveyPublishCreate;
import org.teraschool.organization.api.SurveyCommands.SurveyResponseSubmit;
import org.teraschool.organization.api.SurveyOption;
import org.teraschool.organization.api.SurveyPublishRecipient;
import org.teraschool.organization.api.SurveyPublishView;
import org.teraschool.organization.api.SurveyQueries;

/** 问卷按学员名单下发与回收：名单下发幂等、名单校验与权限、学员本人/家长作答计入回收、未答清单、 匿名问卷不记录作答人、非名单下发没有回收名单。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SurveyStudentTargetTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      MAINTAINER = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID(),
      STUDENT_ONE = UUID.randomUUID(),
      STUDENT_TWO = UUID.randomUUID(),
      STUDENT_THREE = UUID.randomUUID(),
      OTHER_STUDENT = UUID.randomUUID(),
      ACCOUNT_ONE = UUID.randomUUID(),
      ACCOUNT_TWO = UUID.randomUUID(),
      ACCOUNT_THREE = UUID.randomUUID(),
      GUARDIAN = UUID.randomUUID(),
      GUARDIAN_ACCOUNT = UUID.randomUUID();
  static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");

  @Autowired SurveyCommands commands;
  @Autowired SurveyQueries queries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'问卷名单机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?),(?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "名单学校",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL,
        "名单外校");
    for (var account :
        List.of(ADMIN, MAINTAINER, READER, NOBODY, ACCOUNT_ONE, ACCOUNT_TWO, ACCOUNT_THREE))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,'unused')",
          account,
          TENANT,
          "survey-target-" + account);
    update(
        "update identity.account set account_kind='STUDENT',password_change_required=false"
            + " where id in (?,?,?)",
        ACCOUNT_ONE,
        ACCOUNT_TWO,
        ACCOUNT_THREE);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,account_kind,password_change_required)"
            + " values (?,?,?,'unused','GUARDIAN',false)",
        GUARDIAN_ACCOUNT,
        TENANT,
        "survey-target-guardian-" + GUARDIAN_ACCOUNT);
    for (var action : List.of("SURVEY_READ", "SURVEY_MAINTAIN", "SURVEY_STUDENT_TARGET"))
      grant(ADMIN, SCHOOL, action);
    for (var action : List.of("SURVEY_READ", "SURVEY_MAINTAIN")) grant(MAINTAINER, SCHOOL, action);
    grant(READER, SCHOOL, "SURVEY_READ");
    employee(ADMIN, SCHOOL, "名单问卷管理员");
    employee(MAINTAINER, SCHOOL, "名单问卷维护员");
    employee(READER, SCHOOL, "名单问卷查看员");
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id)"
            + " values (?,?,?,?,'UNKNOWN',?),(?,?,?,?,'UNKNOWN',?),(?,?,?,?,'UNKNOWN',?),(?,?,?,?,'UNKNOWN',?)",
        STUDENT_ONE,
        TENANT,
        "SST-01",
        "名单学员甲",
        SCHOOL,
        STUDENT_TWO,
        TENANT,
        "SST-02",
        "名单学员乙",
        SCHOOL,
        STUDENT_THREE,
        TENANT,
        "SST-03",
        "名单学员丙",
        SCHOOL,
        OTHER_STUDENT,
        TENANT,
        "SST-09",
        "外校学员",
        OTHER_SCHOOL);
    bindStudent(ACCOUNT_ONE, STUDENT_ONE, "SST-01");
    bindStudent(ACCOUNT_TWO, STUDENT_TWO, "SST-02");
    bindStudent(ACCOUNT_THREE, STUDENT_THREE, "SST-03");
    update(
        "insert into archive.guardian(id,tenant_id,school_id,name,relation,phone,account_id,login,request_id,fingerprint)"
            + " values (?,?,?,'学员乙家长','MOTHER','13800000002',?,?,?,'seed')",
        GUARDIAN,
        TENANT,
        SCHOOL,
        GUARDIAN_ACCOUNT,
        "survey-target-guardian-" + GUARDIAN_ACCOUNT,
        UUID.randomUUID());
    update(
        "insert into archive.guardian_student(id,tenant_id,guardian_id,student_id,is_primary,bound_by,request_id,fingerprint)"
            + " values (?,?,?,?,true,?,?,'seed')",
        UUID.randomUUID(),
        TENANT,
        GUARDIAN,
        STUDENT_TWO,
        ADMIN,
        UUID.randomUUID());
  }

  @Test
  void publishToStudentListIsCountedAndReplaySafe() throws Exception {
    var survey = createSurvey("名单下发");
    var requestId = UUID.randomUUID();
    var opens = openFrom();
    var closes = openTo();
    var command =
        new SurveyPublishCreate(
            requestId,
            survey.id(),
            "STUDENTS",
            null,
            opens,
            closes,
            false,
            List.of(STUDENT_ONE, STUDENT_TWO));
    var publish = asActor(ADMIN, () -> commands.publish(command));
    assertThat(publish.targetType()).isEqualTo("STUDENTS");
    assertThat(publish.classId()).isNull();
    assertThat(publish.studentCount()).isEqualTo(2);
    assertThat(publish.status()).isEqualTo("OPEN");

    var replay = asActor(ADMIN, () -> commands.publish(command));
    assertThat(replay.id()).isEqualTo(publish.id());
    assertThat(replay.studentCount()).isEqualTo(2);
    assertThat(
            adminInt(
                "select count(*)::integer from organization.survey_publish_student where tenant_id=? and publish_id=?",
                TENANT,
                publish.id()))
        .isEqualTo(2);

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        commands.publish(
                            new SurveyPublishCreate(
                                requestId,
                                survey.id(),
                                "STUDENTS",
                                null,
                                opens,
                                closes,
                                false,
                                List.of(STUDENT_ONE)))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    var recipients = asActor(ADMIN, () -> queries.recipients(publish.id()));
    assertThat(recipients.targetType()).isEqualTo("STUDENTS");
    assertThat(recipients.anonymous()).isFalse();
    assertThat(recipients.studentCount()).isEqualTo(2);
    assertThat(recipients.answeredCount()).isZero();
    assertThat(recipients.responseCount()).isZero();
    assertThat(recipients.students())
        .extracting(SurveyPublishRecipient.StudentState::studentNo)
        .containsExactly("SST-01", "SST-02");
    assertThat(recipients.students())
        .allMatch(state -> "UNANSWERED".equals(state.answerState()) && state.answeredAt() == null);
  }

  @Test
  void publishRejectsInvalidStudentList() {
    var survey = createSurvey("名单校验");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        commands.publish(
                            new SurveyPublishCreate(
                                UUID.randomUUID(),
                                survey.id(),
                                "STUDENTS",
                                null,
                                openFrom(),
                                openTo(),
                                false,
                                List.of()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("按学员名单下发时必须至少选择一名学员");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        commands.publish(
                            new SurveyPublishCreate(
                                UUID.randomUUID(),
                                survey.id(),
                                "STUDENTS",
                                null,
                                openFrom(),
                                openTo(),
                                false,
                                List.of(STUDENT_ONE, OTHER_STUDENT)))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("名单中有学员不属于该学校或已停用，请重新选择");
  }

  @Test
  void publishToStudentListRequiresStudentTargetPermission() {
    var survey = createSurvey("名单权限");
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        commands.publish(
                            new SurveyPublishCreate(
                                UUID.randomUUID(),
                                survey.id(),
                                "STUDENTS",
                                null,
                                openFrom(),
                                openTo(),
                                false,
                                List.of(STUDENT_ONE)))))
        .isInstanceOf(AccessDeniedException.class);
    var publish = publishStudents(survey, List.of(STUDENT_ONE), false);
    assertThatThrownBy(() -> asActor(NOBODY, () -> queries.recipients(publish.id())))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void recipientsCountStudentAndGuardianAnswers() {
    var survey = createSurvey("名单回收");
    var publish = publishStudents(survey, List.of(STUDENT_ONE, STUDENT_TWO), false);
    var questionId = survey.questions().getFirst().id();
    asActor(
        ACCOUNT_ONE,
        () ->
            commands.submit(
                new SurveyResponseSubmit(
                    UUID.randomUUID(), publish.id(), List.of(answer(questionId, "A")))));
    asActor(
        GUARDIAN_ACCOUNT,
        () ->
            commands.submit(
                new SurveyResponseSubmit(
                    UUID.randomUUID(), publish.id(), List.of(answer(questionId, "B")))));
    assertThatThrownBy(
            () ->
                asActor(
                    ACCOUNT_THREE,
                    () ->
                        commands.submit(
                            new SurveyResponseSubmit(
                                UUID.randomUUID(),
                                publish.id(),
                                List.of(answer(questionId, "A"))))))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessage("该问卷只对名单内的学员或家长开放");

    var recipients = asActor(ADMIN, () -> queries.recipients(publish.id()));
    assertThat(recipients.responseCount()).isEqualTo(2);
    assertThat(recipients.answeredCount()).isEqualTo(2);
    assertThat(recipients.students())
        .extracting(SurveyPublishRecipient.StudentState::answerState)
        .containsExactly("ANSWERED", "ANSWERED");
    assertThat(recipients.students()).allMatch(state -> state.answeredAt() != null);

    assertThatThrownBy(
            () ->
                asActor(
                    ACCOUNT_ONE,
                    () ->
                        commands.submit(
                            new SurveyResponseSubmit(
                                UUID.randomUUID(),
                                publish.id(),
                                List.of(answer(questionId, "A"))))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SURVEY_RESPONSE_DUPLICATE");
  }

  @Test
  void anonymousPublishDoesNotAttributeAnswers() {
    var survey = createSurvey("名单匿名");
    var publish = publishStudents(survey, List.of(STUDENT_ONE, STUDENT_TWO), true);
    var questionId = survey.questions().getFirst().id();
    asActor(
        ACCOUNT_ONE,
        () ->
            commands.submit(
                new SurveyResponseSubmit(
                    UUID.randomUUID(), publish.id(), List.of(answer(questionId, "A")))));
    assertThat(asActor(ACCOUNT_ONE, () -> queries.form(publish.id())).submitted()).isTrue();

    var recipients = asActor(ADMIN, () -> queries.recipients(publish.id()));
    assertThat(recipients.anonymous()).isTrue();
    assertThat(recipients.responseCount()).isEqualTo(1);
    assertThat(recipients.answeredCount()).isZero();
    assertThat(recipients.students())
        .extracting(SurveyPublishRecipient.StudentState::answerState)
        .containsExactly("ANONYMOUS_UNTRACKED", "ANONYMOUS_UNTRACKED");
    assertThat(recipients.students()).allMatch(state -> state.answeredAt() == null);
  }

  @Test
  void nonStudentTargetHasNoRecipientList() {
    var survey = createSurvey("全校下发");
    var publish =
        asActor(
            ADMIN,
            () ->
                commands.publish(
                    new SurveyPublishCreate(
                        UUID.randomUUID(),
                        survey.id(),
                        "SCHOOL",
                        null,
                        openFrom(),
                        openTo(),
                        false,
                        List.of())));
    assertThat(publish.studentCount()).isZero();
    assertThatThrownBy(() -> asActor(ADMIN, () -> queries.recipients(publish.id())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("只有按学员名单下发的问卷才有回收名单");
  }

  private Survey createSurvey(String prefix) {
    var name = prefix + "-" + UUID.randomUUID();
    return asActor(
        ADMIN,
        () ->
            commands.create(
                new SurveyCreate(
                    UUID.randomUUID(),
                    SCHOOL,
                    name,
                    null,
                    List.of(
                        new QuestionInput(
                            "SINGLE",
                            "课程满意度",
                            true,
                            true,
                            List.of(new SurveyOption("A", "满意"), new SurveyOption("B", "一般")))))));
  }

  private SurveyPublishView publishStudents(
      Survey survey, List<UUID> studentIds, boolean anonymous) {
    return asActor(
        ADMIN,
        () ->
            commands.publish(
                new SurveyPublishCreate(
                    UUID.randomUUID(),
                    survey.id(),
                    "STUDENTS",
                    null,
                    openFrom(),
                    openTo(),
                    anonymous,
                    studentIds)));
  }

  private static AnswerInput answer(UUID questionId, String code) {
    return new AnswerInput(questionId, List.of(code), null, null);
  }

  private static OffsetDateTime openFrom() {
    return OffsetDateTime.now(LOCAL_ZONE).minusMinutes(30);
  }

  private static OffsetDateTime openTo() {
    return OffsetDateTime.now(LOCAL_ZONE).plusHours(2);
  }

  private static <T> T asActor(UUID account, Supplier<T> work) {
    var previous = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }

  private static int adminInt(String query, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(query)) {
      bind(statement, args);
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    }
  }

  private static void bind(PreparedStatement statement, Object... args) throws Exception {
    for (var index = 0; index < args.length; index++) statement.setObject(index + 1, args[index]);
  }

  private static void bindStudent(UUID account, UUID student, String login) throws Exception {
    update(
        "insert into archive.student_account(id,tenant_id,student_id,account_id,login,status,bound_by,request_id,fingerprint)"
            + " values (?,?,?,?,?,'ACTIVE',?,?,'seed')",
        UUID.randomUUID(),
        TENANT,
        student,
        account,
        login,
        ADMIN,
        UUID.randomUUID());
  }

  private static void grant(UUID account, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        school,
        action);
  }

  private static void employee(UUID account, UUID school, String name) throws Exception {
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        school,
        name,
        account);
  }
}
