package org.teraschool.teaching.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.ClassAdvisorOperations;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 班级学习顾问（班级负责人）分派。
 *
 * <p>独立于班级设置：分派只需要 ADVISOR_ASSIGN，不复用 TEACHING_MAINTAIN，避免把工作台分派放大成整班维护权。写入沿用教学模块的 机构锁 → 幂等请求号 →
 * 版本号 → 追溯事件范式；负责人必须是本校在职员工账号。
 */
@Service
class ClassAdvisorService implements ClassAdvisorOperations {
  private static final String ACTION = "ADVISOR_ASSIGN";
  private static final int MAX_REASON = 200;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final OrganizationQueries organizationQueries;

  ClassAdvisorService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      OrganizationQueries organizationQueries) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.organizationQueries = organizationQueries;
  }

  @Override
  public ClassAdvisorView assignAdvisor(UUID classId, AssignClassAdvisor command) {
    if (classId == null
        || command == null
        || command.requestId() == null
        || command.expectedVersion() == null
        || command.expectedVersion() < 0
        || command.advisorAccountId() == null)
      throw new IllegalArgumentException("需要班级、请求号、版本和学习顾问");
    var reason = command.reason() == null ? null : command.reason().strip();
    if (reason != null && reason.length() > MAX_REASON)
      throw new IllegalArgumentException("分派原因最多 " + MAX_REASON + " 字");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction(ACTION);
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(ACTION);
            var cls = classRow(classId);
            if (cls == null || !verified.schools().contains(cls.get("school_id", UUID.class)))
              throw new AccessDeniedException("班级不存在或不可访问");
            var schoolId = cls.get("school_id", UUID.class);
            var fingerprint =
                fingerprint(classId, command.expectedVersion(), command.advisorAccountId(), reason);
            if (replay(verified, command.requestId(), fingerprint)) {
              var replayed = classRow(classId);
              return new ClassAdvisorView(
                  classId,
                  replayed.get("owner_account_id", UUID.class),
                  replayed.get("version", Long.class));
            }
            if ("CLOSED".equals(cls.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_EDITABLE");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能分派学习顾问");
            long version = cls.get("version", Long.class);
            if (version != command.expectedVersion())
              throw new TeachingConflict("VERSION_CONFLICT");
            if (!organizationQueries.isActiveSchoolEmployee(schoolId, command.advisorAccountId()))
              throw new TeachingConflict("ADVISOR_NOT_ACTIVE_IN_SCHOOL");
            UUID previous = cls.get("owner_account_id", UUID.class);
            int updated =
                sql.execute(
                    "update teaching.class set owner_account_id=?,version=version+1"
                        + " where id=? and version=?",
                    command.advisorAccountId(),
                    classId,
                    version);
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into teaching.class_advisor_request"
                    + "(tenant_id,actor_id,request_id,class_id,fingerprint) values (?,?,?,?,?)",
                verified.tenantId(),
                verified.accountId(),
                command.requestId(),
                classId,
                fingerprint);
            sql.execute(
                "insert into audit.teaching_event"
                    + "(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,?,?,?,?,?)",
                verified.tenantId(),
                verified.accountId(),
                "CLASS_ADVISOR_ASSIGNED",
                classId,
                schoolId,
                "owner="
                    + Objects.toString(previous, "-")
                    + "->"
                    + command.advisorAccountId()
                    + (reason == null ? "" : ";reason=" + reason),
                RequestTrace.id());
            return new ClassAdvisorView(
                classId, command.advisorAccountId(), command.expectedVersion() + 1);
          });
    }
  }

  private Record classRow(UUID classId) {
    return sql.fetchOne(
        "select id,school_id,status,version,owner_account_id from teaching.class where id=?",
        classId);
  }

  private boolean replay(Actor verified, UUID requestId, String fingerprint) {
    var row =
        sql.fetchOne(
            "select fingerprint from teaching.class_advisor_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            verified.tenantId(),
            verified.accountId(),
            requestId);
    if (row == null) return false;
    if (!fingerprint.equals(row.get("fingerprint", String.class)))
      throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
    return true;
  }

  private static String fingerprint(UUID classId, Long version, UUID advisor, String reason) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      var value =
          ACTION
              + "\n"
              + classId
              + "\n"
              + version
              + "\n"
              + advisor
              + "\n"
              + Objects.toString(reason, "");
      return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }
}
