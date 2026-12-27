package org.teraschool.archive.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.platform.api.RequestTrace;

/**
 * 门户相关档案动作共用的授权、学员定位与审计写入。
 *
 * <p>学员账号维护与学习跟进都是“学员档案上的动作”，因此先用 STUDENT 资源范围确定能看哪些学校， 再与该目录动作自身的学校范围相交：只有同时具备档案可见性与动作授权才能落库。
 */
@Service
public class PortalAccess {
  private final DSLContext sql;

  private final StudentDirectory directory;

  public PortalAccess(
      DSLContext sql, @org.springframework.context.annotation.Lazy StudentDirectory directory) {
    this.directory = directory;
    this.sql = sql;
  }

  /** 资源范围与动作学校范围相交；空集合表示该账号在任何学校都不能执行此动作。 */
  public Set<UUID> intersect(ResourceScope scope, Actor action) {
    var schools = new HashSet<>(scope.readableSchoolIds());
    schools.retainAll(action.schools());
    return Set.copyOf(schools);
  }

  String visibility(ResourceScope scope, List<Object> args) {
    var filter = directory.studentDataScopeFilter(scope, false);
    args.addAll(filter.args());
    return filter.sql();
  }

  boolean readable(ResourceScope scope, UUID school, String field) {
    return scope.readableSchoolIds().contains(school)
        && directory.canReadField(scope, school, field);
  }

  /** 学员必须存在、未合并且在授权学校内。 */
  public Record requireStudent(ResourceScope scope, Set<UUID> schools, UUID studentId) {
    if (studentId == null) throw new IllegalArgumentException("需要学员");
    if (schools.isEmpty()) throw new AccessDeniedException("无学员档案权限");
    var args = new ArrayList<Object>();
    args.add(studentId);
    args.addAll(schools);
    var row =
        sql.fetchOne(
            "select id,school_id,student_no,name,status from archive.student s"
                + " where id=? and merged_into_id is null and school_id in ("
                + marks(schools.size())
                + ")"
                + visibility(scope, args),
            args.toArray());
    if (row == null) throw new AccessDeniedException("学员档案不存在或不可访问");
    return row;
  }

  /** 指定学校必须同时落在资源范围与动作范围内。 */
  public void requireSchool(ResourceScope scope, Set<UUID> schools, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId)) throw new AccessDeniedException("无学校读取权限");
    if (!schools.contains(schoolId)) throw new AccessDeniedException("无学员档案权限");
  }

  public void audit(
      ResourceScope scope, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.student_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        action,
        resourceId,
        schoolId,
        fields == null ? "" : fields,
        traceId());
  }

  /** 请求指纹：同一 requestId 的重复提交必须携带完全相同的参数。 */
  public String fingerprint(String... values) {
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

  /** 审计 trace 不允许为空；非请求线程退回独立编号。 */
  public static UUID traceId() {
    var trace = RequestTrace.id();
    return trace == null ? UUID.randomUUID() : trace;
  }

  public static String marks(int size) {
    if (size < 1) throw new IllegalArgumentException("学校范围为空");
    return String.join(",", java.util.Collections.nCopies(size, "?"));
  }

  /** 读取多个学校内的一行；用于按主键回查已写入的关联。 */
  public List<Record> list(String sqlText, Object... args) {
    return sql.fetch(sqlText, args);
  }
}
