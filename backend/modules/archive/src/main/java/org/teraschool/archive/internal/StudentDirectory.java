package org.teraschool.archive.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.*;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.BusinessNumbering;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.organization.api.Supervision;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 学员与家长档案的完整用例。
 *
 * <p>事务、授权、敏感字段脱敏和审计都在这里完成：HTTP 适配、受控任务和将来的外部入口调用同一份规则，
 * 不存在只在页面上生效的校验。跨域只通过组织公开契约读取学校身份与状态，不直接读写组织表。
 */
@Service
public class StudentDirectory implements StudentQueries, StudentCommands {
  private static final Set<String> SEX = Set.of("MALE", "FEMALE", "UNKNOWN");
  private static final Set<String> CERT_TYPES = Set.of("ID_CARD", "PASSPORT", "OTHER");
  private static final Set<String> RELATIONS = Set.of("FATHER", "MOTHER", "GUARDIAN", "OTHER");
  private static final Set<String> STATUS = Set.of("ACTIVE", "INACTIVE");
  private static final Set<String> REVIEW_STATUS = Set.of("PENDING", "APPROVED", "INVALID");
  private static final Set<String> REVIEW_DECISIONS = Set.of("APPROVE", "REJECT", "RESET");
  private static final Pattern PHONE = Pattern.compile("[0-9+()\\- ]{5,30}");
  private static final Pattern EMAIL = Pattern.compile("[^@\\s]{1,64}@[^@\\s]{1,60}");
  private static final Pattern CERT_CODE = Pattern.compile("[0-9A-Z]{4,40}");
  private static final int MAX_CONTACTS = 5;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final BusinessNumbering businessNumbering;
  private final org.teraschool.organization.api.OrganizationQueries organizationQueries;
  private final Supervision supervision;

  private final org.teraschool.identity.api.FieldAccess fieldAccess;
  private final org.teraschool.identity.api.DisplayOptions displayOptions;
  private final StudentProfileFormPolicyService formPolicies;
  private final List<StudentMergeGuard> mergeGuards;
  private final List<StudentReviewGuard> reviewGuards;

  public StudentDirectory(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      BusinessNumbering businessNumbering,
      org.teraschool.organization.api.OrganizationQueries organizationQueries,
      Supervision supervision,
      org.teraschool.identity.api.FieldAccess fieldAccess,
      org.teraschool.identity.api.DisplayOptions displayOptions,
      StudentProfileFormPolicyService formPolicies,
      List<StudentMergeGuard> mergeGuards,
      List<StudentReviewGuard> reviewGuards) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.businessNumbering = businessNumbering;
    this.organizationQueries = organizationQueries;
    this.supervision = supervision;
    this.fieldAccess = fieldAccess;
    this.displayOptions = displayOptions;
    this.formPolicies = formPolicies;
    this.mergeGuards = List.copyOf(mergeGuards);
    this.reviewGuards = List.copyOf(reviewGuards);
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public StudentPage list(
      int page,
      int size,
      String search,
      String status,
      UUID schoolId,
      String reviewStatus,
      String sort,
      String direction) {
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    if (search != null && search.length() > 50) throw new IllegalArgumentException("检索条件过长");
    var sortColumn =
        switch (sort == null ? "studentNo" : sort) {
          case "studentNo" -> "s.student_no";
          case "name" -> "s.name";
          case "status" -> "s.status";
          default -> throw new IllegalArgumentException("学员排序字段无效");
        };
    var sortDirection = direction == null ? "ASC" : direction.toUpperCase(Locale.ROOT);
    if (!Set.of("ASC", "DESC").contains(sortDirection))
      throw new IllegalArgumentException("学员排序方向无效");
    var cleanStatus = status == null ? "" : status.strip().toUpperCase(Locale.ROOT);
    if (!cleanStatus.isEmpty() && !STATUS.contains(cleanStatus))
      throw new IllegalArgumentException("学员状态无效");
    var cleanReview = reviewStatus == null ? "" : reviewStatus.strip().toUpperCase(Locale.ROOT);
    if (!cleanReview.isEmpty() && !REVIEW_STATUS.contains(cleanReview))
      throw new IllegalArgumentException("学员审核状态无效");
    var scope = actors.requireResourceScope("STUDENT");
    if (scope.readableSchoolIds().isEmpty()) return new StudentPage(List.of(), page, size, 0);
    var selectedSchools = selectedSchools(scope, schoolId);
    var value = search == null ? "" : search.strip();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var filter = baseFilter(scope, value, selectedSchools);
          if (!cleanStatus.isEmpty()) {
            var statusArgs = new ArrayList<>(filter.args());
            statusArgs.add(cleanStatus);
            filter = new Filter(filter.where() + " and s.status=?", statusArgs);
          }
          if (!cleanReview.isEmpty()) {
            var reviewArgs = new ArrayList<>(filter.args());
            reviewArgs.add(cleanReview);
            filter = new Filter(filter.where() + " and s.review_status=?", reviewArgs);
          }
          long total =
              sql.fetchOne("select count(*)" + filter.where(), filter.args().toArray())
                  .get(0, Long.class);
          var pageArgs = new ArrayList<>(filter.args());
          pageArgs.add(size);
          pageArgs.add(page * size);
          var names = schools.names(scope.readableSchoolIds());
          var items =
              sql.fetch(
                      "select s.id,s.student_no,s.name,s.sex,s.phone,s.school_id,s.campus_id,"
                          + "s.owner_id,s.status,s.version,s.review_status,s.review_version,"
                          + "(select count(*) from archive.student_contact c where c.student_id=s.id)"
                          + " as contact_count"
                          + filter.where()
                          + " order by "
                          + sortColumn
                          + " "
                          + sortDirection
                          + ", s.student_no, s.id limit ? offset ?",
                      pageArgs.toArray())
                  .map(
                      row -> {
                        var school = row.get("school_id", UUID.class);
                        return summary(row, names.get(school));
                      });
          return new StudentPage(items, page, size, total);
        });
  }

  @Override
  public StudentCounts counts(String search, UUID schoolId) {
    if (search != null && search.length() > 50) throw new IllegalArgumentException("检索条件过长");
    var scope = actors.requireResourceScope("STUDENT");
    if (scope.readableSchoolIds().isEmpty()) return new StudentCounts(0, 0, 0, 0);
    var selectedSchools = selectedSchools(scope, schoolId);
    var value = search == null ? "" : search.strip();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var filter = baseFilter(scope, value, selectedSchools);
          var row =
              sql.fetchOne(
                  "select count(*) as total,"
                      + " count(*) filter (where s.status='ACTIVE') as active,"
                      + " count(*) filter (where s.status='INACTIVE') as inactive,"
                      + " count(*) filter (where s.created_at >= date_trunc('month', current_date))"
                      + " as this_month"
                      + filter.where(),
                  filter.args().toArray());
          return new StudentCounts(
              row.get("total", Long.class),
              row.get("active", Long.class),
              row.get("inactive", Long.class),
              row.get("this_month", Long.class));
        });
  }

  /** 指定学校时必须落在当前账号可读范围内，不能靠页面不传就绕过。 */
  private List<UUID> selectedSchools(ResourceScope scope, UUID schoolId) {
    if (schoolId == null) return scope.readableSchoolIds().stream().sorted().toList();
    if (!scope.readableSchoolIds().contains(schoolId)) throw new AccessDeniedException("学校不在可读范围");
    return List.of(schoolId);
  }

  /** 列表与计数共用的过滤条件：数据范围先于检索、计数和分页应用。 */
  private Filter baseFilter(ResourceScope scope, String value, List<UUID> selectedSchools) {
    var keyword = "%" + value + "%";
    var phoneDigits = value.replaceAll("[^0-9]", "");
    var filter =
        " from archive.student s where s.merged_into_id is null and s.school_id in ("
            + marks(selectedSchools.size())
            + ") and (s.name ilike ? or s.student_no ilike ?";
    var args = new ArrayList<Object>(selectedSchools);
    args.add(keyword);
    args.add(keyword);
    if (phoneDigits.length() >= 4) {
      var phoneReadableSchools =
          selectedSchools.stream()
              .filter(
                  school -> {
                    var denied = fieldAccess.deniedFields(scope.accountId(), school);
                    return !denied.contains("STUDENT_PHONE")
                        && (scope.sensitiveSchoolIds().contains(school)
                            || fieldAccess
                                .readableFields(scope.accountId(), school)
                                .contains("STUDENT_PHONE"));
                  })
              .toList();
      if (!phoneReadableSchools.isEmpty()) {
        filter +=
            " or (s.school_id in ("
                + marks(phoneReadableSchools.size())
                + ") and regexp_replace(coalesce(s.phone,''),'[^0-9]','','g') like ?)";
        args.addAll(phoneReadableSchools);
        args.add("%" + phoneDigits + "%");
      }
    }
    var dataScope = studentDataScopeFilter(scope, false);
    args.addAll(dataScope.args());
    return new Filter(filter + ")" + dataScope.sql(), args);
  }

  private record Filter(String where, List<Object> args) {}

  record OwnerScopeFilter(String sql, List<Object> args) {}

  /** 同一授权来源同时满足团队和校区限制；旧的未配置维度与直接授权保持原学校范围。 */
  OwnerScopeFilter studentDataScopeFilter(ResourceScope scope, boolean maintenance) {
    if (scope.tenantAdmin()) return new OwnerScopeFilter("", List.of());
    var action = "STUDENT_" + (maintenance ? "MAINTAIN" : "READ");
    var accessLevel = maintenance ? "MAINTAIN" : "READ";
    var departmentScope =
        """
        and (
          not exists (select 1 from identity.role_department_scope configured
            where configured.tenant_id=assignment.tenant_id
              and configured.role_id=assignment.role_id
              and configured.school_id=assignment.school_id
              and configured.resource_kind='STUDENT' and configured.access_level=?)
          or exists (select 1 from identity.role_department_scope configured
            where configured.tenant_id=assignment.tenant_id
              and configured.role_id=assignment.role_id
              and configured.school_id=assignment.school_id
              and configured.resource_kind='STUDENT' and configured.access_level=?
              and exists (select 1 from organization.employee employee
                where employee.tenant_id=assignment.tenant_id
                  and employee.school_id=assignment.school_id
                  and employee.account_id=s.owner_id
                  and (
                    (configured.scope_mode='ALL_CURRENT_AND_FUTURE'
                      and employee.department_id is not null)
                    or exists (select 1 from identity.role_department_member member
                      where member.tenant_id=configured.tenant_id
                        and member.role_id=configured.role_id
                        and member.school_id=configured.school_id
                        and member.resource_kind=configured.resource_kind
                        and member.access_level=configured.access_level
                        and (
                          member.department_id=employee.department_id
                          or (member.include_subdepartments and exists (
                            with recursive ancestors(id,parent_id) as (
                              select unit.id,unit.parent_id from organization.unit unit
                                where unit.tenant_id=configured.tenant_id
                                  and unit.id=employee.department_id
                                  and unit.school_id=assignment.school_id
                                  and unit.kind='DEPARTMENT'
                              union
                              select parent.id,parent.parent_id from organization.unit parent
                                join ancestors child on child.parent_id=parent.id
                                where parent.tenant_id=configured.tenant_id
                                  and parent.school_id=assignment.school_id
                                  and parent.kind='DEPARTMENT')
                            select 1 from ancestors
                              where ancestors.id=member.department_id
                          ))
                        )
                    )
                  )
              )
          )
        )
        """;
    var args = new ArrayList<Object>();
    args.add(scope.tenantId());
    args.add(scope.accountId());
    args.add(action);
    args.add(action);
    args.add(scope.tenantId());
    args.add(scope.accountId());
    args.add(accessLevel);
    args.add(scope.accountId());
    args.add(accessLevel);
    var predicate =
        " and (exists (select 1 from identity.active_account_permission direct_grant"
            + " where direct_grant.tenant_id=? and direct_grant.account_id=?"
            + " and direct_grant.action=? and direct_grant.school_id=s.school_id"
            + " and direct_grant.effect='ALLOW')"
            + " or exists (select 1 from identity.account_role assignment"
            + " join identity.permission_role role on role.tenant_id=assignment.tenant_id"
            + " and role.id=assignment.role_id and role.active"
            + " join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id"
            + " and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW'"
            + " where assignment.tenant_id=? and assignment.account_id=?"
            + " and assignment.school_id=s.school_id"
            + " and (not exists (select 1 from identity.role_team_scope configured"
            + " where configured.tenant_id=assignment.tenant_id"
            + " and configured.role_id=assignment.role_id"
            + " and configured.school_id=assignment.school_id"
            + " and configured.resource_kind='STUDENT' and configured.access_level=?)"
            + " or s.owner_id=?"
            + " or exists (select 1 from identity.role_team_member member"
            + " where member.tenant_id=assignment.tenant_id"
            + " and member.role_id=assignment.role_id and member.school_id=assignment.school_id"
            + " and member.resource_kind='STUDENT' and member.access_level=?"
            + " and member.member_account_id=s.owner_id))"
            + supervisionScope(scope, accessLevel, args)
            + departmentScope
            + " and (not exists (select 1 from identity.role_campus_scope configured"
            + " where configured.tenant_id=assignment.tenant_id"
            + " and configured.role_id=assignment.role_id"
            + " and configured.school_id=assignment.school_id"
            + " and configured.resource_kind='STUDENT' and configured.access_level=?)"
            + " or exists (select 1 from identity.role_campus_scope configured"
            + " where configured.tenant_id=assignment.tenant_id"
            + " and configured.role_id=assignment.role_id and configured.school_id=assignment.school_id"
            + " and configured.resource_kind='STUDENT' and configured.access_level=?"
            + " and ((configured.scope_mode='ALL_CURRENT_AND_FUTURE' and s.campus_id is not null"
            + " and exists (select 1 from organization.unit campus"
            + " where campus.tenant_id=assignment.tenant_id and campus.id=s.campus_id"
            + " and campus.school_id=s.school_id and campus.kind='CAMPUS'))"
            + " or exists (select 1 from identity.role_campus_member member"
            + " where member.tenant_id=configured.tenant_id and member.role_id=configured.role_id"
            + " and member.school_id=configured.school_id"
            + " and member.resource_kind=configured.resource_kind"
            + " and member.access_level=configured.access_level and member.campus_id=s.campus_id))))))";
    args.add(accessLevel);
    args.add(accessLevel);
    args.add(accessLevel);
    args.add(accessLevel);
    return new OwnerScopeFilter(predicate, args);
  }

  /**
   * 下属团队范围：角色配置即收窄到本人与主管链下属；间接下属只在角色显式允许时纳入。
   *
   * <p>团队成员按学校预先展开成账号集合，避免在相关子查询内递归；学校条件保证跨校不会互相放大。
   */
  private String supervisionScope(ResourceScope scope, String accessLevel, List<Object> args) {
    var teams = supervision.teamScopes(scope.readableSchoolIds(), scope.accountId());
    var predicate =
        new StringBuilder(
            " and (not exists (select 1 from identity.role_supervision_scope configured"
                + " where configured.tenant_id=assignment.tenant_id"
                + " and configured.role_id=assignment.role_id"
                + " and configured.school_id=assignment.school_id"
                + " and configured.resource_kind='STUDENT' and configured.access_level=?)"
                + " or s.owner_id=?");
    args.add(accessLevel);
    args.add(scope.accountId());
    for (var team : teams) {
      if (!team.directAccountIds().isEmpty()) {
        predicate
            .append(" or (s.school_id=? and s.owner_id in (")
            .append(marks(team.directAccountIds().size()))
            .append("))");
        args.add(team.schoolId());
        args.addAll(team.directAccountIds());
      }
      if (!team.indirectAccountIds().isEmpty()) {
        predicate
            .append(" or (s.school_id=? and s.owner_id in (")
            .append(marks(team.indirectAccountIds().size()))
            .append(") and exists (select 1 from identity.role_supervision_scope configured")
            .append(" where configured.tenant_id=assignment.tenant_id")
            .append(" and configured.role_id=assignment.role_id")
            .append(" and configured.school_id=assignment.school_id")
            .append(" and configured.resource_kind='STUDENT' and configured.access_level=?")
            .append(" and configured.include_indirect))");
        args.add(team.schoolId());
        args.addAll(team.indirectAccountIds());
        args.add(accessLevel);
      }
    }
    return predicate.append(")").toString();
  }

  @Override
  public StudentProfile detail(UUID id) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return detailWithTrace(id);
    }
  }

  @Override
  public FieldValue studentField(UUID id, FieldRequest request) {
    if (request == null
        || request.fieldKey() == null
        || !("VIEW".equals(request.operation()) || "COPY".equals(request.operation()))
        || (request.bindingId() != null && request.contactId() != null))
      throw new IllegalArgumentException("请选择单一字段及操作");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireResourceScope("STUDENT");
      return tx.execute(
          actor.tenantId(),
          () -> {
            var scope = actors.requireResourceScopeInTransaction("STUDENT");
            var row = requireReadable(scope, id);
            var school = row.get("school_id", UUID.class);
            var key = request.fieldKey();
            if ("COPY".equals(request.operation())
                && !actors
                    .requireActionInTransaction("STUDENT_SENSITIVE_COPY")
                    .schools()
                    .contains(school)) throw new AccessDeniedException("无此学校的复制权限");
            if (!canReadField(scope, school, key)) throw new AccessDeniedException("无字段权限");
            String value;
            String source;
            if (request.bindingId() != null) {
              if (!actors
                      .requireActionInTransaction("STUDENT_ACCOUNT_MAINTAIN")
                      .schools()
                      .contains(school)
                  || !Set.of("CONTACT_PHONE", "STUDENT_EMAIL").contains(key))
                throw new AccessDeniedException("不能读取家长联系方式");
              var guardian =
                  sql.fetchOne(
                      "select g.phone,g.email from archive.guardian_student s join archive.guardian g on g.id=s.guardian_id and g.tenant_id=s.tenant_id where s.student_id=? and s.id=? and s.unbound_at is null and g.school_id=? and g.tenant_id=?",
                      id,
                      request.bindingId(),
                      school,
                      actor.tenantId());
              if (guardian == null) throw new AccessDeniedException("家长关系已变化");
              value = guardian.get("CONTACT_PHONE".equals(key) ? "phone" : "email", String.class);
              source = "GUARDIAN:" + request.bindingId();
            } else if (request.contactId() != null) {
              if (!"CONTACT_PHONE".equals(key)) throw new IllegalArgumentException("不支持的联系人字段");
              value =
                  sql.fetchOptional(
                          "select c.phone from archive.student_contact sc join archive.contact c on c.id=sc.contact_id and c.tenant_id=sc.tenant_id where sc.tenant_id=? and sc.student_id=? and sc.contact_id=?",
                          actor.tenantId(),
                          id,
                          request.contactId())
                      .map(r -> r.get("phone", String.class))
                      .orElse(null);
              source = "CONTACT:" + request.contactId();
            } else {
              source = "STUDENT";
              value =
                  switch (key) {
                    case "STUDENT_PHONE" -> row.get("phone", String.class);
                    case "STUDENT_EMAIL" -> row.get("email", String.class);
                    case "STUDENT_CERT" -> row.get("cert_code", String.class);
                    case "STUDENT_BIRTHDAY" -> Objects.toString(row.get("birthday"), null);
                    default -> throw new IllegalArgumentException("不支持的学员字段");
                  };
            }
            if (value == null || value.isBlank()) throw new AccessDeniedException("字段不可用");
            audit(
                scope,
                "STUDENT_SENSITIVE_READ",
                id,
                school,
                request.operation()
                    + ":"
                    + source
                    + ":"
                    + key
                    + ":"
                    + (scope.sensitiveSchoolIds().contains(school) ? "ACTION" : "FIELD"));
            return new FieldValue(value);
          });
    }
  }

  private StudentProfile detailWithTrace(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要学员");
    var scope = actors.requireResourceScope("STUDENT");
    return tx.execute(scope.tenantId(), () -> profile(scope, id, requireReadable(scope, id)));
  }

  @Override
  public StudentCapabilities capabilities() {
    var scope = actors.requireResourceScope("STUDENT");
    var maintainable = scope.maintainableSchoolIds();
    var assignable = assignableSchoolIds();
    var exportable = exportableSchoolIds(scope.readableSchoolIds());
    if (scope.readableSchoolIds().isEmpty())
      return new StudentCapabilities(
          true,
          false,
          !scope.sensitiveSchoolIds().isEmpty(),
          !assignable.isEmpty(),
          false,
          false,
          List.of(),
          false,
          List.of(),
          List.of(),
          false);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var readableNames = schools.names(scope.readableSchoolIds());
          var readableOptions = schoolOptions(scope.readableSchoolIds(), readableNames);
          var options = schoolOptions(maintainable, readableNames);
          var exportOptions = schoolOptions(exportable, readableNames);
          var fieldPolicyScope = fieldPolicyScope();
          return new StudentCapabilities(
              true,
              !options.isEmpty(),
              !scope.sensitiveSchoolIds().isEmpty(),
              !assignable.isEmpty(),
              fieldPolicyScope != null && !fieldPolicyScope.schools().isEmpty(),
              fieldPolicyScope != null
                  && !schools.allSchoolIds().isEmpty()
                  && fieldPolicyScope.schools().containsAll(schools.allSchoolIds()),
              options,
              !exportOptions.isEmpty(),
              exportOptions,
              readableOptions,
              hasReviewAction());
        });
  }

  private boolean hasReviewAction() {
    try {
      actors.requireActionInTransaction("STUDENT_REVIEW");
      return true;
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private org.teraschool.identity.api.Actor fieldPolicyScope() {
    try {
      return actors.requireActionInTransaction("ORGANIZATION_MAINTAIN");
    } catch (AccessDeniedException denied) {
      return null;
    }
  }

  private List<StudentCapabilities.StudentSchoolOption> schoolOptions(
      Set<UUID> schoolIds, Map<UUID, String> names) {
    return schoolIds.stream()
        .filter(names::containsKey)
        .sorted(Comparator.comparing((UUID key) -> names.get(key)).thenComparing(key -> key))
        .map(key -> new StudentCapabilities.StudentSchoolOption(key, names.get(key)))
        .toList();
  }

  @Override
  public List<org.teraschool.organization.api.OrganizationQueries.EmployeeAssignmentOption>
      assignmentOptions(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return organizationQueries.studentAssignmentOptions(schoolId);
  }

  private Set<UUID> assignableSchoolIds() {
    try {
      return actors.requireAction("STUDENT_ASSIGN").schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  private Set<UUID> exportableSchoolIds(Set<UUID> readableSchools) {
    try {
      var result = new HashSet<>(actors.requireAction("STUDENT_EXPORT").schools());
      result.retainAll(readableSchools);
      return result;
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  // ---------------------------------------------------------------- 写入

  @Override
  public StudentCreation create(CreateStudent command) {
    // 页面之外的第二入口也要有追踪号：没有入口上下文时在这里建立应用级追踪。
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createWithTrace(command, false, false);
    }
  }

  @Override
  public StudentCreation createForOwnedCustomer(CreateStudent command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createWithTrace(command, true, false);
    }
  }

  @Override
  public StudentCreation createApprovedForCustomerConversion(
      CreateStudent command, boolean inheritCustomerOwner) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createWithTrace(command, inheritCustomerOwner, true);
    }
  }

  private StudentCreation createWithTrace(
      CreateStudent command, boolean inheritCustomerOwner, boolean approvedByConversion) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份和学校");
    var input = normalise(command);
    var requestedNo = text(command.studentNo(), 160, "学员编号");
    var scope = actors.requireResourceScope("STUDENT");
    requireMaintainable(scope, command.schoolId());
    var creationFingerprint = fingerprint(input, requestedNo);
    var baseFingerprint =
        inheritCustomerOwner
            ? fingerprint(creationFingerprint, "INHERIT_CUSTOMER_OWNER")
            : creationFingerprint;
    var fingerprint =
        approvedByConversion
            ? fingerprint(baseFingerprint, "CUSTOMER_CONVERSION_APPROVED")
            : baseFingerprint;
    return tx.execute(
        scope.tenantId(),
        () -> {
          // 与学校停用、授权替换共用机构锁，锁内重新确认操作者和学校状态。
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("STUDENT");
          requireMaintainable(verified, command.schoolId());
          if (inheritCustomerOwner
              && !actors
                  .requireResourceScopeInTransaction("CUSTOMER")
                  .maintainableSchoolIds()
                  .contains(command.schoolId())) throw new AccessDeniedException("无该学校客户维护权限");
          var school = schools.require(command.schoolId());
          if (!school.active()) throw new AccessDeniedException("学校已停用，不能新增学员档案");
          if (input.campusId() != null) schools.requireCampus(command.schoolId(), input.campusId());
          sql.fetch(
              "select pg_advisory_xact_lock(hashtextextended(?,0))",
              scope.tenantId() + ":" + scope.accountId() + ":" + command.requestId());
          var previous =
              sql.fetchOne(
                  "select student_id,fingerprint from archive.student_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  scope.tenantId(),
                  scope.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new StudentConflict("IDEMPOTENCY_MISMATCH");
            // 返回首次创建的结果；后续修改不会改写这次操作的历史返回。
            var stored = previous.get("student_id", UUID.class);
            return new StudentCreation(
                profile(verified, stored, requireReadable(verified, stored)), List.of(), List.of());
          }
          formPolicies.validateNewStudent(scope.tenantId(), command);
          var studentId = UUID.randomUUID();
          // 学员编号是否自动生成由学校级设置决定，角色级覆盖优先；手填时校验必填与租户内唯一。
          var options =
              displayOptions
                  .effective(scope.tenantId(), scope.accountId(), command.schoolId())
                  .choice();
          var studentNo =
              options.studentNoAuto()
                  ? autoStudentNo(studentId, command.schoolId(), input, requestedNo)
                  : manualStudentNo(scope.tenantId(), requestedNo);
          insertStudent(
              scope,
              studentId,
              studentNo,
              command.schoolId(),
              input,
              approvedByConversion ? scope.accountId() : null);
          if (inheritCustomerOwner
              && organizationQueries.isActiveCustomerConversionOwner(command.schoolId())) {
            sql.execute(
                "update archive.student set owner_id=? where id=?",
                verified.accountId(),
                studentId);
            writeOwnerHistory(verified, studentId, null, verified.accountId(), "客户转学员时继承原负责人");
            audit(
                verified,
                "STUDENT_ASSIGNED",
                studentId,
                command.schoolId(),
                "inherited_customer_owner");
          }
          if ((inputOwnerScopeRestricted(verified, command.schoolId(), false)
                  || inputOwnerScopeRestricted(verified, command.schoolId(), true))
              && sql.fetchOne("select owner_id from archive.student where id=?", studentId)
                      .get("owner_id", UUID.class)
                  == null) {
            sql.execute(
                "update archive.student set owner_id=? where id=?",
                verified.accountId(),
                studentId);
            writeOwnerHistory(verified, studentId, null, verified.accountId(), "受限范围内新建默认本人负责");
          }
          var reused = new ArrayList<UUID>();
          var contacts = input.contacts();
          for (int index = 0; index < contacts.size(); index++)
            linkContact(scope.tenantId(), studentId, contacts.get(index), index, reused);
          sql.execute(
              "insert into archive.student_request(tenant_id,actor_id,request_id,student_id,fingerprint)"
                  + " values (?,?,?,?,?)",
              scope.tenantId(),
              scope.accountId(),
              command.requestId(),
              studentId,
              fingerprint);
          var hints = duplicates(verified, studentId, input);
          // 只记录发生过重复提示/人工确认这一事实，不复制姓名、证件号等正文。
          audit(
              scope,
              "STUDENT_CREATED",
              studentId,
              command.schoolId(),
              hints.isEmpty()
                  ? ""
                  : command.confirmDuplicate() ? "duplicate_confirmed" : "duplicate_hinted");
          var created = requireReadable(verified, studentId, true);
          return new StudentCreation(profile(verified, studentId, created), hints, reused);
        });
  }

  @Override
  public StudentProfile update(UUID id, UpdateStudent command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return updateWithTrace(id, command);
    }
  }

  private StudentProfile updateWithTrace(UUID id, UpdateStudent command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要学员、请求身份和版本");
    if (command.expectedVersion() < 0) throw new IllegalArgumentException("版本无效");
    var scope = actors.requireResourceScope("STUDENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("STUDENT");
          var current = requireReadable(verified, id, true);
          requireUnmerged(current);
          var schoolId = current.get("school_id", UUID.class);
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无学员档案维护权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能修改学员档案");
          if (!current.get("version", Long.class).equals(command.expectedVersion()))
            throw new StudentConflict("VERSION_CONFLICT");
          var safeCommand = preserveUnreadableFields(verified, schoolId, current, command);
          var writeInput = normalise(safeCommand);
          if (writeInput.campusId() != null) schools.requireCampus(schoolId, writeInput.campusId());
          var formValues = new HashMap<String, String>();
          formValues.put("nameEnglish", writeInput.nameEnglish());
          formValues.put("birthday", writeInput.birthday());
          formValues.put("certCode", writeInput.certCode());
          formValues.put("phone", writeInput.phone());
          formValues.put("email", writeInput.email());
          var contactsForValidation = writeInput.contacts();
          formValues.put(
              "guardianName",
              contactsForValidation.stream()
                  .map(Contact::name)
                  .filter(Objects::nonNull)
                  .findFirst()
                  .orElse(null));
          formValues.put(
              "guardianPhone",
              contactsForValidation.stream()
                  .map(Contact::phone)
                  .filter(Objects::nonNull)
                  .findFirst()
                  .orElse(null));
          formPolicies.validateExistingValues(scope.tenantId(), schoolId, formValues);
          var changed = new LinkedHashSet<String>();
          for (var field :
              List.of(
                  "name",
                  "name_english",
                  "sex",
                  "birthday",
                  "cert_type",
                  "cert_code",
                  "phone",
                  "email",
                  "campus_id",
                  "status"))
            if (!Objects.equals(current.get(field), column(writeInput, field))) changed.add(field);
          int updated =
              sql.execute(
                  "update archive.student set name=?,name_english=?,sex=?,birthday=?,cert_type=?,"
                      + "cert_code=?,phone=?,email=?,campus_id=?,campus_kind=?,status=?,"
                      + "version=version+1,updated_at=CURRENT_TIMESTAMP where id=? and version=?",
                  writeInput.name(),
                  writeInput.nameEnglish(),
                  writeInput.sex(),
                  dateOf(writeInput.birthday()),
                  writeInput.certType(),
                  writeInput.certCode(),
                  writeInput.phone(),
                  writeInput.email(),
                  writeInput.campusId(),
                  writeInput.campusId() == null ? null : "CAMPUS",
                  writeInput.status(),
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new StudentConflict("VERSION_CONFLICT");
          var oldContacts =
              currentContactInputs(scope.tenantId(), id).stream()
                  .map(this::normaliseContact)
                  .toList();
          if (!oldContacts.equals(writeInput.contacts())) changed.add("contacts");
          replaceContacts(scope.tenantId(), id, writeInput.contacts());
          audit(
              scope,
              "STUDENT_UPDATED",
              id,
              schoolId,
              String.join(",", changed),
              updateDetail(current, writeInput, changed));
          return profile(verified, id, requireReadable(verified, id, true));
        });
  }

  // ---------------------------------------------------------------- 内部

  @Override
  public StudentProfile changeStatus(UUID id, ChangeStudentStatus command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return changeStatusWithTrace(id, command);
    }
  }

  @Override
  public StudentProfile reviewStudent(UUID id, StudentReview command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return reviewWithTrace(id, command);
    }
  }

  @Override
  public StudentProfile assignOwner(UUID id, AssignStudent command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null
          || command == null
          || command.requestId() == null
          || command.expectedVersion() == null
          || (command.ownerAccountId() == null) != Boolean.TRUE.equals(command.clearOwner())
          || command.expectedVersion() < 0) throw new IllegalArgumentException("需要学员、请求身份、版本和负责人");
      var reason = command.reason() == null ? null : command.reason().strip();
      if (reason == null || reason.isEmpty() || reason.length() > 200)
        throw new IllegalArgumentException("分派原因必填且不能超过 200 字");
      var assign = actors.requireAction("STUDENT_ASSIGN");
      var scope = actors.requireResourceScope("STUDENT");
      if (!assign.tenantId().equals(scope.tenantId())
          || !assign.accountId().equals(scope.accountId()))
        throw new AccessDeniedException("学员分派权限不匹配");
      var fingerprint =
          fingerprint(
              id.toString(),
              Long.toString(command.expectedVersion()),
              Objects.toString(command.ownerAccountId(), "UNASSIGNED"),
              reason);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verifiedAssign = actors.requireActionInTransaction("STUDENT_ASSIGN");
            var verifiedScope = actors.requireResourceScopeInTransaction("STUDENT");
            if (!verifiedAssign.accountId().equals(verifiedScope.accountId())
                || !verifiedAssign.tenantId().equals(verifiedScope.tenantId()))
              throw new AccessDeniedException("学员分派权限不匹配");
            var existing =
                sql.fetchOne(
                    "select student_id,fingerprint from archive.student_assignment_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    scope.tenantId(),
                    scope.accountId(),
                    command.requestId());
            if (existing != null) {
              if (!fingerprint.equals(existing.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              var previousStudent = existing.get("student_id", UUID.class);
              return profile(
                  verifiedScope,
                  previousStudent,
                  requireReadable(verifiedScope, previousStudent, true));
            }
            var current = requireReadable(verifiedScope, id, true);
            requireUnmerged(current);
            var schoolId = current.get("school_id", UUID.class);
            if (!verifiedAssign.schools().contains(schoolId))
              throw new AccessDeniedException("无该校学员分派权限");
            if (!"ACTIVE".equals(current.get("status", String.class)))
              throw new StudentConflict("STUDENT_NOT_ACTIVE");
            if (current.get("version", Long.class) != command.expectedVersion())
              throw new StudentConflict("VERSION_CONFLICT");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能分派学员");
            var previousOwner = current.get("owner_id", UUID.class);
            if (Objects.equals(command.ownerAccountId(), previousOwner))
              throw new StudentConflict("OWNER_UNCHANGED");
            if (command.ownerAccountId() != null
                && !organizationQueries.isActiveStudentAssignee(schoolId, command.ownerAccountId()))
              throw new StudentConflict("ASSIGNEE_NOT_ACTIVE_IN_SCHOOL");
            int updated =
                sql.execute(
                    "update archive.student set owner_id=?,version=version+1,"
                        + "updated_at=CURRENT_TIMESTAMP where id=? and version=?",
                    command.ownerAccountId(),
                    id,
                    command.expectedVersion());
            if (updated != 1) throw new StudentConflict("VERSION_CONFLICT");
            writeOwnerHistory(verifiedScope, id, previousOwner, command.ownerAccountId(), reason);
            sql.execute(
                "insert into archive.student_assignment_request(tenant_id,actor_id,request_id,"
                    + "student_id,fingerprint) values (?,?,?,?,?)",
                scope.tenantId(),
                scope.accountId(),
                command.requestId(),
                id,
                fingerprint);
            audit(
                scope,
                "STUDENT_ASSIGNED",
                id,
                schoolId,
                command.ownerAccountId() == null ? "owner_cleared" : "owner_changed");
            return profile(verifiedScope, id, requireReadable(verifiedScope, id));
          });
    }
  }

  private void writeOwnerHistory(
      ResourceScope actor, UUID studentId, UUID previous, UUID next, String reason) {
    sql.execute(
        "insert into archive.student_owner_assignment(tenant_id,student_id,from_account_id,"
            + "to_account_id,reason,actor_id) values (?,?,?,?,?,?)",
        actor.tenantId(),
        studentId,
        previous,
        next,
        reason,
        actor.accountId());
  }

  @Override
  public StudentMergeResult merge(UUID sourceId, MergeStudent command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (sourceId == null
          || command == null
          || command.requestId() == null
          || command.primaryStudentId() == null
          || command.expectedSourceVersion() == null
          || command.expectedPrimaryVersion() == null)
        throw new IllegalArgumentException("需要源学员、主档、请求身份和版本");
      if (sourceId.equals(command.primaryStudentId()))
        throw new IllegalArgumentException("源学员与主档不能相同");
      var reason = command.reason() == null ? null : command.reason().strip();
      if (reason == null || reason.isEmpty() || reason.length() > 200)
        throw new IllegalArgumentException("合并原因必填且不能超过 200 字");
      var scope = actors.requireResourceScope("STUDENT");
      var fingerprint =
          fingerprint(
              "MERGE",
              sourceId.toString(),
              command.primaryStudentId().toString(),
              command.expectedSourceVersion().toString(),
              command.expectedPrimaryVersion().toString(),
              reason);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            sql.fetch(
                "select id from archive.student where id in (?,?) order by id for update",
                sourceId,
                command.primaryStudentId());
            var existing =
                sql.fetchOne(
                    "select action,merge_id,fingerprint,source_student_id from archive.student_merge_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (existing != null) {
              if (!"MERGE".equals(existing.get("action", String.class))
                  || !fingerprint.equals(existing.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              var existingMergeId = existing.get("merge_id", UUID.class);
              var existingMerge =
                  sql.fetchOne(
                      "select primary_student_id from archive.student_merge where id=? and tenant_id=?",
                      existingMergeId,
                      verified.tenantId());
              if (existingMerge == null) throw new StudentConflict("MERGE_RESULT_NOT_FOUND");
              requireReadable(verified, existing.get("source_student_id", UUID.class), true);
              requireReadable(verified, existingMerge.get("primary_student_id", UUID.class), true);
              return mergeResult(existingMergeId);
            }
            var source = requireReadable(verified, sourceId, true);
            var primary = requireReadable(verified, command.primaryStudentId(), true);
            var schoolId = source.get("school_id", UUID.class);
            if (!verified.maintainableSchoolIds().contains(schoolId)
                || !verified.maintainableSchoolIds().contains(primary.get("school_id", UUID.class)))
              throw new AccessDeniedException("无学员档案维护权限");
            if (!Objects.equals(schoolId, primary.get("school_id", UUID.class)))
              throw new StudentConflict("SCHOOL_MISMATCH");
            if (!Objects.equals(
                source.get("owner_id", UUID.class), primary.get("owner_id", UUID.class)))
              throw new StudentConflict("OWNER_MISMATCH");
            if (!"ACTIVE".equals(source.get("status", String.class))
                || !"ACTIVE".equals(primary.get("status", String.class)))
              throw new StudentConflict("STUDENT_NOT_ACTIVE");
            if (source.get("merged_into_id", UUID.class) != null
                || primary.get("merged_into_id", UUID.class) != null)
              throw new StudentConflict("STUDENT_ALREADY_MERGED");
            if (!source.get("version", Long.class).equals(command.expectedSourceVersion())
                || !primary.get("version", Long.class).equals(command.expectedPrimaryVersion()))
              throw new StudentConflict("VERSION_CONFLICT");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能合并学员档案");
            var blockers =
                mergeGuards.stream()
                    .map(guard -> guard.blocker(sourceId))
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            if (!blockers.isEmpty()) throw new StudentConflict("MERGE_HAS_LINKED_FACTS");
            if (sql.fetchExists(
                sql.selectOne().from("archive.student").where("merged_into_id=?", sourceId)))
              throw new StudentConflict("MERGE_SOURCE_HAS_CHILDREN");
            var mergeId = UUID.randomUUID();
            int updated =
                sql.execute(
                    "update archive.student set merged_into_id=?,merged_at=CURRENT_TIMESTAMP,"
                        + "version=version+1,updated_at=CURRENT_TIMESTAMP where id=? and version=?"
                        + " and merged_into_id is null",
                    command.primaryStudentId(),
                    sourceId,
                    command.expectedSourceVersion());
            if (updated != 1) throw new StudentConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into archive.student_merge(id,tenant_id,source_student_id,primary_student_id,"
                    + "actor_id,reason) values (?,?,?,?,?,?)",
                mergeId,
                verified.tenantId(),
                sourceId,
                command.primaryStudentId(),
                verified.accountId(),
                reason);
            mergeStudentContacts(
                verified.tenantId(), mergeId, sourceId, command.primaryStudentId());
            sql.execute(
                "update archive.student set version=version+1,updated_at=CURRENT_TIMESTAMP"
                    + " where id=? and tenant_id=?",
                command.primaryStudentId(),
                verified.tenantId());
            sql.execute(
                "insert into archive.student_merge_request(tenant_id,actor_id,request_id,"
                    + "source_student_id,action,merge_id,fingerprint) values (?,?,?,?,'MERGE',?,?)",
                verified.tenantId(),
                verified.accountId(),
                command.requestId(),
                sourceId,
                mergeId,
                fingerprint);
            audit(
                verified,
                "STUDENT_MERGED",
                sourceId,
                schoolId,
                "primary=" + command.primaryStudentId());
            return mergeResult(mergeId);
          });
    }
  }

  @Override
  public StudentMergeResult reverseMerge(UUID sourceId, ReverseStudentMerge command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (sourceId == null
          || command == null
          || command.requestId() == null
          || command.expectedSourceVersion() == null)
        throw new IllegalArgumentException("需要源学员、请求身份和版本");
      var reason = command.reason() == null ? null : command.reason().strip();
      if (reason == null || reason.isEmpty() || reason.length() > 200)
        throw new IllegalArgumentException("撤销原因必填且不能超过 200 字");
      var scope = actors.requireResourceScope("STUDENT");
      var fingerprint =
          fingerprint(
              "REVERSE", sourceId.toString(), command.expectedSourceVersion().toString(), reason);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var existing =
                sql.fetchOne(
                    "select action,merge_id,fingerprint,source_student_id from archive.student_merge_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (existing != null) {
              if (!"REVERSE".equals(existing.get("action", String.class))
                  || !fingerprint.equals(existing.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              requireReadable(verified, existing.get("source_student_id", UUID.class), true);
              var existingMergeId = existing.get("merge_id", UUID.class);
              var existingMerge =
                  sql.fetchOne(
                      "select primary_student_id from archive.student_merge where id=? and tenant_id=?",
                      existingMergeId,
                      verified.tenantId());
              if (existingMerge == null) throw new StudentConflict("MERGE_RESULT_NOT_FOUND");
              requireReadable(verified, existingMerge.get("primary_student_id", UUID.class), true);
              return mergeResult(existingMergeId);
            }
            var source = requireReadable(verified, sourceId, true);
            var schoolId = source.get("school_id", UUID.class);
            if (!verified.maintainableSchoolIds().contains(schoolId))
              throw new AccessDeniedException("无学员档案维护权限");
            if (!command.expectedSourceVersion().equals(source.get("version", Long.class)))
              throw new StudentConflict("VERSION_CONFLICT");
            var merge =
                sql.fetchOne(
                    "select id,primary_student_id from archive.student_merge"
                        + " where source_student_id=? and reversed_at is null for update",
                    sourceId);
            if (merge == null
                || !Objects.equals(
                    merge.get("primary_student_id", UUID.class),
                    source.get("merged_into_id", UUID.class)))
              throw new StudentConflict("MERGE_NOT_ACTIVE");
            if (!mergeGuards.stream()
                .map(guard -> guard.blocker(sourceId))
                .filter(Objects::nonNull)
                .toList()
                .isEmpty()) throw new StudentConflict("MERGE_HAS_LINKED_FACTS");
            restoreStudentContacts(
                verified.tenantId(),
                merge.get("id", UUID.class),
                sourceId,
                merge.get("primary_student_id", UUID.class));
            sql.execute(
                "update archive.student set version=version+1,updated_at=CURRENT_TIMESTAMP"
                    + " where id=? and tenant_id=?",
                merge.get("primary_student_id", UUID.class),
                verified.tenantId());
            var updated =
                sql.execute(
                    "update archive.student set merged_into_id=null,merged_at=null,version=version+1,"
                        + "updated_at=CURRENT_TIMESTAMP where id=? and version=? and merged_into_id=?",
                    sourceId,
                    command.expectedSourceVersion(),
                    merge.get("primary_student_id", UUID.class));
            if (updated != 1) throw new StudentConflict("VERSION_CONFLICT");
            sql.execute(
                "update archive.student_merge set reversed_at=CURRENT_TIMESTAMP,reversed_by=?,"
                    + "reverse_reason=? where id=? and reversed_at is null",
                verified.accountId(),
                reason,
                merge.get("id", UUID.class));
            sql.execute(
                "insert into archive.student_merge_request(tenant_id,actor_id,request_id,"
                    + "source_student_id,action,merge_id,fingerprint) values (?,?,?,?,'REVERSE',?,?)",
                verified.tenantId(),
                verified.accountId(),
                command.requestId(),
                sourceId,
                merge.get("id", UUID.class),
                fingerprint);
            audit(verified, "STUDENT_MERGE_REVERSED", sourceId, schoolId, "reason_recorded");
            return mergeResult(merge.get("id", UUID.class));
          });
    }
  }

  @Override
  public List<StudentMergeHistory> mergeHistory(UUID primaryStudentId) {
    if (primaryStudentId == null) throw new IllegalArgumentException("需要主档学员");
    var scope = actors.requireResourceScope("STUDENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var primary = requireReadable(scope, primaryStudentId);
          var schoolId = primary.get("school_id", UUID.class);
          return sql.fetch(
                  MERGE_RECORD_SELECT
                      + " where m.primary_student_id=? order by m.created_at desc,m.id",
                  primaryStudentId)
              .map(this::mergeRecord);
        });
  }

  @Override
  public StudentMergePage mergeRecords(
      UUID schoolId, String from, String to, String status, int page, int size) {
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var window = mergeWindow(from, to, status);
    var scope = actors.requireResourceScope("STUDENT");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的学员读取权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var args = new ArrayList<Object>();
          args.add(scope.tenantId());
          args.add(schoolId);
          args.addAll(window.args());
          long total =
              sql.fetchOne(
                      "select count(*) from archive.student_merge m join archive.student p"
                          + " on p.id=m.primary_student_id and p.tenant_id=m.tenant_id"
                          + mergeWhere(window),
                      args.toArray())
                  .get(0, Long.class);
          var pageArgs = new ArrayList<>(args);
          pageArgs.add(size);
          pageArgs.add((long) page * size);
          var items =
              sql.fetch(
                      MERGE_RECORD_SELECT
                          + mergeWhere(window)
                          + " order by m.created_at desc,m.id"
                          + " limit ? offset ?",
                      pageArgs.toArray())
                  .map(this::mergeRecord);
          return new StudentMergePage(items, page, size, total);
        });
  }

  @Override
  public String mergeRecordsCsv(UUID schoolId, String from, String to, String status) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var window = mergeWindow(from, to, status);
    var scope = actors.requireResourceScope("STUDENT");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的学员读取权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var args = new ArrayList<Object>();
          args.add(scope.tenantId());
          args.add(schoolId);
          args.addAll(window.args());
          var rows =
              sql.fetch(
                      MERGE_RECORD_SELECT
                          + mergeWhere(window)
                          + " order by m.created_at desc,m.id limit 5001",
                      args.toArray())
                  .map(this::mergeRecord);
          org.teraschool.platform.api.CsvExport.requireComplete(rows.size());
          var csv = new StringBuilder();
          csv.append("合并时间,原档学员号,原档姓名,主档学员号,主档姓名,操作人,合并原因,状态,撤销时间,撤销人,撤销原因").append(NEWLINE);
          for (var row : rows)
            csv.append(cell(row.mergedAt()))
                .append(',')
                .append(cell(row.sourceStudentNo()))
                .append(',')
                .append(cell(row.sourceName()))
                .append(',')
                .append(cell(row.primaryStudentNo()))
                .append(',')
                .append(cell(row.primaryName()))
                .append(',')
                .append(cell(row.operatorName()))
                .append(',')
                .append(cell(row.reason()))
                .append(',')
                .append(row.reversedAt() == null ? "有效" : "已撤销")
                .append(',')
                .append(cell(row.reversedAt()))
                .append(',')
                .append(cell(row.reversedByName()))
                .append(',')
                .append(cell(row.reverseReason()))
                .append(NEWLINE);
          audit(scope, "STUDENT_EXPORTED", schoolId, schoolId, "merge_records=" + rows.size());
          return csv.toString();
        });
  }

  private static final String MERGE_RECORD_SELECT =
      "select m.id,m.source_student_id,s.student_no as source_no,s.name as source_name,"
          + "s.version as source_version,m.primary_student_id,p.student_no as primary_no,"
          + "p.name as primary_name,operator.login as operator_login,m.reason,m.created_at,"
          + "m.reversed_at,reverser.login as reversed_login,m.reverse_reason"
          + " from archive.student_merge m"
          + " join archive.student s on s.id=m.source_student_id and s.tenant_id=m.tenant_id"
          + " join archive.student p on p.id=m.primary_student_id and p.tenant_id=m.tenant_id"
          + " left join identity.account operator on operator.tenant_id=m.tenant_id"
          + " and operator.id=m.actor_id"
          + " left join identity.account reverser on reverser.tenant_id=m.tenant_id"
          + " and reverser.id=m.reversed_by";

  private static String mergeWhere(MergeWindow window) {
    return " where m.tenant_id=? and p.school_id=?" + window.where();
  }

  private record MergeWindow(String where, List<Object> args) {}

  private static MergeWindow mergeWindow(String from, String to, String status) {
    var where = new StringBuilder();
    var args = new ArrayList<Object>();
    var start = mergeDate(from);
    var end = mergeDate(to);
    if (start != null) {
      where.append(" and m.created_at>=?").append("::date");
      args.add(start.toString());
    }
    if (end != null) {
      where.append(" and m.created_at<(?::date + 1)");
      args.add(end.toString());
    }
    var cleanStatus = status == null ? "" : status.strip().toUpperCase(Locale.ROOT);
    if (!Set.of("", "ACTIVE", "REVERSED").contains(cleanStatus))
      throw new IllegalArgumentException("合并状态无效");
    if ("ACTIVE".equals(cleanStatus)) where.append(" and m.reversed_at is null");
    if ("REVERSED".equals(cleanStatus)) where.append(" and m.reversed_at is not null");
    return new MergeWindow(where.toString(), args);
  }

  private static LocalDate mergeDate(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException("日期格式无效");
    }
  }

  private StudentMergeHistory mergeRecord(Record row) {
    var reversedAt = row.get("reversed_at", java.time.OffsetDateTime.class);
    return new StudentMergeHistory(
        row.get("id", UUID.class),
        row.get("source_student_id", UUID.class),
        row.get("source_no", String.class),
        row.get("source_name", String.class),
        row.get("source_version", Long.class),
        row.get("primary_student_id", UUID.class),
        row.get("primary_no", String.class),
        row.get("primary_name", String.class),
        row.get("operator_login", String.class),
        row.get("reason", String.class),
        row.get("created_at", java.time.OffsetDateTime.class).toString(),
        reversedAt == null ? null : reversedAt.toString(),
        row.get("reversed_login", String.class),
        row.get("reverse_reason", String.class));
  }

  private StudentMergeResult mergeResult(UUID mergeId) {
    var row =
        sql.fetchOne(
            "select m.id,m.source_student_id,m.primary_student_id,s.student_no,s.name,s.version as source_version,"
                + "p.version as primary_version,m.created_at from archive.student_merge m"
                + " join archive.student s on s.id=m.source_student_id and s.tenant_id=m.tenant_id"
                + " join archive.student p on p.id=m.primary_student_id and p.tenant_id=m.tenant_id"
                + " where m.id=?",
            mergeId);
    if (row == null) throw new StudentConflict("MERGE_NOT_FOUND");
    return new StudentMergeResult(
        mergeId,
        row.get("source_student_id", UUID.class),
        row.get("primary_student_id", UUID.class),
        row.get("student_no", String.class),
        row.get("name", String.class),
        row.get("source_version", Long.class),
        row.get("primary_version", Long.class),
        row.get("created_at", java.time.OffsetDateTime.class).toString());
  }

  private void mergeStudentContacts(
      UUID tenantId, UUID mergeId, UUID sourceStudentId, UUID primaryStudentId) {
    var sourceContacts =
        sql.fetch(
            "select contact_id,relation,is_primary,position from archive.student_contact"
                + " where tenant_id=? and student_id=? order by contact_id for update",
            tenantId,
            sourceStudentId);
    boolean primaryAlreadyHasPrimary =
        sql.fetchExists(
            sql.selectOne()
                .from("archive.student_contact")
                .where("tenant_id=? and student_id=? and is_primary", tenantId, primaryStudentId));
    for (var sourceContact : sourceContacts) {
      var contactId = sourceContact.get("contact_id", UUID.class);
      var target =
          sql.fetchOne(
              "select relation,is_primary,position from archive.student_contact"
                  + " where tenant_id=? and student_id=? and contact_id=? for update",
              tenantId,
              primaryStudentId,
              contactId);
      boolean targetAdded = target == null;
      Boolean targetPrimary = null;
      Integer targetPosition = null;
      if (targetAdded) {
        targetPrimary = sourceContact.get("is_primary", Boolean.class) && !primaryAlreadyHasPrimary;
        targetPosition = sourceContact.get("position", Integer.class);
      } else if (!Objects.equals(
          target.get("relation", String.class), sourceContact.get("relation", String.class))) {
        throw new StudentConflict("MERGE_CONTACT_RELATION_CONFLICT");
      }
      sql.execute(
          "insert into archive.student_merge_contact(tenant_id,merge_id,contact_id,source_relation,"
              + "source_is_primary,source_position,target_added,target_is_primary,target_position)"
              + " values (?,?,?,?,?,?,?,?,?)",
          tenantId,
          mergeId,
          contactId,
          sourceContact.get("relation", String.class),
          sourceContact.get("is_primary", Boolean.class),
          sourceContact.get("position", Integer.class),
          targetAdded,
          targetPrimary,
          targetPosition);
      if (targetAdded) {
        sql.execute(
            "insert into archive.student_contact(tenant_id,student_id,contact_id,relation,is_primary,position)"
                + " values (?,?,?,?,?,?)",
            tenantId,
            primaryStudentId,
            contactId,
            sourceContact.get("relation", String.class),
            targetPrimary,
            targetPosition);
        primaryAlreadyHasPrimary |= targetPrimary;
      }
      sql.execute(
          "delete from archive.student_contact where tenant_id=? and student_id=? and contact_id=?",
          tenantId,
          sourceStudentId,
          contactId);
    }
  }

  private void restoreStudentContacts(
      UUID tenantId, UUID mergeId, UUID sourceStudentId, UUID primaryStudentId) {
    var contacts =
        sql.fetch(
            "select contact_id,source_relation,source_is_primary,source_position,target_added,"
                + "target_is_primary,target_position from archive.student_merge_contact"
                + " where tenant_id=? and merge_id=? order by contact_id",
            tenantId,
            mergeId);
    for (var contact : contacts) {
      var contactId = contact.get("contact_id", UUID.class);
      if (contact.get("target_added", Boolean.class)) {
        var target =
            sql.fetchOne(
                "select relation,is_primary,position from archive.student_contact"
                    + " where tenant_id=? and student_id=? and contact_id=? for update",
                tenantId,
                primaryStudentId,
                contactId);
        if (target != null
            && (!Objects.equals(
                    target.get("relation", String.class),
                    contact.get("source_relation", String.class))
                || !Objects.equals(
                    target.get("is_primary", Boolean.class),
                    contact.get("target_is_primary", Boolean.class))
                || !Objects.equals(
                    target.get("position", Integer.class),
                    contact.get("target_position", Integer.class))))
          throw new StudentConflict("MERGE_CONTACT_CHANGED");
        if (target != null)
          sql.execute(
              "delete from archive.student_contact where tenant_id=? and student_id=? and contact_id=?",
              tenantId,
              primaryStudentId,
              contactId);
      }
      sql.execute(
          "insert into archive.student_contact(tenant_id,student_id,contact_id,relation,is_primary,position)"
              + " values (?,?,?,?,?,?)",
          tenantId,
          sourceStudentId,
          contactId,
          contact.get("source_relation", String.class),
          contact.get("source_is_primary", Boolean.class),
          contact.get("source_position", Integer.class));
    }
  }

  /**
   * 只变更启停状态。
   *
   * <p>没有敏感字段权限的账号只能看到脱敏值，整套提交会把脱敏值写成权威字段；状态变更因此只接受版本与目标状态。
   */
  private StudentProfile changeStatusWithTrace(UUID id, ChangeStudentStatus command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要学员和版本");
    if (command.expectedVersion() < 0) throw new IllegalArgumentException("版本无效");
    var status =
        command.status() == null ? null : command.status().strip().toUpperCase(Locale.ROOT);
    if (status == null || !STATUS.contains(status)) throw new IllegalArgumentException("状态无效");
    var scope = actors.requireResourceScope("STUDENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("STUDENT");
          var current = requireReadable(verified, id, true);
          requireUnmerged(current);
          var schoolId = current.get("school_id", UUID.class);
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无学员档案维护权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能修改学员档案");
          int updated =
              sql.execute(
                  "update archive.student set status=?,version=version+1,updated_at=CURRENT_TIMESTAMP"
                      + " where id=? and version=?",
                  status,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new StudentConflict("VERSION_CONFLICT");
          audit(
              scope,
              "STUDENT_UPDATED",
              id,
              schoolId,
              "status",
              changeDetail("status", text(current.get("status")), status));
          return profile(verified, id, requireReadable(verified, id));
        });
  }

  /**
   * 学员档案审核。
   *
   * <p>审核版本与资料版本分开：审核只推进 {@code review_version}，不改资料内容，因此同一份资料可以在多次审核之间保持
   * 清晰的历史。撤销已通过结论前先问各域是否有报名等业务事实，避免历史报名与“未审核”状态互相矛盾。
   */
  private StudentProfile reviewWithTrace(UUID id, StudentReview command) {
    if (id == null || command == null) throw new IllegalArgumentException("需要学员和审核命令");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求编号");
    if (command.expectedVersion() == null || command.expectedVersion() < 0)
      throw new IllegalArgumentException("审核版本无效");
    var decision =
        command.decision() == null ? "" : command.decision().strip().toUpperCase(Locale.ROOT);
    if (!REVIEW_DECISIONS.contains(decision)) throw new IllegalArgumentException("审核结论无效");
    var reason = text(command.reason());
    if (reason != null) {
      reason = reason.strip();
      if (reason.isEmpty()) reason = null;
    }
    if (reason != null && reason.length() > 500) throw new IllegalArgumentException("无效原因过长");
    if ("REJECT".equals(decision) && reason == null)
      throw new IllegalArgumentException("标记无效必须填写原因");
    var target =
        switch (decision) {
          case "APPROVE" -> "APPROVED";
          case "REJECT" -> "INVALID";
          default -> "PENDING";
        };
    var reviewReason = "INVALID".equals(target) ? reason : null;
    var scope = actors.requireResourceScope("STUDENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("STUDENT");
          var permission = actors.requireActionInTransaction("STUDENT_REVIEW");
          var current = requireReadable(verified, id, false);
          requireUnmerged(current);
          var schoolId = current.get("school_id", UUID.class);
          if (!permission.schools().contains(schoolId))
            throw new AccessDeniedException("无学员档案审核权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能审核学员档案");
          var fingerprint =
              fingerprint(
                  id.toString(), decision, reviewReason, String.valueOf(command.expectedVersion()));
          var previous =
              sql.fetchOne(
                  "select student_id,fingerprint from archive.student_review_request"
                      + " where tenant_id=? and request_id=?",
                  scope.tenantId(),
                  command.requestId());
          if (previous != null) {
            if (!id.equals(previous.get("student_id", UUID.class))
                || !fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new StudentConflict("IDEMPOTENCY_MISMATCH");
            return profile(verified, id, requireReadable(verified, id));
          }
          var currentStatus = text(current.get("review_status"));
          if (target.equals(currentStatus)) throw new StudentConflict("INVALID_REVIEW_TRANSITION");
          if ("APPROVED".equals(currentStatus)) {
            for (var guard : reviewGuards)
              if (guard.blockReason(id) != null)
                throw new StudentConflict("STUDENT_HAS_ENROLLMENTS");
          }
          int updated =
              sql.execute(
                  "update archive.student set review_status=?,reviewed_at=CURRENT_TIMESTAMP,"
                      + "reviewed_by=?,invalid_reason=?,review_version=review_version+1,"
                      + "updated_at=CURRENT_TIMESTAMP where id=? and review_version=?",
                  target,
                  verified.accountId(),
                  reviewReason,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new StudentConflict("VERSION_CONFLICT");
          sql.execute(
              "insert into archive.student_review_request"
                  + "(tenant_id,request_id,student_id,actor_id,fingerprint)"
                  + " values (?,?,?,?,?)",
              scope.tenantId(),
              command.requestId(),
              id,
              verified.accountId(),
              fingerprint);
          audit(
              scope,
              "STUDENT_REVIEWED",
              id,
              schoolId,
              "review_status",
              changeDetail("review_status", currentStatus, target));
          return profile(verified, id, requireReadable(verified, id));
        });
  }

  private record Normalised(
      UUID campusId,
      String name,
      String nameEnglish,
      String sex,
      String birthday,
      String certType,
      String certCode,
      String phone,
      String email,
      String status,
      List<Contact> contacts) {}

  private record Contact(
      String name,
      String relation,
      String phone,
      String phoneAlt,
      String email,
      String wechat,
      boolean primary) {}

  /** 未获敏感字段权限时沿用数据库原值，避免脱敏响应或隐藏控件覆盖原档。 */
  private UpdateStudent preserveUnreadableFields(
      ResourceScope scope, UUID schoolId, Record current, UpdateStudent input) {
    var storedBirthday = Objects.toString(current.get("birthday", LocalDate.class), null);
    var birthday =
        canReadField(scope, schoolId, "STUDENT_BIRTHDAY") || storedBirthday == null
            ? input.birthday()
            : storedBirthday;
    var storedCertType = current.get("cert_type", String.class);
    var storedCertCode = current.get("cert_code", String.class);
    var storedPhone = current.get("phone", String.class);
    var storedEmail = current.get("email", String.class);
    var contacts =
        preserveUnreadableContactFields(
            scope, schoolId, current.get("id", UUID.class), input.contacts());
    return new UpdateStudent(
        input.expectedVersion(),
        input.campusId(),
        input.name(),
        input.nameEnglish(),
        input.sex(),
        birthday,
        canReadField(scope, schoolId, "STUDENT_CERT") || storedCertType == null
            ? input.certType()
            : storedCertType,
        canReadField(scope, schoolId, "STUDENT_CERT") || storedCertCode == null
            ? input.certCode()
            : storedCertCode,
        canReadField(scope, schoolId, "STUDENT_PHONE") || storedPhone == null
            ? input.phone()
            : storedPhone,
        canReadField(scope, schoolId, "STUDENT_EMAIL") || storedEmail == null
            ? input.email()
            : storedEmail,
        input.status(),
        contacts,
        input.confirmDuplicate());
  }

  /** 遮住的联系人电话/邮箱沿用原值；可读字段和新建联系人仍按本次维护输入处理。 */
  private List<StudentContactInput> preserveUnreadableContactFields(
      ResourceScope scope, UUID schoolId, UUID studentId, List<StudentContactInput> requested) {
    var stored = currentContactInputs(scope.tenantId(), studentId);
    boolean phoneReadable = canReadField(scope, schoolId, "CONTACT_PHONE");
    boolean emailReadable = canReadField(scope, schoolId, "STUDENT_EMAIL");
    if (stored.isEmpty() || (phoneReadable && emailReadable)) return requested;
    var result = new ArrayList<StudentContactInput>(requested.size());
    for (int index = 0; index < requested.size(); index++) {
      var input = requested.get(index);
      if (index >= stored.size()) {
        result.add(input);
        continue;
      }
      var original = stored.get(index);
      result.add(
          new StudentContactInput(
              input.name(),
              input.relation(),
              phoneReadable || original.phone() == null ? input.phone() : original.phone(),
              phoneReadable || original.phoneAlt() == null ? input.phoneAlt() : original.phoneAlt(),
              emailReadable || original.email() == null ? input.email() : original.email(),
              phoneReadable || original.wechat() == null ? input.wechat() : original.wechat(),
              input.primary()));
    }
    return List.copyOf(result);
  }

  private List<StudentContactInput> currentContactInputs(UUID tenantId, UUID studentId) {
    return sql.fetch(
            "select c.name,sc.relation,c.phone,c.phone_alt,c.email,c.wechat,sc.is_primary"
                + " from archive.student_contact sc join archive.contact c"
                + " on c.tenant_id=sc.tenant_id and c.id=sc.contact_id"
                + " where sc.tenant_id=? and sc.student_id=? order by sc.position,c.name",
            tenantId,
            studentId)
        .map(
            row ->
                new StudentContactInput(
                    row.get("name", String.class),
                    row.get("relation", String.class),
                    row.get("phone", String.class),
                    row.get("phone_alt", String.class),
                    row.get("email", String.class),
                    row.get("wechat", String.class),
                    row.get("is_primary", Boolean.class)));
  }

  private Contact normaliseContact(StudentContactInput input) {
    return contacts(List.of(input)).get(0);
  }

  boolean canReadField(ResourceScope scope, UUID schoolId, String field) {
    if (fieldAccess.deniedFields(scope.accountId(), schoolId).contains(field)) return false;
    if ("CONTACT_PHONE".equals(field)
        && !displayOptions
            .effective(scope.tenantId(), scope.accountId(), schoolId)
            .choice()
            .guardianPhoneVisible()) return false;
    return scope.sensitiveSchoolIds().contains(schoolId)
        || fieldAccess.readableFields(scope.accountId(), schoolId).contains(field);
  }

  private Normalised normalise(CreateStudent command) {
    return normalise(
        command.campusId(),
        command.name(),
        command.nameEnglish(),
        command.sex(),
        command.birthday(),
        command.certType(),
        command.certCode(),
        command.phone(),
        command.email(),
        "ACTIVE",
        command.contacts());
  }

  private Normalised normalise(UpdateStudent command) {
    return normalise(
        command.campusId(),
        command.name(),
        command.nameEnglish(),
        command.sex(),
        command.birthday(),
        command.certType(),
        command.certCode(),
        command.phone(),
        command.email(),
        command.status(),
        command.contacts());
  }

  /** 结构与业务校验集中在一处，任何入口都无法提交绕过校验的值。 */
  private Normalised normalise(
      UUID campusId,
      String name,
      String nameEnglish,
      String sex,
      String birthday,
      String certType,
      String certCode,
      String phone,
      String email,
      String status,
      List<StudentContactInput> contacts) {
    var cleanName = text(name, 50, "学员姓名");
    if (cleanName == null) throw new IllegalArgumentException("学员姓名必填");
    var cleanSex = upper(sex, SEX, "UNKNOWN", "性别无效");
    var cleanStatus = upper(status, STATUS, "ACTIVE", "状态无效");
    var cleanBirthday = birthday(birthday);
    var cleanCertType =
        certType == null || certType.isBlank() ? null : certType.toUpperCase(Locale.ROOT);
    if (cleanCertType != null && !CERT_TYPES.contains(cleanCertType))
      throw new IllegalArgumentException("证件类型无效");
    var cleanCertCode = certCode == null || certCode.isBlank() ? null : certCode.strip();
    if (cleanCertCode != null) {
      cleanCertCode = cleanCertCode.toUpperCase(Locale.ROOT);
      if (cleanCertType == null || !CERT_CODE.matcher(cleanCertCode).matches())
        throw new IllegalArgumentException("证件号须为4–40位字母数字，且同时提供证件类型");
    }
    return new Normalised(
        campusId,
        cleanName,
        text(nameEnglish, 50, "英文名"),
        cleanSex,
        cleanBirthday,
        cleanCertType,
        cleanCertCode,
        phone(phone),
        email(email),
        cleanStatus,
        contacts(contacts));
  }

  private String upper(String value, Set<String> allowed, String fallback, String message) {
    var text = value == null ? fallback : value.strip().toUpperCase(Locale.ROOT);
    if (text.isEmpty()) text = fallback;
    if (!allowed.contains(text)) throw new IllegalArgumentException(message);
    return text;
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private String birthday(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      var date = LocalDate.parse(value.strip());
      if (date.getYear() < 1900 || date.isAfter(LocalDate.now()))
        throw new IllegalArgumentException("出生日期超出合理范围");
      return date.toString();
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("出生日期须为 YYYY-MM-DD");
    }
  }

  /** 日期列使用 LocalDate 绑定，字符串只用于接口与摘要。 */
  private LocalDate dateOf(String value) {
    return value == null ? null : LocalDate.parse(value);
  }

  private String phone(String value) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (!PHONE.matcher(text).matches()) throw new IllegalArgumentException("电话格式无效");
    return text;
  }

  private String email(String value) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    // 脱敏值不能被当成新值写回：列表与详情返回的是掩码，提交时必须拒绝。
    if (text.contains("***")) throw new IllegalArgumentException("邮箱疑似脱敏值，不能作为档案内容");
    if (!EMAIL.matcher(text).matches()) throw new IllegalArgumentException("邮箱格式无效");
    return text;
  }

  private List<Contact> contacts(List<StudentContactInput> inputs) {
    if (inputs.size() > MAX_CONTACTS)
      throw new IllegalArgumentException("联系人最多" + MAX_CONTACTS + "位");
    var result = new ArrayList<Contact>();
    boolean declared = inputs.stream().anyMatch(input -> input != null && input.primary());
    // 主要联系人最多一个：数据库唯一索引是最后防线，这里先给出可读的错误。
    if (inputs.stream().filter(input -> input != null && input.primary()).count() > 1)
      throw new IllegalArgumentException("只能有一位主要联系人");
    for (int index = 0; index < inputs.size(); index++) {
      var item = inputs.get(index);
      if (item == null) throw new IllegalArgumentException("联系人不能为空");
      var name = text(item.name(), 50, "联系人姓名");
      if (name == null) throw new IllegalArgumentException("联系人须有姓名");
      var phone = phone(item.phone());
      var email = email(item.email());
      var wechat = text(item.wechat(), 50, "微信");
      if (phone == null && email == null && wechat == null)
        throw new IllegalArgumentException("联系人至少要有电话、邮箱或微信之一");
      // 没有显式主要联系人时，第一位作为默认主要联系人，避免页面默认值不确定。
      result.add(
          new Contact(
              name,
              upper(item.relation(), RELATIONS, "OTHER", "联系人关系无效"),
              phone,
              phone(item.phoneAlt()),
              email,
              wechat,
              declared ? item.primary() : index == 0));
    }
    return result;
  }

  private Object column(Normalised input, String field) {
    return switch (field) {
      case "name" -> input.name();
      case "name_english" -> input.nameEnglish();
      case "sex" -> input.sex();
      case "birthday" -> dateOf(input.birthday());
      case "cert_type" -> input.certType();
      case "cert_code" -> input.certCode();
      case "phone" -> input.phone();
      case "email" -> input.email();
      case "campus_id" -> input.campusId();
      default -> input.status();
    };
  }

  private void requireMaintainable(ResourceScope scope, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId)) throw new AccessDeniedException("无学校读取权限");
    if (!scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无学员档案维护权限");
  }

  private Record requireReadable(ResourceScope scope, UUID id) {
    return requireReadable(scope, id, false);
  }

  private Record requireReadable(ResourceScope scope, UUID id, boolean maintenance) {
    if (scope.readableSchoolIds().isEmpty()) throw new AccessDeniedException("无学员档案读取权限");
    if (maintenance && scope.maintainableSchoolIds().isEmpty())
      throw new AccessDeniedException("无学员档案维护权限");
    var args = new ArrayList<Object>();
    args.add(id);
    args.addAll(scope.readableSchoolIds());
    var readDataScope = studentDataScopeFilter(scope, false);
    var dataScopeSql = new StringBuilder(readDataScope.sql());
    args.addAll(readDataScope.args());
    if (maintenance) {
      var maintainDataScope = studentDataScopeFilter(scope, true);
      dataScopeSql.append(maintainDataScope.sql());
      args.addAll(maintainDataScope.args());
    }
    var row =
        sql.fetchOne(
            "select id,student_no,name,name_english,sex,birthday,cert_type,cert_code,phone,email,"
                + "school_id,campus_id,owner_id,status,version,merged_into_id,merged_at,"
                + "review_status,review_version,invalid_reason,reviewed_at,reviewed_by"
                + " from archive.student s"
                + " where s.id=? and s.school_id in ("
                + marks(scope.readableSchoolIds().size())
                + ")"
                + dataScopeSql,
            args.toArray());
    if (row == null) throw new AccessDeniedException("学员档案不存在或不可访问");
    return row;
  }

  /** 当前范围限制负责人团队或部门时，新建档案归到当前账号，避免创建后立即失去可见性。 */
  private boolean inputOwnerScopeRestricted(
      ResourceScope scope, UUID schoolId, boolean maintenance) {
    if (scope.tenantAdmin()) return false;
    var action = "STUDENT_" + (maintenance ? "MAINTAIN" : "READ");
    return !sql.fetchOne(
            "select exists (select 1 from identity.active_account_permission direct_grant"
                + " where direct_grant.tenant_id=? and direct_grant.account_id=?"
                + " and direct_grant.action=? and direct_grant.school_id=?"
                + " and direct_grant.effect='ALLOW'"
                + " union all select 1 from identity.account_role assignment"
                + " join identity.permission_role role on role.tenant_id=assignment.tenant_id"
                + " and role.id=assignment.role_id and role.active"
                + " join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id"
                + " and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW'"
                + " where assignment.tenant_id=? and assignment.account_id=?"
                + " and assignment.school_id=? and not exists ("
                + " select 1 from identity.role_team_scope configured"
                + " where configured.tenant_id=assignment.tenant_id"
                + " and configured.role_id=assignment.role_id"
                + " and configured.school_id=assignment.school_id"
                + " and configured.resource_kind='STUDENT' and configured.access_level=?)"
                + " and not exists (select 1 from identity.role_department_scope configured_department"
                + " where configured_department.tenant_id=assignment.tenant_id"
                + " and configured_department.role_id=assignment.role_id"
                + " and configured_department.school_id=assignment.school_id"
                + " and configured_department.resource_kind='STUDENT'"
                + " and configured_department.access_level=?))",
            scope.tenantId(),
            scope.accountId(),
            action,
            schoolId,
            action,
            scope.tenantId(),
            scope.accountId(),
            schoolId,
            maintenance ? "MAINTAIN" : "READ",
            maintenance ? "MAINTAIN" : "READ")
        .get(0, Boolean.class);
  }

  private void requireUnmerged(Record row) {
    if (row.get("merged_into_id", UUID.class) != null)
      throw new StudentConflict("STUDENT_ALREADY_MERGED");
  }

  /** 详情读取：返回完整敏感字段时在同一事务写入独立审计，便于事后追溯谁看过。 */
  private StudentProfile profile(ResourceScope scope, UUID studentId, Record row) {
    var schoolId = row.get("school_id", UUID.class);
    var full = scope.sensitiveSchoolIds().contains(schoolId);
    // 字段级授权：功能动作之外再按字段判断；STUDENT_SENSITIVE_READ 视为拥有全部字段。
    var granted = fieldAccess.readableFields(scope.accountId(), schoolId);
    var denied = fieldAccess.deniedFields(scope.accountId(), schoolId);
    var phoneOk = (full || granted.contains("STUDENT_PHONE")) && !denied.contains("STUDENT_PHONE");
    var certOk = (full || granted.contains("STUDENT_CERT")) && !denied.contains("STUDENT_CERT");
    var birthdayOk =
        (full || granted.contains("STUDENT_BIRTHDAY")) && !denied.contains("STUDENT_BIRTHDAY");
    var emailOk = (full || granted.contains("STUDENT_EMAIL")) && !denied.contains("STUDENT_EMAIL");
    var contactPhoneOk =
        (full || granted.contains("CONTACT_PHONE")) && !denied.contains("CONTACT_PHONE");
    // 家长手机号开关在字段权限之后生效：无字段权限时始终脱敏，有权限时才由管理员决定完整或脱敏。
    var contactPhoneFull =
        contactPhoneOk
            && displayOptions
                .effective(scope.tenantId(), scope.accountId(), schoolId)
                .choice()
                .guardianPhoneVisible();
    var readable = new java.util.ArrayList<String>();
    if (phoneOk) readable.add("STUDENT_PHONE");
    if (certOk) readable.add("STUDENT_CERT");
    if (birthdayOk) readable.add("STUDENT_BIRTHDAY");
    if (emailOk) readable.add("STUDENT_EMAIL");
    if (contactPhoneFull) readable.add("CONTACT_PHONE");
    if (!readable.isEmpty())
      audit(
          scope,
          "STUDENT_SENSITIVE_READ",
          studentId,
          schoolId,
          (full ? "ACTION:" : "FIELD:") + String.join(",", readable));
    var maskedFields = new java.util.ArrayList<String>();
    if (!phoneOk) maskedFields.add("STUDENT_PHONE");
    if (!certOk) maskedFields.add("STUDENT_CERT");
    if (!birthdayOk) maskedFields.add("STUDENT_BIRTHDAY");
    if (!emailOk) maskedFields.add("STUDENT_EMAIL");
    if (!contactPhoneFull) maskedFields.add("CONTACT_PHONE");
    var contacts =
        sql.fetch(
                "select c.id,c.name,sc.relation,sc.is_primary,c.phone,c.phone_alt,c.email,c.wechat"
                    + " from archive.student_contact sc"
                    + " join archive.contact c on c.id=sc.contact_id and c.tenant_id=sc.tenant_id"
                    + " where sc.student_id=? order by sc.position, c.name",
                studentId)
            .map(
                row2 ->
                    new StudentContact(
                        row2.get("id", UUID.class),
                        row2.get("name", String.class),
                        row2.get("relation", String.class),
                        row2.get("is_primary", Boolean.class),
                        masked(contactPhoneFull, Masking::phone, row2.get("phone", String.class)),
                        masked(
                            contactPhoneFull, Masking::phone, row2.get("phone_alt", String.class)),
                        masked(emailOk, Masking::email, row2.get("email", String.class)),
                        contactPhoneFull ? row2.get("wechat", String.class) : null));
    var names = schools.names(List.of(schoolId));
    var birthday = row.get("birthday", LocalDate.class);
    return new StudentProfile(
        studentId,
        row.get("student_no", String.class),
        row.get("name", String.class),
        row.get("name_english", String.class),
        row.get("sex", String.class),
        masked(birthdayOk, Masking::birthday, birthday == null ? null : birthday.toString()),
        row.get("cert_type", String.class),
        masked(certOk, Masking::certificate, row.get("cert_code", String.class)),
        masked(phoneOk, Masking::phone, row.get("phone", String.class)),
        masked(emailOk, Masking::email, row.get("email", String.class)),
        schoolId,
        names.get(schoolId),
        row.get("campus_id", UUID.class),
        row.get("owner_id", UUID.class),
        row.get("status", String.class),
        row.get("version", Long.class),
        contacts,
        !full,
        maskedFields,
        row.get("merged_into_id", UUID.class),
        row.get("merged_at", java.time.OffsetDateTime.class) == null
            ? null
            : row.get("merged_at", java.time.OffsetDateTime.class).toString(),
        row.get("review_status", String.class),
        row.get("review_version", Long.class),
        row.get("invalid_reason", String.class),
        row.get("reviewed_at", java.time.OffsetDateTime.class) == null
            ? null
            : row.get("reviewed_at", java.time.OffsetDateTime.class).toString(),
        row.get("reviewed_by", UUID.class));
  }

  private String masked(boolean full, java.util.function.UnaryOperator<String> mask, String value) {
    return full ? value : mask.apply(value);
  }

  private StudentSummary summary(Record row, String schoolName) {
    return new StudentSummary(
        row.get("id", UUID.class),
        row.get("student_no", String.class),
        row.get("name", String.class),
        row.get("sex", String.class),
        Masking.phone(row.get("phone", String.class)),
        row.get("school_id", UUID.class),
        schoolName,
        row.get("campus_id", UUID.class),
        row.get("owner_id", UUID.class),
        row.get("status", String.class),
        row.get("version", Long.class),
        row.get("contact_count", Integer.class),
        true,
        row.get("review_status", String.class),
        row.get("review_version", Long.class));
  }

  private void insertStudent(
      ResourceScope scope,
      UUID studentId,
      String studentNo,
      UUID schoolId,
      Normalised input,
      UUID reviewerId) {
    try {
      // 审核通过时间用数据库 CURRENT_TIMESTAMP，避免把 OffsetDateTime 经纯 SQL 绑定传到 timestamptz 列上。
      var columns =
          "insert into archive.student(id,tenant_id,student_no,name,name_english,sex,birthday,"
              + "cert_type,cert_code,phone,email,school_id,campus_id,campus_kind,status,"
              + "review_status,reviewed_at,reviewed_by)";
      var common =
          new Object[] {
            studentId,
            scope.tenantId(),
            studentNo,
            input.name(),
            input.nameEnglish(),
            input.sex(),
            dateOf(input.birthday()),
            input.certType(),
            input.certCode(),
            input.phone(),
            input.email(),
            schoolId,
            input.campusId(),
            input.campusId() == null ? null : "CAMPUS",
            input.status()
          };
      if (reviewerId == null) {
        var values = java.util.Arrays.copyOf(common, common.length + 1);
        values[common.length] = null;
        sql.execute(columns + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING',NULL,?)", values);
      } else {
        var values = java.util.Arrays.copyOf(common, common.length + 1);
        values[common.length] = reviewerId;
        sql.execute(
            columns + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'APPROVED',CURRENT_TIMESTAMP,?)",
            values);
      }
    } catch (RuntimeException error) {
      // 证件号是硬重复：靠数据库唯一索引兜底，避免并发创建出两份同证件档案。
      // Spring 的 jOOQ 异常翻译会包装成 DataIntegrityViolationException，因此按原因链判断 SQLState。
      if (uniqueViolation(error, "student_cert"))
        throw new StudentConflict("DUPLICATE_CERTIFICATE");
      if (uniqueViolation(error, "student_no")) throw new StudentConflict("DUPLICATE_STUDENT_NO");
      throw error;
    }
  }

  private boolean uniqueViolation(Throwable error, String constraint) {
    for (Throwable cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof SQLException sqlError
          && "23505".equals(sqlError.getSQLState())
          && sqlError.getMessage() != null
          && sqlError.getMessage().contains(constraint)) return true;
    return false;
  }

  private void linkContact(
      UUID tenant, UUID studentId, Contact contact, int position, List<UUID> reused) {
    UUID contactId = findReusableContact(tenant, contact);
    if (contactId != null) reused.add(contactId);
    else {
      contactId = UUID.randomUUID();
      sql.execute(
          "insert into archive.contact(id,tenant_id,name,phone,phone_alt,email,wechat) values (?,?,?,?,?,?,?)",
          contactId,
          tenant,
          contact.name(),
          contact.phone(),
          contact.phoneAlt(),
          contact.email(),
          contact.wechat());
    }
    sql.execute(
        "insert into archive.student_contact(tenant_id,student_id,contact_id,relation,is_primary,position)"
            + " values (?,?,?,?,?,?) on conflict (student_id,contact_id) do update set"
            + " relation=excluded.relation,is_primary=excluded.is_primary,position=excluded.position",
        tenant,
        studentId,
        contactId,
        contact.relation(),
        contact.primary(),
        position);
  }

  /** 姓名与手机号都一致才复用；只有手机号相同不能证明是同一位家长，因此不自动合并。 */
  private UUID findReusableContact(UUID tenant, Contact contact) {
    Record row;
    if (contact.phone() != null)
      row =
          sql.fetchOne(
              "select id from archive.contact where tenant_id=? and name=? and phone=?",
              tenant,
              contact.name(),
              contact.phone());
    else if (contact.email() != null)
      row =
          sql.fetchOne(
              "select id from archive.contact where tenant_id=? and name=? and email=?",
              tenant,
              contact.name(),
              contact.email());
    else return null;
    return row == null ? null : row.get("id", UUID.class);
  }

  private List<UUID> replaceContacts(UUID tenant, UUID studentId, List<Contact> contacts) {
    sql.execute("delete from archive.student_contact where student_id=?", studentId);
    var reused = new ArrayList<UUID>();
    for (int index = 0; index < contacts.size(); index++)
      linkContact(tenant, studentId, contacts.get(index), index, reused);
    return reused;
  }

  /** 只返回提示，不自动合并；同名同生日或同名同电话都需人工核验。 */
  private List<DuplicateHint> duplicates(ResourceScope scope, UUID studentId, Normalised input) {
    if (input.birthday() == null && input.phone() == null) return List.of();
    var args = new ArrayList<Object>(scope.readableSchoolIds());
    args.add(input.name());
    args.add(studentId);
    var condition = new StringBuilder();
    if (input.birthday() != null) {
      condition.append(condition.isEmpty() ? "" : " or ").append("s.birthday=cast(? as date)");
      args.add(input.birthday());
    }
    if (input.phone() != null) {
      condition.append(condition.isEmpty() ? "" : " or ").append("s.phone=?");
      args.add(input.phone());
    }
    var dataScope = studentDataScopeFilter(scope, false);
    args.addAll(dataScope.args());
    return sql.fetch(
            "select s.id,s.student_no,s.name,s.birthday from archive.student s"
                + " where s.merged_into_id is null and s.school_id in ("
                + marks(scope.readableSchoolIds().size())
                + ") and s.name=? and s.id<>? and ("
                + condition
                + ")"
                + dataScope.sql()
                + " order by s.student_no limit 5",
            args.toArray())
        .map(
            row -> {
              var birthday = row.get("birthday", LocalDate.class);
              var reason =
                  input.birthday() != null
                          && birthday != null
                          && input.birthday().equals(birthday.toString())
                      ? DuplicateHint.SAME_NAME_AND_BIRTHDAY
                      : DuplicateHint.SAME_NAME_AND_PHONE;
              return new DuplicateHint(
                  row.get("id", UUID.class),
                  row.get("student_no", String.class),
                  row.get("name", String.class),
                  reason);
            });
  }

  /** 自动生成模式下不接受手填编号，避免两个来源同时决定同一字段。 */
  private String autoStudentNo(
      UUID studentId, UUID schoolId, Normalised input, String requestedNo) {
    if (requestedNo != null) throw new IllegalArgumentException("学员编号由系统自动生成，不能手填");
    return businessNumbering.next(
        studentId, "STUDENT", schoolId, input.campusId(), LocalDate.now());
  }

  /** 手填编号必须非空且租户内唯一；并发写入由唯一索引在 insertStudent 兜底。 */
  private String manualStudentNo(UUID tenantId, String requestedNo) {
    if (requestedNo == null) throw new IllegalArgumentException("学员编号必填");
    var exists =
        sql.fetchOne(
            "select 1 from archive.student where tenant_id=? and student_no=?",
            tenantId,
            requestedNo);
    if (exists != null) throw new StudentConflict("DUPLICATE_STUDENT_NO");
    return requestedNo;
  }

  private String fingerprint(Normalised input, String studentNo) {
    return fingerprint(
        String.valueOf(input.name()),
        String.valueOf(input.nameEnglish()),
        input.sex(),
        String.valueOf(input.birthday()),
        String.valueOf(input.certType()),
        String.valueOf(input.certCode()),
        String.valueOf(input.phone()),
        String.valueOf(input.email()),
        String.valueOf(input.campusId()),
        String.valueOf(studentNo),
        input.contacts().toString());
  }

  private String fingerprint(String... values) {
    var text = String.join("\u001f", values);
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

  private String marks(int size) {
    if (size < 1) throw new IllegalArgumentException("学校范围为空");
    return String.join(",", Collections.nCopies(size, "?"));
  }

  @Override
  public String exportCsv(UUID schoolId) {
    return exportCsvArtifact(schoolId).content();
  }

  @Override
  public StudentCsvExport exportCsvArtifact(UUID schoolId) {
    return exportCsvArtifact(schoolId, "", "", List.of());
  }

  @Override
  public long countExportRows(UUID schoolId, String search, String status, List<UUID> studentIds) {
    validateExportCriteria(search, status, studentIds);
    var scope = actors.requireResourceScope("STUDENT");
    var export = actors.requireAction("STUDENT_EXPORT");
    if (schoolId == null
        || !scope.readableSchoolIds().contains(schoolId)
        || !export.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的学员读取权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verifiedScope = actors.requireResourceScopeInTransaction("STUDENT");
          if (!verifiedScope.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的学员读取权限");
          if (!actors.requireActionInTransaction("STUDENT_EXPORT").schools().contains(schoolId))
            throw new AccessDeniedException("导出权限已撤销");
          var filter = exportFilter(verifiedScope, schoolId, search, status, studentIds);
          return sql.fetchOne("select count(*)" + filter.where(), filter.args().toArray())
              .get(0, Long.class);
        });
  }

  @Override
  public List<StudentExportField> exportableFields(UUID schoolId) {
    var scope = actors.requireResourceScope("STUDENT");
    var export = actors.requireAction("STUDENT_EXPORT");
    if (schoolId == null
        || !scope.readableSchoolIds().contains(schoolId)
        || !export.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的学员读取权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verifiedScope = actors.requireResourceScopeInTransaction("STUDENT");
          if (!verifiedScope.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的学员读取权限");
          if (!actors.requireActionInTransaction("STUDENT_EXPORT").schools().contains(schoolId))
            throw new AccessDeniedException("导出权限已撤销");
          var granted = fieldAccess.readableFields(verifiedScope.accountId(), schoolId);
          var denied = fieldAccess.deniedFields(verifiedScope.accountId(), schoolId);
          var full = verifiedScope.sensitiveSchoolIds().contains(schoolId);
          var fields =
              new ArrayList<>(
                  List.of(
                      new StudentExportField("studentNo", "学员号"),
                      new StudentExportField("name", "姓名"),
                      new StudentExportField("sex", "性别")));
          if (!clearExport(schoolId)) return List.copyOf(fields);
          if ((full || granted.contains("STUDENT_BIRTHDAY"))
              && !denied.contains("STUDENT_BIRTHDAY"))
            fields.add(new StudentExportField("birthday", "出生日期"));
          if ((full || granted.contains("STUDENT_CERT")) && !denied.contains("STUDENT_CERT"))
            fields.add(new StudentExportField("certCode", "证件号"));
          if ((full || granted.contains("STUDENT_PHONE")) && !denied.contains("STUDENT_PHONE"))
            fields.add(new StudentExportField("phone", "电话"));
          if ((full || granted.contains("STUDENT_EMAIL")) && !denied.contains("STUDENT_EMAIL"))
            fields.add(new StudentExportField("email", "邮箱"));
          return List.copyOf(fields);
        });
  }

  private boolean clearExport(UUID school) {
    try {
      return actors.requireActionInTransaction("STUDENT_CLEAR_EXPORT").schools().contains(school);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private void validateExportCriteria(String search, String status, List<UUID> studentIds) {
    if (search != null && search.length() > 50) throw new IllegalArgumentException("检索条件过长");
    var cleanStatus = status == null ? "" : status.strip().toUpperCase(Locale.ROOT);
    if (!cleanStatus.isEmpty() && !STATUS.contains(cleanStatus))
      throw new IllegalArgumentException("学员状态无效");
    if (studentIds != null
        && (studentIds.size() > org.teraschool.platform.api.CsvExport.MAX_ROWS
            || studentIds.stream().anyMatch(Objects::isNull)))
      throw new IllegalArgumentException("所选学员超出导出上限");
  }

  private Filter exportFilter(
      ResourceScope scope, UUID schoolId, String search, String status, List<UUID> studentIds) {
    var filter = baseFilter(scope, search == null ? "" : search.strip(), List.of(schoolId));
    var where = filter.where();
    var args = new ArrayList<>(filter.args());
    var cleanStatus = status == null ? "" : status.strip().toUpperCase(Locale.ROOT);
    if (!cleanStatus.isEmpty()) {
      where += " and s.status=?";
      args.add(cleanStatus);
    }
    if (studentIds != null && !studentIds.isEmpty()) {
      where += " and s.id in (" + marks(studentIds.size()) + ")";
      args.addAll(studentIds);
    }
    return new Filter(where, args);
  }

  @Override
  public StudentCsvExport exportCsvArtifact(
      UUID schoolId, String search, String status, List<UUID> studentIds) {
    return exportCsvArtifact(schoolId, search, status, studentIds, null);
  }

  @Override
  public StudentCsvExport exportCsvArtifact(
      UUID schoolId,
      String search,
      String status,
      List<UUID> studentIds,
      List<String> selectedColumns) {
    validateExportCriteria(search, status, studentIds);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var export = actors.requireAction("STUDENT_EXPORT");
      if (schoolId == null
          || !scope.readableSchoolIds().contains(schoolId)
          || !export.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的学员读取权限");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verifiedScope = actors.requireResourceScopeInTransaction("STUDENT");
            if (!verifiedScope.readableSchoolIds().contains(schoolId))
              throw new AccessDeniedException("无该学校的学员读取权限");
            if (!actors.requireActionInTransaction("STUDENT_EXPORT").schools().contains(schoolId))
              throw new AccessDeniedException("导出权限已撤销");
            // 导出与详情用同一套字段授权：没有字段权限的列一律输出脱敏值。
            var granted = fieldAccess.readableFields(verifiedScope.accountId(), schoolId);
            var denied = fieldAccess.deniedFields(verifiedScope.accountId(), schoolId);
            boolean clear = clearExport(schoolId);
            var full = verifiedScope.sensitiveSchoolIds().contains(schoolId);
            var phoneOk =
                clear
                    && (full || granted.contains("STUDENT_PHONE"))
                    && !denied.contains("STUDENT_PHONE");
            var certOk =
                clear
                    && (full || granted.contains("STUDENT_CERT"))
                    && !denied.contains("STUDENT_CERT");
            var birthdayOk =
                clear
                    && (full || granted.contains("STUDENT_BIRTHDAY"))
                    && !denied.contains("STUDENT_BIRTHDAY");
            var emailOk =
                clear
                    && (full || granted.contains("STUDENT_EMAIL"))
                    && !denied.contains("STUDENT_EMAIL");
            var exposedFields = new LinkedHashSet<String>();
            if (birthdayOk) exposedFields.add("STUDENT_BIRTHDAY");
            if (certOk) exposedFields.add("STUDENT_CERT");
            if (phoneOk) exposedFields.add("STUDENT_PHONE");
            if (emailOk) exposedFields.add("STUDENT_EMAIL");
            if (selectedColumns != null) {
              var availableColumns = new HashSet<>(List.of("studentNo", "name", "sex"));
              if (birthdayOk) availableColumns.add("birthday");
              if (certOk) availableColumns.add("certCode");
              if (phoneOk) availableColumns.add("phone");
              if (emailOk) availableColumns.add("email");
              if (!availableColumns.containsAll(selectedColumns))
                throw new AccessDeniedException("所选导出列权限已变更");
            }
            var filter = exportFilter(verifiedScope, schoolId, search, status, studentIds);
            var rows =
                sql.fetch(
                    "select s.id,s.student_no,s.name,s.sex,s.birthday,s.cert_code,s.phone,s.email"
                        + filter.where()
                        + " order by s.student_no limit 5001",
                    filter.args().toArray());
            org.teraschool.platform.api.CsvExport.requireComplete(rows.size());
            var csv = new StringBuilder();
            csv.append("学员号,姓名,性别,出生日期,证件号,电话,邮箱").append(NEWLINE);
            for (var row : rows) {
              var birthday = row.get("birthday", LocalDate.class);
              csv.append(cell(row.get("student_no", String.class)))
                  .append(',')
                  .append(cell(row.get("name", String.class)))
                  .append(',')
                  .append(cell(row.get("sex", String.class)))
                  .append(',')
                  .append(
                      cell(
                          masked(
                              birthdayOk,
                              Masking::birthday,
                              birthday == null ? null : birthday.toString())))
                  .append(',')
                  .append(
                      cell(
                          masked(certOk, Masking::certificate, row.get("cert_code", String.class))))
                  .append(',')
                  .append(cell(masked(phoneOk, Masking::phone, row.get("phone", String.class))))
                  .append(',')
                  .append(cell(masked(emailOk, Masking::email, row.get("email", String.class))))
                  .append(NEWLINE);
            }
            audit(verifiedScope, "STUDENT_EXPORTED", schoolId, schoolId, "rows=" + rows.size());
            return new StudentCsvExport(
                csv.toString(), exposedFields, rows.getValues("id", UUID.class));
          });
    }
  }

  @Override
  public void authorizeCsvDownload(
      UUID schoolId,
      String search,
      String status,
      List<UUID> studentIds,
      long expectedRows,
      Set<String> exposedFields) {
    if (expectedRows < 0) throw new IllegalArgumentException("导出快照行数无效");
    validateExportCriteria(search, status, studentIds);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var export = actors.requireAction("STUDENT_EXPORT");
      if (schoolId == null
          || !scope.readableSchoolIds().contains(schoolId)
          || !export.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的学员读取权限");
      tx.execute(
          scope.tenantId(),
          () -> {
            var verifiedScope = actors.requireResourceScopeInTransaction("STUDENT");
            if (!verifiedScope.readableSchoolIds().contains(schoolId))
              throw new AccessDeniedException("无该学校的学员读取权限");
            if (!actors.requireActionInTransaction("STUDENT_EXPORT").schools().contains(schoolId))
              throw new AccessDeniedException("导出权限已撤销");
            var filter = exportFilter(verifiedScope, schoolId, search, status, studentIds);
            var currentlyReadableRows =
                sql.fetchOne("select count(*)" + filter.where(), filter.args().toArray())
                    .get(0, Long.class);
            if (currentlyReadableRows < expectedRows)
              throw new AccessDeniedException("导出数据范围已变化，请重新生成文件");
            var granted = fieldAccess.readableFields(verifiedScope.accountId(), schoolId);
            var denied = fieldAccess.deniedFields(verifiedScope.accountId(), schoolId);
            if (!exposedFields.isEmpty() && !clearExport(schoolId))
              throw new AccessDeniedException("学员明文导出权限已撤销");
            for (var field : exposedFields) {
              if (denied.contains(field)
                  || !(verifiedScope.sensitiveSchoolIds().contains(schoolId)
                      || granted.contains(field)))
                throw new AccessDeniedException("导出文件包含当前无权读取的敏感字段");
            }
            return null;
          });
    }
  }

  private static final char NEWLINE = (char) 10;

  private String cell(String value) {
    return org.teraschool.platform.api.CsvExport.cell(value);
  }

  private void audit(ResourceScope scope, String action, UUID student, UUID school, String fields) {
    sql.execute(
        "insert into audit.student_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        action,
        student,
        school,
        fields,
        traceId());
  }

  /** 审计的 trace 列不允许为空；非请求线程（测试、批处理、导出任务）退回独立编号。 */
  private static UUID traceId() {
    var trace = RequestTrace.id();
    return trace == null ? UUID.randomUUID() : trace;
  }

  /** 带字段级变前变后的审计写入；detail 为 jsonb，敏感值在写入前已脱敏。 */
  private void audit(
      ResourceScope scope, String action, UUID student, UUID school, String fields, String detail) {
    sql.execute(
        "insert into audit.student_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,detail,trace_id)"
            + " values (?,?,?,?,?,?,cast(? as jsonb),?)",
        scope.tenantId(),
        scope.accountId(),
        action,
        student,
        school,
        fields,
        detail,
        traceId());
  }

  /** 档案更新的字段级前后值；证件号、电话、邮箱、生日按 Masking 规则脱敏。 */
  private String updateDetail(Record current, Normalised input, Set<String> changed) {
    var json = new StringBuilder("{");
    var empty = true;
    for (var field : changed) {
      if ("contacts".equals(field)) continue;
      if (!empty) json.append(',');
      empty = false;
      json.append('"').append(field).append("\":{\"before\":");
      appendJsonValue(json, masked(field, text(current.get(field))));
      json.append(",\"after\":");
      appendJsonValue(json, masked(field, text(column(input, field))));
      json.append('}');
    }
    return empty ? null : json.append('}').toString();
  }

  /** 单字段变更详情。 */
  private static String changeDetail(String field, String before, String after) {
    var json = new StringBuilder("{\"").append(field).append("\":{\"before\":");
    appendJsonValue(json, before);
    json.append(",\"after\":");
    appendJsonValue(json, after);
    return json.append("}}").toString();
  }

  private static String masked(String field, String value) {
    return switch (field) {
      case "cert_code" -> Masking.certificate(value);
      case "phone" -> Masking.phone(value);
      case "email" -> Masking.email(value);
      case "birthday" -> Masking.birthday(value);
      default -> value;
    };
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  private static void appendJsonValue(StringBuilder out, String value) {
    if (value == null) {
      out.append("null");
      return;
    }
    out.append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> out.append(c);
      }
    }
    out.append('"');
  }
}
