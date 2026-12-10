package org.teraschool.archive.internal;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.CreateStudent;
import org.teraschool.archive.api.StudentConflict;
import org.teraschool.archive.api.StudentProfileFormPolicy;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.TenantTransactions;

/** 学员档案建档字段规则，租户默认由学校覆盖；服务端创建仍强制执行有效规则。 */
@Service
class StudentProfileFormPolicyService implements StudentProfileFormPolicy {
  private record Definition(String key, String label) {}

  private record Policy(String[] visible, String[] required, long version) {}

  private static final String MANAGE = "ORGANIZATION_MAINTAIN";
  private static final List<Definition> FIELDS =
      List.of(
          new Definition("nameEnglish", "英文名"),
          new Definition("birthday", "出生日期"),
          new Definition("certCode", "证件号"),
          new Definition("phone", "学员电话"),
          new Definition("email", "邮箱"),
          new Definition("guardianName", "联系人姓名"),
          new Definition("guardianPhone", "联系人电话"));
  private static final Set<String> FIELD_KEYS =
      FIELDS.stream().map(Definition::key).collect(java.util.stream.Collectors.toUnmodifiableSet());
  private static final String[] DEFAULT_VISIBLE =
      FIELDS.stream().map(Definition::key).toArray(String[]::new);

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  StudentProfileFormPolicyService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public View effective(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("STUDENT");
    if (!scope.readableSchoolIds().contains(schoolId)
        && !scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校学员表单读取权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("STUDENT");
          requireReadableOrMaintainable(verified, schoolId);
          return effectiveView(verified.tenantId(), schoolId);
        });
  }

  @Override
  public View tenantDefaults() {
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(MANAGE);
          requireTenantScope(verified);
          var tenant = policy(verified.tenantId(), null);
          return view(null, version(tenant), version(tenant), false, true, tenant);
        });
  }

  @Override
  public View saveSchool(UUID schoolId, Update update) {
    validate(update);
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE);
          requireSchoolScope(verified, schoolId);
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
          save(verified, schoolId, update);
          return effectiveView(verified.tenantId(), schoolId);
        });
  }

  @Override
  public View saveTenantDefaults(Update update) {
    validate(update);
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE);
          requireTenantScope(verified);
          save(verified, null, update);
          var tenant = policy(verified.tenantId(), null);
          return view(null, version(tenant), version(tenant), false, true, tenant);
        });
  }

  @Override
  public View inheritTenantDefaults(UUID schoolId, Long expectedVersion) {
    if (schoolId == null || expectedVersion == null || expectedVersion < 0)
      throw new IllegalArgumentException("需要学校规则版本");
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE);
          requireSchoolScope(verified, schoolId);
          var current = policy(verified.tenantId(), schoolId);
          if (version(current) != expectedVersion) throw new StudentConflict("VERSION_CONFLICT");
          if (current != null)
            sql.execute(
                "delete from archive.student_profile_form_policy where tenant_id=? and school_id=?",
                verified.tenantId(),
                schoolId);
          return effectiveView(verified.tenantId(), schoolId);
        });
  }

  void validateNewStudent(UUID tenantId, CreateStudent command) {
    var school = policy(tenantId, command.schoolId());
    if (school == null) school = policy(tenantId, null);
    if (school == null || school.required().length == 0) return;
    for (var key : school.required()) {
      boolean supplied =
          switch (key) {
            case "nameEnglish" -> present(command.nameEnglish());
            case "birthday" -> present(command.birthday());
            case "certCode" -> present(command.certCode());
            case "phone" -> present(command.phone());
            case "email" -> present(command.email());
            case "guardianName" ->
                command.contacts().stream().anyMatch(contact -> present(contact.name()));
            case "guardianPhone" ->
                command.contacts().stream().anyMatch(contact -> present(contact.phone()));
            default -> false;
          };
      if (!supplied) throw new IllegalArgumentException(label(key) + "为当前建档规则的必填项");
    }
  }

  void validateExistingValues(UUID tenantId, UUID schoolId, java.util.Map<String, String> values) {
    var school = policy(tenantId, schoolId);
    if (school == null) school = policy(tenantId, null);
    if (school == null) return;
    for (var key : school.required())
      if (!present(values.get(key)))
        throw new IllegalArgumentException(label(key) + "为当前建档规则的必填项，请补录后再保存");
  }

  private void save(Actor actor, UUID schoolId, Update update) {
    var current = policy(actor.tenantId(), schoolId);
    var version = version(current);
    if (version != update.expectedVersion()) throw new StudentConflict("VERSION_CONFLICT");
    var visible =
        update.fields().stream()
            .filter(Field::visible)
            .map(Field::key)
            .sorted()
            .toArray(String[]::new);
    var required =
        update.fields().stream()
            .filter(Field::required)
            .map(Field::key)
            .sorted()
            .toArray(String[]::new);
    if (current == null) {
      sql.execute(
          "insert into archive.student_profile_form_policy(tenant_id,school_id,visible_fields,required_fields,updated_by)"
              + " values (?,?,cast(? as text[]),cast(? as text[]),?)",
          actor.tenantId(),
          schoolId,
          visible,
          required,
          actor.accountId());
    } else {
      var updated =
          sql.execute(
              "update archive.student_profile_form_policy set visible_fields=cast(? as text[]),"
                  + "required_fields=cast(? as text[]),version=version+1,updated_by=?,updated_at=CURRENT_TIMESTAMP"
                  + " where tenant_id=? and school_id is not distinct from ? and version=?",
              visible,
              required,
              actor.accountId(),
              actor.tenantId(),
              schoolId,
              version);
      if (updated != 1) throw new StudentConflict("VERSION_CONFLICT");
    }
  }

  private View view(
      UUID schoolId,
      long version,
      long tenantVersion,
      boolean schoolOverride,
      boolean canManageTenant,
      Policy policy) {
    var visible = policy == null ? Set.of(DEFAULT_VISIBLE) : Set.of(policy.visible());
    var required = policy == null ? Set.<String>of() : Set.of(policy.required());
    var fields =
        FIELDS.stream()
            .map(
                field ->
                    new Field(
                        field.key(),
                        field.label(),
                        visible.contains(field.key()),
                        required.contains(field.key())))
            .toList();
    return new View(schoolId, version, tenantVersion, schoolOverride, canManageTenant, fields);
  }

  private Policy policy(UUID tenantId, UUID schoolId) {
    var row =
        sql.fetchOne(
            "select visible_fields,required_fields,version from archive.student_profile_form_policy"
                + " where tenant_id=? and school_id is not distinct from ?",
            tenantId,
            schoolId);
    return row == null
        ? null
        : new Policy(
            row.get("visible_fields", String[].class),
            row.get("required_fields", String[].class),
            row.get("version", Long.class));
  }

  private View effectiveView(UUID tenantId, UUID schoolId) {
    var school = policy(tenantId, schoolId);
    var tenant = policy(tenantId, null);
    return view(
        schoolId,
        version(school),
        version(tenant),
        school != null,
        canManageTenantDefaults(),
        school == null ? tenant : school);
  }

  private boolean canManageTenantDefaults() {
    try {
      var actor = actors.requireActionInTransaction(MANAGE);
      return !schools.allSchoolIds().isEmpty()
          && actor.schools().containsAll(schools.allSchoolIds());
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private void requireTenantScope(Actor actor) {
    var allSchools = schools.allSchoolIds();
    if (allSchools.isEmpty() || !actor.schools().containsAll(allSchools))
      throw new AccessDeniedException("维护租户默认规则需要覆盖租户内全部学校");
  }

  private static void validate(Update update) {
    if (update == null || update.expectedVersion() == null || update.expectedVersion() < 0)
      throw new IllegalArgumentException("需要学员表单规则版本");
    var seen = new java.util.HashSet<String>();
    for (var field : update.fields())
      if (field == null
          || !FIELD_KEYS.contains(field.key())
          || !seen.add(field.key())
          || (field.required() && !field.visible()))
        throw new IllegalArgumentException("学员表单字段规则无效");
    if (!seen.equals(FIELD_KEYS)) throw new IllegalArgumentException("学员表单字段清单不完整");
  }

  private static void requireSchoolScope(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校字段配置权限");
  }

  private static void requireReadableOrMaintainable(ResourceScope scope, UUID schoolId) {
    if (!scope.readableSchoolIds().contains(schoolId)
        && !scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校学员表单读取权限");
  }

  private static long version(Policy policy) {
    return policy == null ? 0 : policy.version();
  }

  private static boolean present(String value) {
    return value != null && !value.isBlank();
  }

  private static String label(String key) {
    return FIELDS.stream()
        .filter(field -> field.key().equals(key))
        .findFirst()
        .orElseThrow()
        .label();
  }
}
