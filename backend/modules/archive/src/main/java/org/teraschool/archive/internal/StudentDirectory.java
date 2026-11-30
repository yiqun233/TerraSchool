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
import org.teraschool.organization.api.SchoolAccess;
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
  /** 学员号前缀与位数只是当前可读标识，正式编号规则仍待业务确认。 */
  private static final String NUMBER_PREFIX = "S";

  private static final int NUMBER_WIDTH = 6;
  private static final Set<String> SEX = Set.of("MALE", "FEMALE", "UNKNOWN");
  private static final Set<String> CERT_TYPES = Set.of("ID_CARD", "PASSPORT", "OTHER");
  private static final Set<String> RELATIONS = Set.of("FATHER", "MOTHER", "GUARDIAN", "OTHER");
  private static final Set<String> STATUS = Set.of("ACTIVE", "INACTIVE");
  private static final Pattern PHONE = Pattern.compile("[0-9+()\\- ]{5,30}");
  private static final Pattern EMAIL = Pattern.compile("[^@\\s]{1,64}@[^@\\s]{1,60}");
  private static final Pattern CERT_CODE = Pattern.compile("[0-9A-Z]{4,40}");
  private static final int MAX_CONTACTS = 5;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final org.teraschool.organization.api.OrganizationQueries organizationQueries;

  private final org.teraschool.identity.api.FieldAccess fieldAccess;
  private final List<StudentMergeGuard> mergeGuards;

  public StudentDirectory(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      org.teraschool.organization.api.OrganizationQueries organizationQueries,
      org.teraschool.identity.api.FieldAccess fieldAccess,
      List<StudentMergeGuard> mergeGuards) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.organizationQueries = organizationQueries;
    this.fieldAccess = fieldAccess;
    this.mergeGuards = List.copyOf(mergeGuards);
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public StudentPage list(int page, int size, String search, String status, UUID schoolId) {
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    if (search != null && search.length() > 50) throw new IllegalArgumentException("检索条件过长");
    var cleanStatus = status == null ? "" : status.strip().toUpperCase(Locale.ROOT);
    if (!cleanStatus.isEmpty() && !STATUS.contains(cleanStatus))
      throw new IllegalArgumentException("学员状态无效");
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
                          + "s.owner_id,s.status,s.version,"
                          + "(select count(*) from archive.student_contact c where c.student_id=s.id)"
                          + " as contact_count"
                          + filter.where()
                          + " order by s.student_no, s.id limit ? offset ?",
                      pageArgs.toArray())
                  .map(
                      row -> {
                        var school = row.get("school_id", UUID.class);
                        return summary(
                            row, names.get(school), !scope.sensitiveSchoolIds().contains(school));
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

  /** 列表与计数共用的过滤条件：未合并、学校范围、姓名/学员号/有权限的电话检索。 */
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
    return new Filter(filter + ")", args);
  }

  private record Filter(String where, List<Object> args) {}

  @Override
  public StudentProfile detail(UUID id) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return detailWithTrace(id);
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
          List.of(),
          false,
          List.of(),
          List.of());
    return tx.execute(
        scope.tenantId(),
        () -> {
          var readableNames = schools.names(scope.readableSchoolIds());
          var readableOptions = schoolOptions(scope.readableSchoolIds(), readableNames);
          var options = schoolOptions(maintainable, readableNames);
          var exportOptions = schoolOptions(exportable, readableNames);
          return new StudentCapabilities(
              true,
              !options.isEmpty(),
              !scope.sensitiveSchoolIds().isEmpty(),
              !assignable.isEmpty(),
              options,
              !exportOptions.isEmpty(),
              exportOptions,
              readableOptions);
        });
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
      return createWithTrace(command, false);
    }
  }

  @Override
  public StudentCreation createForOwnedCustomer(CreateStudent command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createWithTrace(command, true);
    }
  }

  private StudentCreation createWithTrace(CreateStudent command, boolean inheritCustomerOwner) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份和学校");
    var input = normalise(command);
    var scope = actors.requireResourceScope("STUDENT");
    requireMaintainable(scope, command.schoolId());
    var creationFingerprint = fingerprint(input);
    var fingerprint =
        inheritCustomerOwner
            ? fingerprint(creationFingerprint, "INHERIT_CUSTOMER_OWNER")
            : creationFingerprint;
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
          var studentNo = nextStudentNo(scope.tenantId());
          var studentId = UUID.randomUUID();
          insertStudent(scope, studentId, studentNo, command.schoolId(), input);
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
          var hints = duplicates(scope, studentId, input);
          // 只记录发生过重复提示/人工确认这一事实，不复制姓名、证件号等正文。
          audit(
              scope,
              "STUDENT_CREATED",
              studentId,
              command.schoolId(),
              hints.isEmpty()
                  ? ""
                  : command.confirmDuplicate() ? "duplicate_confirmed" : "duplicate_hinted");
          return new StudentCreation(
              profile(verified, studentId, requireReadable(verified, studentId)), hints, reused);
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
    var input = normalise(command);
    var scope = actors.requireResourceScope("STUDENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("STUDENT");
          var current = requireReadable(verified, id);
          requireUnmerged(current);
          var schoolId = current.get("school_id", UUID.class);
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无学员档案维护权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能修改学员档案");
          if (input.campusId() != null) schools.requireCampus(schoolId, input.campusId());
          if (!current.get("version", Long.class).equals(command.expectedVersion()))
            throw new StudentConflict("VERSION_CONFLICT");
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
            if (!Objects.equals(current.get(field), column(input, field))) changed.add(field);
          int updated =
              sql.execute(
                  "update archive.student set name=?,name_english=?,sex=?,birthday=?,cert_type=?,"
                      + "cert_code=?,phone=?,email=?,campus_id=?,campus_kind=?,status=?,"
                      + "version=version+1,updated_at=CURRENT_TIMESTAMP where id=? and version=?",
                  input.name(),
                  input.nameEnglish(),
                  input.sex(),
                  dateOf(input.birthday()),
                  input.certType(),
                  input.certCode(),
                  input.phone(),
                  input.email(),
                  input.campusId(),
                  input.campusId() == null ? null : "CAMPUS",
                  input.status(),
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new StudentConflict("VERSION_CONFLICT");
          var reused = replaceContacts(scope.tenantId(), id, input.contacts());
          if (!reused.isEmpty() || !input.contacts().isEmpty()) changed.add("contacts");
          audit(scope, "STUDENT_UPDATED", id, schoolId, String.join(",", changed));
          return profile(verified, id, requireReadable(verified, id));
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
                  verifiedScope, previousStudent, requireReadable(verifiedScope, previousStudent));
            }
            var current = requireReadable(verifiedScope, id);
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
                    "select action,merge_id,fingerprint from archive.student_merge_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (existing != null) {
              if (!"MERGE".equals(existing.get("action", String.class))
                  || !fingerprint.equals(existing.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              return mergeResult(existing.get("merge_id", UUID.class));
            }
            var source = requireReadable(verified, sourceId);
            var primary = requireReadable(verified, command.primaryStudentId());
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
                    "select action,merge_id,fingerprint from archive.student_merge_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (existing != null) {
              if (!"REVERSE".equals(existing.get("action", String.class))
                  || !fingerprint.equals(existing.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              return mergeResult(existing.get("merge_id", UUID.class));
            }
            var source = requireReadable(verified, sourceId);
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
                  "select m.id,m.source_student_id,s.student_no,s.name,s.version,m.created_at,m.reversed_at"
                      + " from archive.student_merge m join archive.student s"
                      + " on s.id=m.source_student_id and s.tenant_id=m.tenant_id"
                      + " where m.primary_student_id=? order by m.created_at desc,m.id",
                  primaryStudentId)
              .map(
                  row ->
                      new StudentMergeHistory(
                          row.get("id", UUID.class),
                          row.get("source_student_id", UUID.class),
                          row.get("student_no", String.class),
                          row.get("name", String.class),
                          row.get("version", Long.class),
                          row.get("created_at", java.time.OffsetDateTime.class).toString(),
                          row.get("reversed_at", java.time.OffsetDateTime.class) == null
                              ? null
                              : row.get("reversed_at", java.time.OffsetDateTime.class).toString()));
        });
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
          var current = requireReadable(verified, id);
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
          audit(scope, "STUDENT_UPDATED", id, schoolId, "status");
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
    if (scope.readableSchoolIds().isEmpty()) throw new AccessDeniedException("无学员档案读取权限");
    var args = new ArrayList<Object>();
    args.add(id);
    args.addAll(scope.readableSchoolIds());
    var row =
        sql.fetchOne(
            "select id,student_no,name,name_english,sex,birthday,cert_type,cert_code,phone,email,"
                + "school_id,campus_id,owner_id,status,version,merged_into_id,merged_at from archive.student"
                + " where id=? and school_id in ("
                + marks(scope.readableSchoolIds().size())
                + ")",
            args.toArray());
    if (row == null) throw new AccessDeniedException("学员档案不存在或不可访问");
    return row;
  }

  private void requireUnmerged(Record row) {
    if (row.get("merged_into_id", UUID.class) != null)
      throw new StudentConflict("STUDENT_ALREADY_MERGED");
  }

  /** 详情读取：返回完整敏感字段时在同一事务写入独立审计，便于事后追溯谁看过。 */
  private StudentProfile profile(ResourceScope scope, UUID studentId, Record row) {
    var schoolId = row.get("school_id", UUID.class);
    var full = scope.sensitiveSchoolIds().contains(schoolId);
    if (full) audit(scope, "STUDENT_SENSITIVE_READ", studentId, schoolId, "");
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
    var maskedFields = new java.util.ArrayList<String>();
    if (!phoneOk) maskedFields.add("STUDENT_PHONE");
    if (!certOk) maskedFields.add("STUDENT_CERT");
    if (!birthdayOk) maskedFields.add("STUDENT_BIRTHDAY");
    if (!emailOk) maskedFields.add("STUDENT_EMAIL");
    if (!contactPhoneOk) maskedFields.add("CONTACT_PHONE");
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
                        masked(contactPhoneOk, Masking::phone, row2.get("phone", String.class)),
                        masked(contactPhoneOk, Masking::phone, row2.get("phone_alt", String.class)),
                        masked(emailOk, Masking::email, row2.get("email", String.class)),
                        row2.get("wechat", String.class)));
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
            : row.get("merged_at", java.time.OffsetDateTime.class).toString());
  }

  private String masked(boolean full, java.util.function.UnaryOperator<String> mask, String value) {
    return full ? value : mask.apply(value);
  }

  private StudentSummary summary(Record row, String schoolName, boolean masked) {
    return new StudentSummary(
        row.get("id", UUID.class),
        row.get("student_no", String.class),
        row.get("name", String.class),
        row.get("sex", String.class),
        masked ? Masking.phone(row.get("phone", String.class)) : row.get("phone", String.class),
        row.get("school_id", UUID.class),
        schoolName,
        row.get("campus_id", UUID.class),
        row.get("owner_id", UUID.class),
        row.get("status", String.class),
        row.get("version", Long.class),
        row.get("contact_count", Integer.class),
        masked);
  }

  private void insertStudent(
      ResourceScope scope, UUID studentId, String studentNo, UUID schoolId, Normalised input) {
    try {
      sql.execute(
          "insert into archive.student(id,tenant_id,student_no,name,name_english,sex,birthday,"
              + "cert_type,cert_code,phone,email,school_id,campus_id,campus_kind,status)"
              + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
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
          input.status());
    } catch (RuntimeException error) {
      // 证件号是硬重复：靠数据库唯一索引兜底，避免并发创建出两份同证件档案。
      // Spring 的 jOOQ 异常翻译会包装成 DataIntegrityViolationException，因此按原因链判断 SQLState。
      if (uniqueViolation(error, "student_cert"))
        throw new StudentConflict("DUPLICATE_CERTIFICATE");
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

  private String nextStudentNo(UUID tenant) {
    // 按租户递增：跨租户不共享序列，避免从编号看出其他机构的业务量。
    var row =
        sql.fetchOne(
            "insert into archive.student_number(tenant_id,next_value) values (?,2)"
                + " on conflict (tenant_id) do update set next_value=archive.student_number.next_value+1"
                + " returning next_value-1 as used",
            tenant);
    if (row == null) throw new IllegalStateException("无法分配学员号");
    return NUMBER_PREFIX
        + String.format(Locale.ROOT, "%0" + NUMBER_WIDTH + "d", row.get("used", Long.class));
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
    return sql.fetch(
            "select s.id,s.student_no,s.name,s.birthday from archive.student s"
                + " where s.merged_into_id is null and s.school_id in ("
                + marks(scope.readableSchoolIds().size())
                + ") and s.name=? and s.id<>? and ("
                + condition
                + ") order by s.student_no limit 5",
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

  private String fingerprint(Normalised input) {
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
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var export = actors.requireAction("STUDENT_EXPORT");
      if (schoolId == null
          || !scope.readableSchoolIds().contains(schoolId)
          || !export.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的学员读取权限");
      return tx.execute(
          scope.tenantId(),
          () -> {
            if (!actors.requireActionInTransaction("STUDENT_EXPORT").schools().contains(schoolId))
              throw new AccessDeniedException("导出权限已撤销");
            // 导出与详情用同一套字段授权：没有字段权限的列一律输出脱敏值。
            var granted = fieldAccess.readableFields(scope.accountId(), schoolId);
            var denied = fieldAccess.deniedFields(scope.accountId(), schoolId);
            var full = scope.sensitiveSchoolIds().contains(schoolId);
            var phoneOk =
                (full || granted.contains("STUDENT_PHONE")) && !denied.contains("STUDENT_PHONE");
            var certOk =
                (full || granted.contains("STUDENT_CERT")) && !denied.contains("STUDENT_CERT");
            var birthdayOk =
                (full || granted.contains("STUDENT_BIRTHDAY"))
                    && !denied.contains("STUDENT_BIRTHDAY");
            var emailOk =
                (full || granted.contains("STUDENT_EMAIL")) && !denied.contains("STUDENT_EMAIL");
            var exposedFields = new LinkedHashSet<String>();
            if (birthdayOk) exposedFields.add("STUDENT_BIRTHDAY");
            if (certOk) exposedFields.add("STUDENT_CERT");
            if (phoneOk) exposedFields.add("STUDENT_PHONE");
            if (emailOk) exposedFields.add("STUDENT_EMAIL");
            var rows =
                sql.fetch(
                    "select student_no,name,sex,birthday,cert_code,phone,email from archive.student"
                        + " where school_id=? and merged_into_id is null order by student_no limit 5001",
                    schoolId);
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
            audit(scope, "STUDENT_EXPORTED", schoolId, schoolId, "rows=" + rows.size());
            return new StudentCsvExport(csv.toString(), exposedFields);
          });
    }
  }

  @Override
  public void authorizeCsvDownload(UUID schoolId, Set<String> exposedFields) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var export = actors.requireAction("STUDENT_EXPORT");
      if (schoolId == null
          || !scope.readableSchoolIds().contains(schoolId)
          || !export.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的学员读取权限");
      tx.execute(
          scope.tenantId(),
          () -> {
            if (!actors.requireActionInTransaction("STUDENT_EXPORT").schools().contains(schoolId))
              throw new AccessDeniedException("导出权限已撤销");
            var granted = fieldAccess.readableFields(scope.accountId(), schoolId);
            var denied = fieldAccess.deniedFields(scope.accountId(), schoolId);
            for (var field : exposedFields) {
              if (denied.contains(field)
                  || !(scope.sensitiveSchoolIds().contains(schoolId) || granted.contains(field)))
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
        RequestTrace.id());
  }
}
