package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.organization.api.Survey;
import org.teraschool.organization.api.SurveyCapabilities;
import org.teraschool.organization.api.SurveyCommands;
import org.teraschool.organization.api.SurveyForm;
import org.teraschool.organization.api.SurveyOption;
import org.teraschool.organization.api.SurveyPage;
import org.teraschool.organization.api.SurveyPublishRecipient;
import org.teraschool.organization.api.SurveyPublishView;
import org.teraschool.organization.api.SurveyQueries;
import org.teraschool.organization.api.SurveyQuestion;
import org.teraschool.organization.api.SurveyResult;
import org.teraschool.organization.api.SurveyRow;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 问卷模板、下发、答卷与结果统计。
 *
 * <p>模板按学校维护，题目随版本保存：草稿可改题，下发时固化当前版本，发布后再改题只能新建版本， 历史答卷在提交时写入题目与选项快照，因此改版、改名都不影响已回收的数据。答卷必须登录后提交，
 * 同一发布下每名答卷人只有一份（匿名发布用与发布绑定的匿名标识去重），所有写操作按请求号幂等。
 */
@Service
class SurveyService implements SurveyQueries, SurveyCommands {
  /** 问卷时间统一按学校本地时区展示。 */
  private static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");

  private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final TypeReference<List<SurveyOption>> OPTION_LIST = new TypeReference<>() {};

  private static final TypeReference<List<AnswerSnapshot>> ANSWER_LIST = new TypeReference<>() {};

  private static final Set<String> TYPES = Set.of("SINGLE", "MULTI", "TEXT", "RATING");

  private static final Set<String> STATUSES = Set.of("DRAFT", "PUBLISHED", "ARCHIVED");

  private static final Set<String> TARGETS = Set.of("SCHOOL", "CLASS", "STUDENTS");

  private static final int MAX_QUESTIONS = 50;

  private static final int MAX_TEXT = 2000;

  private static final String SELECT_TEMPLATE =
      "select t.id,t.school_id,t.name,t.description,t.status,t.version,t.revision,"
          + "t.published_at,t.published_by,publisher.name as published_by_name,"
          + "t.created_at,t.updated_at,school.name as school_name"
          + " from organization.survey_template t"
          + " join organization.unit school on school.tenant_id=t.tenant_id and school.id=t.school_id"
          + " left join organization.employee publisher on publisher.tenant_id=t.tenant_id"
          + " and publisher.school_id=t.school_id and publisher.account_id=t.published_by";

  private static final String SELECT_PUBLISH =
      "select p.id,p.survey_id,p.school_id,p.version,p.target_type,p.class_id,"
          + "class_entity.name as class_name,p.opens_at,p.closes_at,p.anonymous,p.status,"
          + "p.link_token,p.closed_at,p.created_at,"
          + "(select count(*)::integer from organization.survey_response r"
          + " where r.tenant_id=p.tenant_id and r.publish_id=p.id) as response_count"
          + ",(select count(*)::integer from organization.survey_publish_student ps"
          + " where ps.tenant_id=p.tenant_id and ps.publish_id=p.id) as student_count"
          + " from organization.survey_publish p"
          + " left join teaching.class class_entity on class_entity.tenant_id=p.tenant_id"
          + " and class_entity.id=p.class_id";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  SurveyService(CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public SurveyCapabilities capabilities() {
    var action = actors.requireAction("SURVEY_READ");
    return tx.execute(
        action.tenantId(),
        () -> {
          schools.lockTenant(action.tenantId());
          var verified = actors.requireActionInTransaction("SURVEY_READ");
          var readable = verified.schools();
          if (readable.isEmpty()) return new SurveyCapabilities(List.of());
          var maintain = actors.requireActionInTransaction("SURVEY_MAINTAIN").schools();
          var marks = String.join(",", java.util.Collections.nCopies(readable.size(), "?"));
          var classes = new HashMap<UUID, List<SurveyCapabilities.ClassOption>>();
          for (var row :
              sql.fetch(
                  "select c.id,c.school_id,c.name,c.status from teaching.class c"
                      + " where c.school_id in ("
                      + marks
                      + ") order by c.name,c.id",
                  readable.toArray())) {
            classes
                .computeIfAbsent(row.get("school_id", UUID.class), key -> new ArrayList<>())
                .add(
                    new SurveyCapabilities.ClassOption(
                        row.get("id", UUID.class),
                        row.get("name", String.class),
                        row.get("status", String.class)));
          }
          var result = new ArrayList<SurveyCapabilities.SchoolOption>();
          for (var row :
              sql.fetch(
                  "select id,name,active from organization.unit where kind='SCHOOL' and id in ("
                      + marks
                      + ") order by name,id",
                  readable.toArray())) {
            var id = row.get("id", UUID.class);
            result.add(
                new SurveyCapabilities.SchoolOption(
                    id,
                    row.get("name", String.class),
                    row.get("active", Boolean.class),
                    maintain.contains(id),
                    classes.getOrDefault(id, List.of())));
          }
          return new SurveyCapabilities(List.copyOf(result));
        });
  }

  @Override
  public SurveyPage list(UUID schoolId, String keyword, String status, int page, int size) {
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页参数无效");
    var statusFilter = status(status);
    var keywordFilter = keyword == null ? null : keyword.strip();
    var action = actors.requireAction("SURVEY_READ");
    if (schoolId != null && !action.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校问卷查看权限");
    return tx.execute(
        action.tenantId(),
        () -> {
          schools.lockTenant(action.tenantId());
          var verified = actors.requireActionInTransaction("SURVEY_READ");
          var readable = verified.schools();
          if (schoolId != null) readable = Set.of(schoolId);
          if (readable.isEmpty()) return new SurveyPage(List.of(), page, size, false);
          var query =
              new StringBuilder(
                  "select t.id,t.school_id,school.name as school_name,t.name,t.status,t.version,"
                      + "t.revision,t.published_at,t.updated_at,"
                      + "(select count(*)::integer from organization.survey_question q"
                      + " where q.tenant_id=t.tenant_id and q.survey_id=t.id and q.version=t.version)"
                      + " as question_count,"
                      + "(select count(*)::integer from organization.survey_publish p"
                      + " where p.tenant_id=t.tenant_id and p.survey_id=t.id) as publish_count,"
                      + "(select count(*)::integer from organization.survey_response r"
                      + " where r.tenant_id=t.tenant_id and r.survey_id=t.id) as response_count"
                      + " from organization.survey_template t"
                      + " join organization.unit school on school.tenant_id=t.tenant_id"
                      + " and school.id=t.school_id"
                      + " where t.school_id in ("
                      + String.join(",", java.util.Collections.nCopies(readable.size(), "?"))
                      + ")");
          var bindings = new ArrayList<Object>();
          bindings.addAll(readable);
          if (statusFilter != null) {
            query.append(" and t.status=?");
            bindings.add(statusFilter);
          }
          if (keywordFilter != null && !keywordFilter.isEmpty()) {
            query.append(" and t.name ilike ?");
            bindings.add("%" + escapeLike(keywordFilter) + "%");
          }
          query.append(" order by t.updated_at desc,t.id limit ? offset ?");
          bindings.add(size + 1);
          bindings.add((long) page * size);
          var rows = sql.fetch(query.toString(), bindings.toArray());
          var items = rows.stream().limit(size).map(this::row).toList();
          return new SurveyPage(items, page, size, rows.size() > size);
        });
  }

  @Override
  public Survey detail(UUID surveyId) {
    if (surveyId == null) throw new IllegalArgumentException("问卷无效");
    var action = actors.requireAction("SURVEY_READ");
    return tx.execute(
        action.tenantId(),
        () -> {
          schools.lockTenant(action.tenantId());
          var verified = actors.requireActionInTransaction("SURVEY_READ");
          return detail(verified, surveyId);
        });
  }

  @Override
  public List<SurveyPublishView> publishes(UUID surveyId) {
    if (surveyId == null) throw new IllegalArgumentException("问卷无效");
    var action = actors.requireAction("SURVEY_READ");
    return tx.execute(
        action.tenantId(),
        () -> {
          schools.lockTenant(action.tenantId());
          var verified = actors.requireActionInTransaction("SURVEY_READ");
          var template = requireReadable(verified, surveyId);
          return sql
              .fetch(
                  SELECT_PUBLISH
                      + " where p.tenant_id=? and p.survey_id=? order by p.created_at desc,p.id",
                  action.tenantId(),
                  template.get("id", UUID.class))
              .stream()
              .map(this::publish)
              .toList();
        });
  }

  @Override
  public SurveyForm form(UUID publishId) {
    if (publishId == null) throw new IllegalArgumentException("问卷链接无效");
    var session = actors.sessionContext();
    var permissions = actors.permissions();
    return tx.execute(
        session.tenantId(),
        () -> {
          var actor = actors.requireIdentityInTransaction();
          var publish = publishRow(actor.tenantId(), publishId);
          if (publish == null) throw new AccessDeniedException("问卷不存在或已停止下发");
          var schoolId = publish.get("school_id", UUID.class);
          var tenantId = actor.tenantId();
          var schoolName =
              sql.fetchOne(
                      "select name from organization.unit where tenant_id=? and id=?",
                      tenantId,
                      schoolId)
                  .get("name", String.class);
          requireVisible(tenantId, publishId, actor, permissions, schoolId, schoolName, publish);
          var surveyId = publish.get("survey_id", UUID.class);
          var version = publish.get("version", Integer.class);
          var survey =
              sql.fetchOne(
                  "select name,description from organization.survey_template"
                      + " where tenant_id=? and id=?",
                  tenantId,
                  surveyId);
          boolean submitted =
              publish.get("anonymous", Boolean.class)
                  ? count(
                          "select count(*)::integer from organization.survey_response"
                              + " where tenant_id=? and publish_id=? and respondent_token=?",
                          tenantId,
                          publishId,
                          anonymousToken(tenantId, publishId, actor.accountId()))
                      > 0
                  : count(
                          "select count(*)::integer from organization.survey_response"
                              + " where tenant_id=? and publish_id=? and respondent_id=?",
                          tenantId,
                          publishId,
                          actor.accountId())
                      > 0;
          return new SurveyForm(
              publishId,
              surveyId,
              survey.get("name", String.class),
              survey.get("description", String.class),
              schoolId,
              schoolName,
              version,
              publish.get("target_type", String.class),
              publish.get("class_id", UUID.class),
              publish.get("class_name", String.class),
              publish.get("opens_at", OffsetDateTime.class),
              publish.get("closes_at", OffsetDateTime.class),
              publish.get("anonymous", Boolean.class),
              publish.get("status", String.class),
              submitted,
              questions(tenantId, surveyId, version));
        });
  }

  @Override
  public SurveyResult summary(UUID publishId) {
    if (publishId == null) throw new IllegalArgumentException("问卷下发无效");
    var action = actors.requireAction("SURVEY_READ");
    return tx.execute(
        action.tenantId(),
        () -> {
          schools.lockTenant(action.tenantId());
          var verified = actors.requireActionInTransaction("SURVEY_READ");
          var publish = requirePublish(verified, publishId);
          var tenantId = verified.tenantId();
          var surveyId = publish.get("survey_id", UUID.class);
          var version = publish.get("version", Integer.class);
          var survey =
              sql.fetchOne(
                  "select name from organization.survey_template where tenant_id=? and id=?",
                  tenantId,
                  surveyId);
          var questions = questions(tenantId, surveyId, version);
          var answers = responses(tenantId, publishId);
          var counts = new HashMap<UUID, Map<String, Integer>>();
          var ratingSum = new HashMap<UUID, long[]>();
          var answered = new HashMap<UUID, Integer>();
          for (var snapshotList : answers) {
            for (var snapshot : snapshotList) {
              answered.merge(snapshot.questionId(), 1, Integer::sum);
              switch (snapshot.type()) {
                case "SINGLE", "MULTI" -> {
                  var target =
                      counts.computeIfAbsent(snapshot.questionId(), key -> new LinkedHashMap<>());
                  if (snapshot.value() != null) target.merge(snapshot.value(), 1, Integer::sum);
                  if (snapshot.values() != null)
                    for (var code : snapshot.values()) target.merge(code, 1, Integer::sum);
                }
                case "RATING" -> {
                  if (snapshot.score() != null) {
                    var target =
                        counts.computeIfAbsent(snapshot.questionId(), key -> new LinkedHashMap<>());
                    target.merge(String.valueOf(snapshot.score()), 1, Integer::sum);
                    var sum = ratingSum.computeIfAbsent(snapshot.questionId(), key -> new long[2]);
                    sum[0] += snapshot.score();
                    sum[1] += 1;
                  }
                }
                default -> {}
              }
            }
          }
          var results = new ArrayList<SurveyResult.QuestionResult>();
          for (var question : questions) {
            var distribution = new ArrayList<SurveyResult.OptionCount>();
            Map<String, Integer> questionCounts = counts.getOrDefault(question.id(), Map.of());
            if (question.type().equals("SINGLE") || question.type().equals("MULTI")) {
              for (var option : question.options())
                distribution.add(
                    new SurveyResult.OptionCount(
                        option.code(),
                        option.label(),
                        questionCounts.getOrDefault(option.code(), 0)));
            } else if (question.type().equals("RATING")) {
              for (var score = 1; score <= 5; score++)
                distribution.add(
                    new SurveyResult.OptionCount(
                        String.valueOf(score),
                        score + " 分",
                        questionCounts.getOrDefault(String.valueOf(score), 0)));
            }
            Double average = null;
            if (question.type().equals("RATING")) {
              var sum = ratingSum.get(question.id());
              if (sum != null && sum[1] > 0) average = Math.round(sum[0] * 100.0 / sum[1]) / 100.0;
            }
            results.add(
                new SurveyResult.QuestionResult(
                    question.id(),
                    question.seq(),
                    question.type(),
                    question.title(),
                    question.required(),
                    answered.getOrDefault(question.id(), 0),
                    average,
                    List.copyOf(distribution)));
          }
          return new SurveyResult(
              publishId,
              surveyId,
              survey.get("name", String.class),
              version,
              publish.get("status", String.class),
              publish.get("target_type", String.class),
              publish.get("class_id", UUID.class),
              publish.get("class_name", String.class),
              publish.get("anonymous", Boolean.class),
              publish.get("opens_at", OffsetDateTime.class),
              publish.get("closes_at", OffsetDateTime.class),
              answers.size(),
              List.copyOf(results));
        });
  }

  @Override
  public SurveyCsv export(UUID publishId) {
    if (publishId == null) throw new IllegalArgumentException("问卷下发无效");

    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var action = actors.requireAction("SURVEY_READ");
      return tx.execute(
          action.tenantId(),
          () -> {
            schools.lockTenant(action.tenantId());
            var verified = actors.requireActionInTransaction("SURVEY_READ");
            var publish = requirePublish(verified, publishId);
            var tenantId = verified.tenantId();
            var surveyId = publish.get("survey_id", UUID.class);
            var version = publish.get("version", Integer.class);
            var schoolId = publish.get("school_id", UUID.class);
            var survey =
                sql.fetchOne(
                    "select name from organization.survey_template where tenant_id=? and id=?",
                    tenantId,
                    surveyId);
            var questions = questions(tenantId, surveyId, version);
            var rows =
                sql.fetch(
                    "select r.id,r.submitted_at,r.answers,a.login from organization.survey_response r"
                        + " left join identity.account a on a.tenant_id=r.tenant_id"
                        + " and a.id=r.respondent_id"
                        + " where r.tenant_id=? and r.publish_id=?"
                        + " order by r.submitted_at,r.id",
                    tenantId,
                    publishId);
            CsvExport.requireComplete(rows.size());
            boolean anonymous = publish.get("anonymous", Boolean.class);
            var csv = new StringBuilder("\uFEFF");
            csv.append(CsvExport.cell("答卷编号"))
                .append(',')
                .append(CsvExport.cell("提交时间"))
                .append(',')
                .append(CsvExport.cell(anonymous ? "答卷人（匿名）" : "答卷人"));
            for (var question : questions)
              csv.append(',').append(CsvExport.cell(question.seq() + ". " + question.title()));
            csv.append('\n');
            for (var row : rows) {
              var answers = JSON.readValue(row.get("answers", JSONB.class).data(), ANSWER_LIST);
              var byQuestion = new HashMap<UUID, AnswerSnapshot>();
              for (var snapshot : answers) byQuestion.put(snapshot.questionId(), snapshot);
              csv.append(CsvExport.cell(row.get("id", UUID.class).toString()))
                  .append(',')
                  .append(CsvExport.cell(time(row.get("submitted_at", OffsetDateTime.class))));
              if (anonymous) csv.append(',').append(CsvExport.cell("匿名"));
              else csv.append(',').append(CsvExport.cell(row.get("login", String.class)));
              for (var question : questions) {
                var snapshot = byQuestion.get(question.id());
                csv.append(',').append(CsvExport.cell(snapshot == null ? "" : snapshot.display()));
              }
              csv.append('\n');
            }
            audit(
                tenantId,
                verified.accountId(),
                schoolId,
                surveyId,
                publishId,
                null,
                null,
                "SURVEY_SUMMARY_EXPORTED",
                "导出问卷结果 " + survey.get("name", String.class) + " v" + version);
            return new SurveyCsv(
                "问卷结果-" + survey.get("name", String.class) + "-v" + version + ".csv",
                csv.toString());
          });
    }
  }

  @Override
  public SurveyPublishRecipient recipients(UUID publishId) {
    if (publishId == null) throw new IllegalArgumentException("问卷下发无效");
    var action = actors.requireAction("SURVEY_READ");
    return tx.execute(
        action.tenantId(),
        () -> {
          schools.lockTenant(action.tenantId());
          var verified = actors.requireActionInTransaction("SURVEY_READ");
          var publish = requirePublish(verified, publishId);
          if (!"STUDENTS".equals(publish.get("target_type", String.class)))
            throw new IllegalArgumentException("只有按学员名单下发的问卷才有回收名单");
          var tenantId = verified.tenantId();
          var surveyId = publish.get("survey_id", UUID.class);
          var survey =
              sql.fetchOne(
                  "select name from organization.survey_template where tenant_id=? and id=?",
                  tenantId,
                  surveyId);
          boolean anonymous = publish.get("anonymous", Boolean.class);
          var answered = new HashMap<UUID, OffsetDateTime>();
          if (!anonymous)
            sql.fetch(
                    "select ps.student_id,r.submitted_at from organization.survey_response r"
                        + " join organization.survey_publish_student ps on ps.tenant_id=r.tenant_id"
                        + " and ps.publish_id=r.publish_id"
                        + " where r.tenant_id=? and r.publish_id=? and (exists ("
                        + "select 1 from archive.student_account b where b.tenant_id=ps.tenant_id"
                        + " and b.student_id=ps.student_id and b.account_id=r.respondent_id"
                        + " and b.status='ACTIVE') or exists (select 1 from archive.guardian_student gs"
                        + " join archive.guardian g on g.tenant_id=gs.tenant_id and g.id=gs.guardian_id"
                        + " where gs.tenant_id=ps.tenant_id and gs.student_id=ps.student_id"
                        + " and gs.unbound_at is null and g.account_id=r.respondent_id"
                        + " and g.status='ACTIVE'))",
                    tenantId,
                    publishId)
                .forEach(
                    row ->
                        answered.put(
                            row.get("student_id", UUID.class),
                            row.get("submitted_at", OffsetDateTime.class)));
          var students = new ArrayList<SurveyPublishRecipient.StudentState>();
          for (var row :
              sql.fetch(
                  "select s.id,s.student_no,s.name from organization.survey_publish_student ps"
                      + " join archive.student s on s.tenant_id=ps.tenant_id"
                      + " and s.id=ps.student_id"
                      + " where ps.tenant_id=? and ps.publish_id=? order by s.student_no,s.id",
                  tenantId,
                  publishId)) {
            var studentId = row.get("id", UUID.class);
            var answeredAt = answered.get(studentId);
            students.add(
                new SurveyPublishRecipient.StudentState(
                    studentId,
                    row.get("student_no", String.class),
                    row.get("name", String.class),
                    anonymous
                        ? "ANONYMOUS_UNTRACKED"
                        : answeredAt == null ? "UNANSWERED" : "ANSWERED",
                    answeredAt));
          }
          var answeredCount =
              (int) students.stream().filter(s -> "ANSWERED".equals(s.answerState())).count();
          return new SurveyPublishRecipient(
              publishId,
              surveyId,
              survey.get("name", String.class),
              publish.get("status", String.class),
              publish.get("target_type", String.class),
              anonymous,
              publish.get("response_count", Integer.class),
              students.size(),
              answeredCount,
              List.copyOf(students));
        });
  }

  @Override
  public Survey create(SurveyCreate command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("请求号无效，请刷新后重试");
    if (command.schoolId() == null) throw new IllegalArgumentException("学校无效");
    var name = name(command.name());
    var description = description(command.description());
    var questions = questions(command.questions());
    var fingerprint =
        fingerprint(
            "CREATE", command.schoolId().toString(), name, description, questionsJson(questions));
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var action = actors.requireAction("SURVEY_MAINTAIN");
      if (!action.schools().contains(command.schoolId()))
        throw new AccessDeniedException("无该学校问卷维护权限");
      return tx.execute(
          action.tenantId(),
          () -> {
            schools.lockTenant(action.tenantId());
            var verified = actors.requireActionInTransaction("SURVEY_MAINTAIN");
            var schoolId = command.schoolId();
            if (!verified.schools().contains(schoolId) || !schools.require(schoolId).active())
              throw new AccessDeniedException("无该学校问卷维护权限或学校已停用");
            advisory(verified, command.requestId());
            var prior = prior(verified, command.requestId());
            if (prior != null) {
              if (!"CREATE".equals(prior.get("kind", String.class))
                  || !fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              return detail(verified, prior.get("survey_id", UUID.class));
            }
            var id = UUID.randomUUID();
            try {
              sql.execute(
                  "insert into organization.survey_template"
                      + "(id,tenant_id,school_id,name,description,status,version,revision,created_by)"
                      + " values (?,?,?,?,?,'DRAFT',1,0,?)",
                  id,
                  verified.tenantId(),
                  schoolId,
                  name,
                  description,
                  verified.accountId());
            } catch (RuntimeException conflict) {
              if (uniqueViolation(conflict)) throw new OrganizationConflict("SURVEY_NAME_CONFLICT");
              throw conflict;
            }
            writeQuestions(verified.tenantId(), id, 1, questions);
            remember(
                verified, command.requestId(), "CREATE", fingerprint, schoolId, id, null, null);
            audit(
                verified.tenantId(),
                verified.accountId(),
                schoolId,
                id,
                null,
                null,
                command.requestId(),
                "SURVEY_CREATED",
                "创建问卷模板 " + name);
            return detail(verified, id);
          });
    }
  }

  @Override
  public Survey update(SurveyUpdate command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("请求号无效，请刷新后重试");
    if (command.surveyId() == null) throw new IllegalArgumentException("问卷无效");
    var name = name(command.name());
    var description = description(command.description());
    var questions = questions(command.questions());
    var fingerprint =
        fingerprint(
            "UPDATE",
            command.surveyId().toString(),
            Long.toString(command.expectedRevision()),
            name,
            description,
            questionsJson(questions));
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var action = actors.requireAction("SURVEY_MAINTAIN");
      return tx.execute(
          action.tenantId(),
          () -> {
            schools.lockTenant(action.tenantId());
            var verified = actors.requireActionInTransaction("SURVEY_MAINTAIN");
            advisory(verified, command.requestId());
            var prior = prior(verified, command.requestId());
            if (prior != null) {
              if (!"UPDATE".equals(prior.get("kind", String.class))
                  || !fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              return detail(verified, prior.get("survey_id", UUID.class));
            }
            var row =
                sql.fetchOne(
                    SELECT_TEMPLATE + " where t.tenant_id=? and t.id=? for update of t",
                    verified.tenantId(),
                    command.surveyId());
            var template = requireMaintainable(verified, row);
            var status = template.get("status", String.class);
            if ("ARCHIVED".equals(status)) throw new OrganizationConflict("SURVEY_ARCHIVED");
            if ("PUBLISHED".equals(status))
              throw new OrganizationConflict("SURVEY_PUBLISHED_IMMUTABLE");
            if (template.get("revision", Long.class) != command.expectedRevision())
              throw new OrganizationConflict("VERSION_CONFLICT");
            var version = template.get("version", Integer.class);
            try {
              var updated =
                  sql.execute(
                      "update organization.survey_template set name=?,description=?,"
                          + "revision=revision+1,updated_at=current_timestamp"
                          + " where tenant_id=? and id=? and revision=?",
                      name,
                      description,
                      verified.tenantId(),
                      command.surveyId(),
                      command.expectedRevision());
              if (updated != 1) throw new OrganizationConflict("VERSION_CONFLICT");
            } catch (RuntimeException conflict) {
              if (uniqueViolation(conflict)) throw new OrganizationConflict("SURVEY_NAME_CONFLICT");
              throw conflict;
            }
            writeQuestions(verified.tenantId(), command.surveyId(), version, questions);
            remember(
                verified,
                command.requestId(),
                "UPDATE",
                fingerprint,
                template.get("school_id", UUID.class),
                command.surveyId(),
                null,
                null);
            audit(
                verified.tenantId(),
                verified.accountId(),
                template.get("school_id", UUID.class),
                command.surveyId(),
                null,
                null,
                command.requestId(),
                "SURVEY_UPDATED",
                "修改问卷草稿 " + name + " v" + version);
            return detail(verified, command.surveyId());
          });
    }
  }

  @Override
  public Survey createVersion(SurveyVersionCreate command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("请求号无效，请刷新后重试");
    if (command.surveyId() == null) throw new IllegalArgumentException("问卷无效");
    var fingerprint = fingerprint("VERSION", command.surveyId().toString());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var action = actors.requireAction("SURVEY_MAINTAIN");
      return tx.execute(
          action.tenantId(),
          () -> {
            schools.lockTenant(action.tenantId());
            var verified = actors.requireActionInTransaction("SURVEY_MAINTAIN");
            advisory(verified, command.requestId());
            var prior = prior(verified, command.requestId());
            if (prior != null) {
              if (!"VERSION".equals(prior.get("kind", String.class))
                  || !fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              return detail(verified, prior.get("survey_id", UUID.class));
            }
            var row =
                sql.fetchOne(
                    SELECT_TEMPLATE + " where t.tenant_id=? and t.id=? for update of t",
                    verified.tenantId(),
                    command.surveyId());
            var template = requireMaintainable(verified, row);
            var status = template.get("status", String.class);
            if ("DRAFT".equals(status)) throw new IllegalArgumentException("草稿可直接改题，无需新建版本");
            if ("ARCHIVED".equals(status)) throw new OrganizationConflict("SURVEY_ARCHIVED");
            var version = template.get("version", Integer.class);
            var next = version + 1;
            var questions = questions(verified.tenantId(), command.surveyId(), version);
            var inputs = new ArrayList<QuestionInput>();
            for (var question : questions)
              inputs.add(
                  new QuestionInput(
                      question.type(),
                      question.title(),
                      question.required(),
                      question.enabled(),
                      question.options()));
            sql.execute(
                "update organization.survey_template set version=?,status='DRAFT',"
                    + "revision=revision+1,updated_at=current_timestamp"
                    + " where tenant_id=? and id=?",
                next,
                verified.tenantId(),
                command.surveyId());
            writeQuestions(verified.tenantId(), command.surveyId(), next, inputs);
            remember(
                verified,
                command.requestId(),
                "VERSION",
                fingerprint,
                template.get("school_id", UUID.class),
                command.surveyId(),
                null,
                null);
            audit(
                verified.tenantId(),
                verified.accountId(),
                template.get("school_id", UUID.class),
                command.surveyId(),
                null,
                null,
                command.requestId(),
                "SURVEY_VERSION_CREATED",
                "新建问卷版本 v" + next);
            return detail(verified, command.surveyId());
          });
    }
  }

  @Override
  public SurveyPublishView publish(SurveyPublishCreate command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("请求号无效，请刷新后重试");
    if (command.surveyId() == null) throw new IllegalArgumentException("问卷无效");
    var target = target(command.targetType());
    var opensAt = command.opensAt();
    var closesAt = command.closesAt();
    if (opensAt == null || closesAt == null) throw new IllegalArgumentException("问卷开放起止时间必填");
    if (!closesAt.isAfter(opensAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
    var classId = "CLASS".equals(target) ? command.classId() : null;
    if ("CLASS".equals(target) && classId == null)
      throw new IllegalArgumentException("下发到班级时必须选择班级");
    if (classId != null && !"CLASS".equals(target))
      throw new IllegalArgumentException("只有下发到班级时才能选择班级");
    var studentIds = "STUDENTS".equals(target) ? students(command.studentIds()) : List.<UUID>of();
    var fingerprint =
        fingerprint(
            "PUBLISH",
            command.surveyId().toString(),
            target,
            classId == null ? "" : classId.toString(),
            opensAt.toInstant().toString(),
            closesAt.toInstant().toString(),
            Boolean.toString(command.anonymous()),
            studentIds.isEmpty() ? "" : studentKey(studentIds));
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var action = actors.requireAction("SURVEY_MAINTAIN");
      return tx.execute(
          action.tenantId(),
          () -> {
            schools.lockTenant(action.tenantId());
            var verified = actors.requireActionInTransaction("SURVEY_MAINTAIN");
            advisory(verified, command.requestId());
            var prior = prior(verified, command.requestId());
            if (prior != null) {
              if (!"PUBLISH".equals(prior.get("kind", String.class))
                  || !fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              return publishView(verified.tenantId(), prior.get("publish_id", UUID.class));
            }
            var row =
                sql.fetchOne(
                    SELECT_TEMPLATE + " where t.tenant_id=? and t.id=? for update of t",
                    verified.tenantId(),
                    command.surveyId());
            var template = requireMaintainable(verified, row);
            var status = template.get("status", String.class);
            if ("ARCHIVED".equals(status)) throw new OrganizationConflict("SURVEY_ARCHIVED");
            var schoolId = template.get("school_id", UUID.class);
            var version = template.get("version", Integer.class);
            if (classId != null) {
              var classRow =
                  sql.fetchOne(
                      "select id from teaching.class where tenant_id=? and school_id=? and id=?",
                      verified.tenantId(),
                      schoolId,
                      classId);
              if (classRow == null) throw new IllegalArgumentException("班级不属于该学校，请重新选择");
            }
            if ("STUDENTS".equals(target)) {
              actors.requireActionInTransaction("SURVEY_STUDENT_TARGET");
              var matched =
                  count(
                      "select count(*)::integer from archive.student s"
                          + " where s.tenant_id=? and s.school_id=? and s.status='ACTIVE'"
                          + " and s.merged_into_id is null and s.id = any(cast(? as uuid[]))",
                      verified.tenantId(),
                      schoolId,
                      (Object) studentIds.toArray(UUID[]::new));
              if (matched != studentIds.size())
                throw new IllegalArgumentException("名单中有学员不属于该学校或已停用，请重新选择");
            }
            if (questions(verified.tenantId(), command.surveyId(), version).isEmpty())
              throw new IllegalArgumentException("问卷没有题目，不能下发");
            if ("DRAFT".equals(status)) {
              sql.execute(
                  "update organization.survey_template set status='PUBLISHED',"
                      + "published_at=?::timestamptz,published_by=?,updated_at=current_timestamp"
                      + " where tenant_id=? and id=?",
                  OffsetDateTime.now(LOCAL_ZONE),
                  verified.accountId(),
                  verified.tenantId(),
                  command.surveyId());
              audit(
                  verified.tenantId(),
                  verified.accountId(),
                  schoolId,
                  command.surveyId(),
                  null,
                  null,
                  command.requestId(),
                  "SURVEY_PUBLISHED",
                  "发布问卷模板 v" + version + "：" + template.get("name", String.class));
            }
            var publishId = UUID.randomUUID();
            sql.execute(
                "insert into organization.survey_publish"
                    + "(id,tenant_id,survey_id,school_id,version,target_type,class_id,opens_at,"
                    + "closes_at,anonymous,status,link_token,created_by)"
                    + " values (?,?,?,?,?,?,?,?::timestamptz,?::timestamptz,?,'OPEN',?,?)",
                publishId,
                verified.tenantId(),
                command.surveyId(),
                schoolId,
                version,
                target,
                classId,
                opensAt,
                closesAt,
                command.anonymous(),
                token(),
                verified.accountId());
            for (var studentId : studentIds)
              sql.execute(
                  "insert into organization.survey_publish_student"
                      + "(tenant_id,publish_id,student_id) values (?,?,?)",
                  verified.tenantId(),
                  publishId,
                  studentId);
            remember(
                verified,
                command.requestId(),
                "PUBLISH",
                fingerprint,
                schoolId,
                command.surveyId(),
                publishId,
                null);
            audit(
                verified.tenantId(),
                verified.accountId(),
                schoolId,
                command.surveyId(),
                publishId,
                null,
                command.requestId(),
                "SURVEY_PUBLISH_OPENED",
                "下发问卷 v" + version + "到" + targetLabel(target, studentIds.size()));
            return publishView(verified.tenantId(), publishId);
          });
    }
  }

  @Override
  public SurveyPublishView close(SurveyPublishClose command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("请求号无效，请刷新后重试");
    if (command.publishId() == null) throw new IllegalArgumentException("问卷下发无效");
    var fingerprint = fingerprint("CLOSE", command.publishId().toString());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var action = actors.requireAction("SURVEY_MAINTAIN");
      return tx.execute(
          action.tenantId(),
          () -> {
            schools.lockTenant(action.tenantId());
            var verified = actors.requireActionInTransaction("SURVEY_MAINTAIN");
            advisory(verified, command.requestId());
            var prior = prior(verified, command.requestId());
            if (prior != null) {
              if (!"CLOSE".equals(prior.get("kind", String.class))
                  || !fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              return publishView(verified.tenantId(), prior.get("publish_id", UUID.class));
            }
            var row =
                sql.fetchOne(
                    SELECT_PUBLISH + " where p.tenant_id=? and p.id=? for update of p",
                    verified.tenantId(),
                    command.publishId());
            var publish = requireMaintainablePublish(verified, row);
            if ("OPEN".equals(publish.get("status", String.class))) {
              sql.execute(
                  "update organization.survey_publish set status='CLOSED',closed_at=?::timestamptz"
                      + " where tenant_id=? and id=?",
                  OffsetDateTime.now(LOCAL_ZONE),
                  verified.tenantId(),
                  command.publishId());
              audit(
                  verified.tenantId(),
                  verified.accountId(),
                  publish.get("school_id", UUID.class),
                  publish.get("survey_id", UUID.class),
                  command.publishId(),
                  null,
                  command.requestId(),
                  "SURVEY_PUBLISH_CLOSED",
                  "关闭问卷发布");
            }
            remember(
                verified,
                command.requestId(),
                "CLOSE",
                fingerprint,
                publish.get("school_id", UUID.class),
                publish.get("survey_id", UUID.class),
                command.publishId(),
                null);
            return publishView(verified.tenantId(), command.publishId());
          });
    }
  }

  @Override
  public Survey archive(SurveyArchive command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("请求号无效，请刷新后重试");
    if (command.surveyId() == null) throw new IllegalArgumentException("问卷无效");
    var fingerprint = fingerprint("ARCHIVE", command.surveyId().toString());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var action = actors.requireAction("SURVEY_MAINTAIN");
      return tx.execute(
          action.tenantId(),
          () -> {
            schools.lockTenant(action.tenantId());
            var verified = actors.requireActionInTransaction("SURVEY_MAINTAIN");
            advisory(verified, command.requestId());
            var prior = prior(verified, command.requestId());
            if (prior != null) {
              if (!"ARCHIVE".equals(prior.get("kind", String.class))
                  || !fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              return detail(verified, prior.get("survey_id", UUID.class));
            }
            var row =
                sql.fetchOne(
                    SELECT_TEMPLATE + " where t.tenant_id=? and t.id=? for update of t",
                    verified.tenantId(),
                    command.surveyId());
            var template = requireMaintainable(verified, row);
            if ("ARCHIVED".equals(template.get("status", String.class)))
              return detail(verified, command.surveyId());
            sql.execute(
                "update organization.survey_template set status='ARCHIVED',"
                    + "updated_at=current_timestamp where tenant_id=? and id=?",
                verified.tenantId(),
                command.surveyId());
            remember(
                verified,
                command.requestId(),
                "ARCHIVE",
                fingerprint,
                template.get("school_id", UUID.class),
                command.surveyId(),
                null,
                null);
            audit(
                verified.tenantId(),
                verified.accountId(),
                template.get("school_id", UUID.class),
                command.surveyId(),
                null,
                null,
                command.requestId(),
                "SURVEY_ARCHIVED",
                "归档问卷模板 " + template.get("name", String.class));
            return detail(verified, command.surveyId());
          });
    }
  }

  @Override
  public SurveyResponseView submit(SurveyResponseSubmit command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("请求号无效，请刷新后重试");
    if (command.publishId() == null) throw new IllegalArgumentException("问卷链接无效");
    var session = actors.sessionContext();
    var permissions = actors.permissions();
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          session.tenantId(),
          () -> {
            var actor = actors.requireIdentityInTransaction();
            var tenantId = actor.tenantId();
            var publish = publishRow(tenantId, command.publishId(), true);
            if (publish == null) throw new AccessDeniedException("问卷不存在或已停止下发");
            var schoolId = publish.get("school_id", UUID.class);
            var schoolName =
                sql.fetchOne(
                        "select name from organization.unit where tenant_id=? and id=?",
                        tenantId,
                        schoolId)
                    .get("name", String.class);
            requireVisible(
                tenantId,
                publish.get("id", UUID.class),
                actor,
                permissions,
                schoolId,
                schoolName,
                publish);
            var status = publish.get("status", String.class);
            if ("CLOSED".equals(status)) throw new OrganizationConflict("SURVEY_PUBLISH_CLOSED");
            var now = OffsetDateTime.now(LOCAL_ZONE);
            if (now.isBefore(publish.get("opens_at", OffsetDateTime.class)))
              throw new OrganizationConflict("SURVEY_PUBLISH_NOT_OPEN");
            if (now.isAfter(publish.get("closes_at", OffsetDateTime.class)))
              throw new OrganizationConflict("SURVEY_PUBLISH_CLOSED");
            var surveyId = publish.get("survey_id", UUID.class);
            var version = publish.get("version", Integer.class);
            var questions = questions(tenantId, surveyId, version);
            var answers = answers(questions, command.answers());
            var answersJson = JSON.writeValueAsString(answers);
            var fingerprint = fingerprint("RESPONSE", command.publishId().toString(), answersJson);
            advisory(actor, command.requestId());
            var prior = prior(actor, command.requestId());
            if (prior != null) {
              if (!"RESPONSE".equals(prior.get("kind", String.class))
                  || !fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              return responseView(
                  tenantId, prior.get("response_id", UUID.class), command.publishId());
            }
            boolean anonymous = publish.get("anonymous", Boolean.class);
            var respondentId = anonymous ? null : actor.accountId();
            var respondentToken =
                anonymous ? anonymousToken(tenantId, command.publishId(), actor.accountId()) : null;
            var existing =
                respondentId != null
                    ? sql.fetchOne(
                        "select id from organization.survey_response where tenant_id=?"
                            + " and publish_id=? and respondent_id=?",
                        tenantId,
                        command.publishId(),
                        respondentId)
                    : sql.fetchOne(
                        "select id from organization.survey_response where tenant_id=?"
                            + " and publish_id=? and respondent_token=?",
                        tenantId,
                        command.publishId(),
                        respondentToken);
            if (existing != null) throw new OrganizationConflict("SURVEY_RESPONSE_DUPLICATE");
            var responseId = UUID.randomUUID();
            try {
              sql.execute(
                  "insert into organization.survey_response"
                      + "(id,tenant_id,publish_id,survey_id,version,school_id,respondent_id,"
                      + "respondent_token,request_id,fingerprint,answers)"
                      + " values (?,?,?,?,?,?,?,?,?,?,?::jsonb)",
                  responseId,
                  tenantId,
                  command.publishId(),
                  surveyId,
                  version,
                  schoolId,
                  respondentId,
                  respondentToken,
                  command.requestId(),
                  fingerprint,
                  answersJson);
            } catch (RuntimeException conflict) {
              if (uniqueViolation(conflict))
                throw new OrganizationConflict("SURVEY_RESPONSE_DUPLICATE");
              throw conflict;
            }
            remember(
                actor,
                command.requestId(),
                "RESPONSE",
                fingerprint,
                schoolId,
                surveyId,
                command.publishId(),
                responseId);
            audit(
                tenantId,
                actor.accountId(),
                schoolId,
                surveyId,
                command.publishId(),
                responseId,
                command.requestId(),
                "SURVEY_RESPONSE_SUBMITTED",
                "提交问卷答卷 v" + version + (anonymous ? "（匿名）" : ""));
            return responseView(tenantId, responseId, command.publishId());
          });
    }
  }

  // ===== 读取与视图 =====

  private Survey detail(Actor actor, UUID surveyId) {
    var template = requireReadable(actor, surveyId);
    var version = template.get("version", Integer.class);
    var questions = questions(actor.tenantId(), surveyId, version);
    return new Survey(
        template.get("id", UUID.class),
        template.get("school_id", UUID.class),
        template.get("school_name", String.class),
        template.get("name", String.class),
        template.get("description", String.class),
        template.get("status", String.class),
        version,
        template.get("revision", Long.class),
        template.get("published_at", OffsetDateTime.class),
        template.get("published_by", UUID.class),
        template.get("published_by_name", String.class),
        questions,
        template.get("created_at", OffsetDateTime.class),
        template.get("updated_at", OffsetDateTime.class));
  }

  private Record requireReadable(Actor actor, UUID surveyId) {
    var row =
        sql.fetchOne(
            SELECT_TEMPLATE + " where t.tenant_id=? and t.id=?", actor.tenantId(), surveyId);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("问卷不存在或不可访问");
    return row;
  }

  private Record requireMaintainable(Actor actor, Record row) {
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("问卷不存在或不可维护");
    if (!schools.require(row.get("school_id", UUID.class)).active())
      throw new AccessDeniedException("学校已停用，不能维护问卷");
    return row;
  }

  private Record requirePublish(Actor actor, UUID publishId) {
    var row =
        sql.fetchOne(
            SELECT_PUBLISH + " where p.tenant_id=? and p.id=?", actor.tenantId(), publishId);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("问卷下发不存在或不可访问");
    return row;
  }

  private Record requireMaintainablePublish(Actor actor, Record row) {
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("问卷下发不存在或不可维护");
    if (!schools.require(row.get("school_id", UUID.class)).active())
      throw new AccessDeniedException("学校已停用，不能维护问卷");
    return row;
  }

  private Record publishRow(UUID tenantId, UUID publishId) {
    return sql.fetchOne(SELECT_PUBLISH + " where p.tenant_id=? and p.id=?", tenantId, publishId);
  }

  private Record publishRow(UUID tenantId, UUID publishId, boolean lock) {
    return sql.fetchOne(
        SELECT_PUBLISH + " where p.tenant_id=? and p.id=? for update of p", tenantId, publishId);
  }

  private SurveyPublishView publishView(UUID tenantId, UUID publishId) {
    var row = publishRow(tenantId, publishId);
    if (row == null) throw new AccessDeniedException("问卷下发不存在或不可访问");
    return publish(row);
  }

  private SurveyResponseView responseView(UUID tenantId, UUID responseId, UUID publishId) {
    var row =
        sql.fetchOne(
            "select r.id,r.publish_id,r.version,r.respondent_id,r.submitted_at"
                + " from organization.survey_response r"
                + " where r.tenant_id=? and r.id=? and r.publish_id=?",
            tenantId,
            responseId,
            publishId);
    if (row == null) throw new AccessDeniedException("答卷不存在或不可访问");
    return new SurveyResponseView(
        row.get("id", UUID.class),
        row.get("publish_id", UUID.class),
        row.get("version", Integer.class),
        row.get("respondent_id", UUID.class) == null,
        row.get("submitted_at", OffsetDateTime.class));
  }

  private SurveyRow row(Record row) {
    return new SurveyRow(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        row.get("name", String.class),
        row.get("status", String.class),
        row.get("version", Integer.class),
        row.get("revision", Long.class),
        row.get("question_count", Integer.class),
        row.get("publish_count", Integer.class),
        row.get("response_count", Integer.class),
        row.get("published_at", OffsetDateTime.class),
        row.get("updated_at", OffsetDateTime.class));
  }

  private SurveyPublishView publish(Record row) {
    return new SurveyPublishView(
        row.get("id", UUID.class),
        row.get("survey_id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("version", Integer.class),
        row.get("target_type", String.class),
        row.get("class_id", UUID.class),
        row.get("class_name", String.class),
        row.get("opens_at", OffsetDateTime.class),
        row.get("closes_at", OffsetDateTime.class),
        row.get("anonymous", Boolean.class),
        row.get("status", String.class),
        row.get("link_token", String.class),
        row.get("response_count", Integer.class),
        row.get("student_count", Integer.class),
        row.get("closed_at", OffsetDateTime.class),
        row.get("created_at", OffsetDateTime.class));
  }

  // ===== 题目与答卷 =====

  private List<SurveyQuestion> questions(UUID tenantId, UUID surveyId, int version) {
    return sql
        .fetch(
            "select id,seq,type,title,required,enabled,options from organization.survey_question"
                + " where tenant_id=? and survey_id=? and version=? order by seq,id",
            tenantId,
            surveyId,
            version)
        .stream()
        .map(
            row ->
                new SurveyQuestion(
                    row.get("id", UUID.class),
                    row.get("seq", Integer.class),
                    row.get("type", String.class),
                    row.get("title", String.class),
                    row.get("required", Boolean.class),
                    row.get("enabled", Boolean.class),
                    options(row)))
        .toList();
  }

  private void writeQuestions(
      UUID tenantId, UUID surveyId, int version, List<QuestionInput> questions) {
    sql.execute(
        "delete from organization.survey_question where tenant_id=? and survey_id=? and version=?",
        tenantId,
        surveyId,
        version);
    var seq = 1;
    for (var question : questions) {
      sql.execute(
          "insert into organization.survey_question"
              + "(id,tenant_id,survey_id,version,seq,type,title,required,enabled,options)"
              + " values (?,?,?,?,?,?,?,?,?,?::jsonb)",
          UUID.randomUUID(),
          tenantId,
          surveyId,
          version,
          seq++,
          question.type(),
          question.title(),
          question.required(),
          question.enabled(),
          JSON.writeValueAsString(question.options()));
    }
  }

  private static List<SurveyOption> options(Record row) {
    var value = row.get("options", JSONB.class);
    return value == null ? List.of() : JSON.readValue(value.data(), OPTION_LIST);
  }

  /** 答案快照：题目文本、类型与选项一并固化，模板改版后仍可还原当时的问法。 */
  record AnswerSnapshot(
      UUID questionId,
      int seq,
      String type,
      String title,
      List<SurveyOption> options,
      String value,
      List<String> values,
      String text,
      Integer score,
      String display) {}

  private List<List<AnswerSnapshot>> responses(UUID tenantId, UUID publishId) {
    return sql
        .fetch(
            "select answers from organization.survey_response"
                + " where tenant_id=? and publish_id=? order by submitted_at,id",
            tenantId,
            publishId)
        .stream()
        .map(row -> JSON.readValue(row.get("answers", JSONB.class).data(), ANSWER_LIST))
        .toList();
  }

  // ===== 入参校验 =====

  private static List<QuestionInput> questions(List<QuestionInput> input) {
    if (input == null || input.isEmpty()) throw new IllegalArgumentException("问卷至少需要一道题目");
    if (input.size() > MAX_QUESTIONS) throw new IllegalArgumentException("问卷题目最多 50 道");
    var result = new ArrayList<QuestionInput>();
    var seq = 1;
    for (var raw : input) {
      if (raw == null) throw new IllegalArgumentException("第 " + seq + " 题不能为空");
      var type = raw.type() == null ? "" : raw.type().strip().toUpperCase(Locale.ROOT);
      if (!TYPES.contains(type))
        throw new IllegalArgumentException("第 " + seq + " 题类型只能是单选、多选、文本或评分");
      var title = raw.title() == null ? "" : raw.title().strip();
      if (title.isEmpty()
          || title.length() > 200
          || title.codePoints().anyMatch(Character::isISOControl))
        throw new IllegalArgumentException("第 " + seq + " 题标题必填且不得超过 200 字");
      result.add(
          new QuestionInput(
              type, title, raw.required(), raw.enabled(), options(type, raw.options(), seq)));
      seq++;
    }
    return List.copyOf(result);
  }

  private static List<SurveyOption> options(String type, List<SurveyOption> input, int seq) {
    if ("TEXT".equals(type) || "RATING".equals(type)) return List.of();
    if (input == null || input.isEmpty())
      throw new IllegalArgumentException("第 " + seq + " 题至少需要一个选项");
    if (input.size() > SurveyOption.MAX_OPTIONS)
      throw new IllegalArgumentException("第 " + seq + " 题选项最多 20 项");
    var codes = new LinkedHashSet<String>();
    var result = new ArrayList<SurveyOption>();
    for (var option : input) {
      if (option == null) throw new IllegalArgumentException("第 " + seq + " 题选项不能为空");
      var code = option.code() == null ? "" : option.code().strip();
      var label = option.label() == null ? "" : option.label().strip();
      if (code.isEmpty()
          || code.length() > 40
          || code.codePoints().anyMatch(Character::isISOControl))
        throw new IllegalArgumentException("第 " + seq + " 题选项值必填且不得超过 40 字符");
      if (label.isEmpty()
          || label.length() > 120
          || label.codePoints().anyMatch(Character::isISOControl))
        throw new IllegalArgumentException("第 " + seq + " 题选项文案必填且不得超过 120 字");
      if (!codes.add(code)) throw new IllegalArgumentException("第 " + seq + " 题选项值不能重复");
      result.add(new SurveyOption(code, label));
    }
    return List.copyOf(result);
  }

  private static List<AnswerSnapshot> answers(
      List<SurveyQuestion> questions, List<AnswerInput> input) {
    if (input == null) throw new IllegalArgumentException("答卷答案不能为空");
    var byQuestion = new HashMap<UUID, AnswerInput>();
    for (var answer : input) {
      if (answer == null || answer.questionId() == null)
        throw new IllegalArgumentException("答卷答案缺少题目标识");
      if (byQuestion.put(answer.questionId(), answer) != null)
        throw new IllegalArgumentException("同一题目只能提交一个答案");
    }
    var result = new ArrayList<AnswerSnapshot>();
    for (var question : questions) {
      var answer = byQuestion.remove(question.id());
      if (answer == null) {
        if (question.enabled() && question.required())
          throw new IllegalArgumentException(
              "第 " + question.seq() + " 题「" + question.title() + "」为必填");
        continue;
      }
      if (!question.enabled())
        throw new IllegalArgumentException("第 " + question.seq() + " 题已停用，不能作答");
      switch (question.type()) {
        case "SINGLE" -> {
          var values = clean(answer.values());
          if (values.isEmpty())
            throw new IllegalArgumentException(
                "第 " + question.seq() + " 题「" + question.title() + "」请选择一个选项");
          if (values.size() != 1)
            throw new IllegalArgumentException(
                "第 " + question.seq() + " 题「" + question.title() + "」只能选择一个选项");
          var code = values.getFirst();
          var option = findOption(question, code);
          result.add(
              new AnswerSnapshot(
                  question.id(),
                  question.seq(),
                  question.type(),
                  question.title(),
                  question.options(),
                  code,
                  null,
                  null,
                  null,
                  option.label()));
        }
        case "MULTI" -> {
          var values = clean(answer.values());
          if (values.isEmpty())
            throw new IllegalArgumentException(
                "第 " + question.seq() + " 题「" + question.title() + "」至少选择一个选项");
          if (values.size() != new LinkedHashSet<>(values).size())
            throw new IllegalArgumentException(
                "第 " + question.seq() + " 题「" + question.title() + "」选项不能重复");
          var labels = new ArrayList<String>();
          for (var code : values) labels.add(findOption(question, code).label());
          result.add(
              new AnswerSnapshot(
                  question.id(),
                  question.seq(),
                  question.type(),
                  question.title(),
                  question.options(),
                  null,
                  List.copyOf(values),
                  null,
                  null,
                  String.join("；", labels)));
        }
        case "RATING" -> {
          var score = answer.score();
          if (score == null || score < 1 || score > 5)
            throw new IllegalArgumentException(
                "第 " + question.seq() + " 题「" + question.title() + "」评分为 1-5 分");
          result.add(
              new AnswerSnapshot(
                  question.id(),
                  question.seq(),
                  question.type(),
                  question.title(),
                  question.options(),
                  null,
                  null,
                  null,
                  score,
                  score + " 分"));
        }
        default -> {
          var text = answer.text() == null ? "" : answer.text().strip();
          if (text.isEmpty())
            throw new IllegalArgumentException(
                "第 " + question.seq() + " 题「" + question.title() + "」请填写内容");
          if (text.length() > MAX_TEXT)
            throw new IllegalArgumentException(
                "第 " + question.seq() + " 题「" + question.title() + "」最多 2000 字");
          result.add(
              new AnswerSnapshot(
                  question.id(),
                  question.seq(),
                  question.type(),
                  question.title(),
                  question.options(),
                  null,
                  null,
                  text,
                  null,
                  text));
        }
      }
    }
    if (!byQuestion.isEmpty()) throw new IllegalArgumentException("答卷包含未知题目，请刷新后重试");
    return List.copyOf(result);
  }

  private static SurveyOption findOption(SurveyQuestion question, String code) {
    return question.options().stream()
        .filter(option -> option.code().equals(code))
        .findFirst()
        .orElseThrow(
            () ->
                new IllegalArgumentException(
                    "第 " + question.seq() + " 题「" + question.title() + "」选项不合法"));
  }

  private static List<String> clean(List<String> values) {
    if (values == null) return List.of();
    var result = new ArrayList<String>();
    for (var value : values) {
      var stripped = value == null ? "" : value.strip();
      if (!stripped.isEmpty()) result.add(stripped);
    }
    return result;
  }

  private static String name(String value) {
    var result = value == null ? "" : value.strip();
    if (result.isEmpty()
        || result.length() > 120
        || result.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("问卷名称必填且不得超过 120 字");
    return result;
  }

  private static String description(String value) {
    var result = value == null ? "" : value.strip();
    if (result.length() > 500 || result.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("问卷说明不得超过 500 字");
    return result;
  }

  private static String status(String value) {
    if (value == null || value.isBlank()) return null;
    var result = value.strip().toUpperCase(Locale.ROOT);
    if (!STATUSES.contains(result))
      throw new IllegalArgumentException("问卷状态只能是 DRAFT、PUBLISHED 或 ARCHIVED");
    return result;
  }

  private static String target(String value) {
    var result = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    if (!TARGETS.contains(result)) throw new IllegalArgumentException("下发目标只能是全校、班级或学员名单");
    return result;
  }

  /** 名单去重并限定 500 人：一次下发超过 500 人应拆分为多次，避免单个事务过大。 */
  private static List<UUID> students(List<UUID> values) {
    var result = new ArrayList<UUID>();
    if (values != null)
      for (var value : values) if (value != null && !result.contains(value)) result.add(value);
    if (result.isEmpty()) throw new IllegalArgumentException("按学员名单下发时必须至少选择一名学员");
    if (result.size() > 500) throw new IllegalArgumentException("单次下发名单不能超过 500 名学员");
    return List.copyOf(result);
  }

  /** 名单指纹与顺序无关：同一批学员换个顺序重放仍命中同一请求结果。 */
  private static String studentKey(List<UUID> studentIds) {
    var sorted = new ArrayList<>(studentIds);
    sorted.sort(UUID::compareTo);
    var text = new StringBuilder();
    for (var id : sorted) {
      if (text.length() > 0) text.append(',');
      text.append(id);
    }
    return text.toString();
  }

  private static String targetLabel(String target, int students) {
    if ("STUDENTS".equals(target)) return students + " 名指定学员";
    return "CLASS".equals(target) ? "指定班级" : "全校";
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  // ===== 幂等、审计与工具 =====

  private void advisory(Actor actor, UUID requestId) {
    sql.execute(
        "select pg_advisory_xact_lock(hashtextextended(?,0))", actor.accountId() + ":" + requestId);
  }

  private Record prior(Actor actor, UUID requestId) {
    return sql.fetchOne(
        "select kind,fingerprint,survey_id,publish_id,response_id"
            + " from organization.survey_request"
            + " where tenant_id=? and actor_id=? and request_id=?",
        actor.tenantId(),
        actor.accountId(),
        requestId);
  }

  private void remember(
      Actor actor,
      UUID requestId,
      String kind,
      String fingerprint,
      UUID schoolId,
      UUID surveyId,
      UUID publishId,
      UUID responseId) {
    sql.execute(
        "insert into organization.survey_request"
            + "(id,tenant_id,actor_id,request_id,kind,fingerprint,school_id,survey_id,"
            + "publish_id,response_id)"
            + " values (?,?,?,?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        actor.tenantId(),
        actor.accountId(),
        requestId,
        kind,
        fingerprint,
        schoolId,
        surveyId,
        publishId,
        responseId);
  }

  private void audit(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID surveyId,
      UUID publishId,
      UUID responseId,
      UUID requestId,
      String action,
      String detail) {
    sql.execute(
        "insert into audit.survey_event"
            + "(tenant_id,actor_id,school_id,survey_id,publish_id,response_id,request_id,"
            + "action,detail,trace_id)"
            + " values (?,?,?,?,?,?,?,?,?,?)",
        tenantId,
        actorId,
        schoolId,
        surveyId,
        publishId,
        responseId,
        requestId,
        action,
        detail.length() > 300 ? detail.substring(0, 300) : detail,
        RequestTrace.id());
  }

  /** 描述答卷人可见性：本校在职员工、租户管理员或有该校查看范围的人可以填写。 */
  private boolean visible(
      Actor actor,
      org.teraschool.identity.api.CurrentPermissions permissions,
      UUID schoolId,
      String schoolName) {
    if (permissions.tenantAdmin() || permissions.readableSchoolIds().contains(schoolId))
      return true;
    return sql.fetchOne(
                "select count(*)::integer from organization.employee"
                    + " where tenant_id=? and school_id=? and account_id=? and active",
                actor.tenantId(),
                schoolId,
                actor.accountId())
            .get(0, Integer.class)
        > 0;
  }

  /** 填写入口的可见性：全校/班级下发对可读该校的账号开放；按名单下发只对名单内学员本人或其家长账号开放， 避免名单外的人拿到链接就能填。 */
  private void requireVisible(
      UUID tenantId,
      UUID publishId,
      Actor actor,
      org.teraschool.identity.api.CurrentPermissions permissions,
      UUID schoolId,
      String schoolName,
      Record publish) {
    if ("STUDENTS".equals(publish.get("target_type", String.class))) {
      requireStudentAudience(tenantId, publishId, actor, publish);
      return;
    }
    if (visible(actor, permissions, schoolId, schoolName)) return;
    throw new AccessDeniedException("该问卷只对" + schoolName + "学校的在校人员开放，请确认账号所属学校后重试");
  }

  /** 按学员名单下发的问卷只对名单内学员本人或其家长账号开放，避免名单外的人拿到链接就能填。 */
  private void requireStudentAudience(UUID tenantId, UUID publishId, Actor actor, Record publish) {
    if (!"STUDENTS".equals(publish.get("target_type", String.class))) return;
    boolean allowed =
        sql.fetchOne(
                    "select count(*)::integer from organization.survey_publish_student ps"
                        + " where ps.tenant_id=? and ps.publish_id=? and (exists ("
                        + "select 1 from archive.student_account b where b.tenant_id=ps.tenant_id"
                        + " and b.student_id=ps.student_id and b.account_id=? and b.status='ACTIVE')"
                        + " or exists (select 1 from archive.guardian_student gs"
                        + " join archive.guardian g on g.tenant_id=gs.tenant_id and g.id=gs.guardian_id"
                        + " where gs.tenant_id=ps.tenant_id and gs.student_id=ps.student_id"
                        + " and gs.unbound_at is null and g.account_id=? and g.status='ACTIVE'))",
                    tenantId,
                    publishId,
                    actor.accountId(),
                    actor.accountId())
                .get(0, Integer.class)
            > 0;
    if (!allowed) throw new AccessDeniedException("该问卷只对名单内的学员或家长开放");
  }

  private int count(String query, Object... bindings) {
    return sql.fetchOne(query, bindings).get(0, Integer.class);
  }

  private String anonymousToken(UUID tenantId, UUID publishId, UUID accountId) {
    return fingerprint(
        "ANONYMOUS", tenantId.toString(), publishId.toString(), accountId.toString());
  }

  private static String token() {
    return UUID.randomUUID().toString().replace("-", "");
  }

  private static String questionsJson(List<QuestionInput> questions) {
    return JSON.writeValueAsString(questions);
  }

  private static String fingerprint(String... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var part : parts) {
        if (part == null) digest.update((byte) 0x1f);
        else {
          digest.update(part.getBytes(StandardCharsets.UTF_8));
          digest.update((byte) 0x1f);
        }
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("无法计算请求指纹", error);
    }
  }

  private static boolean uniqueViolation(Throwable error) {
    for (var cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    return false;
  }

  private static String time(OffsetDateTime value) {
    return value == null ? "" : value.atZoneSameInstant(LOCAL_ZONE).format(MINUTE);
  }
}
