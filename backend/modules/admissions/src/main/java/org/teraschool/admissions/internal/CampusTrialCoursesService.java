package org.teraschool.admissions.internal;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CampusTrialCourses;
import org.teraschool.admissions.api.TrialConflict;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 校区可预约试听课程范围：读取本校全部试听课程并标记校区勾选，保存为集合替换。
 *
 * <p>校区必须属于当前租户、类型为 CAMPUS 且启用；跨校课程、重复课程与不存在的课程都在写库前拒绝。
 * 读取要求 TRIAL_READ，写入要求 TRIAL_MAINTAIN，均需该校区的学校在账号可见范围内。
 */
@Service
class CampusTrialCoursesService implements CampusTrialCourses {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  CampusTrialCoursesService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public CampusTrialCoursesView list(UUID campusId) {
    requireCampusId(campusId);
    var scope = actors.requireAction("TRIAL_READ");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TRIAL_READ");
          var campus = requireCampus(verified.tenantId(), campusId);
          requireActive(campus);
          requireReadable(verified, campus.schoolId());
          return view(campus, items(verified.tenantId(), campus));
        });
  }

  @Override
  public CampusTrialCoursesView save(UUID campusId, SaveCampusTrialCourses input) {
    requireCampusId(campusId);
    if (input == null || input.trialCourseIds() == null) {
      throw new IllegalArgumentException("缺少试听课程列表");
    }
    var ids = normalizeCourseIds(input.trialCourseIds());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TRIAL_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
            var campus = requireCampus(verified.tenantId(), campusId);
            requireActive(campus);
            requireMaintainable(verified, campus.schoolId());
            requireCoursesInSchool(verified.tenantId(), campus.schoolId(), ids);
            // 集合替换：先清空该校区现有选择，再按提交顺序写入，保证删除的课程不再保留关联。
            sql.execute(
                "delete from admissions.campus_trial_course"
                    + " where tenant_id=? and campus_id=?",
                verified.tenantId(),
                campusId);
            for (var trialCourseId : ids) {
              sql.execute(
                  "insert into admissions.campus_trial_course"
                      + "(id,tenant_id,school_id,campus_id,trial_course_id,created_by)"
                      + " values (?,?,?,?,?,?)",
                  UUID.randomUUID(),
                  verified.tenantId(),
                  campus.schoolId(),
                  campusId,
                  trialCourseId,
                  verified.accountId());
            }
            audit(verified, campus, ids);
            return view(campus, items(verified.tenantId(), campus));
          });
    }
  }

  private List<UUID> normalizeCourseIds(List<UUID> raw) {
    var ids = new ArrayList<UUID>(raw.size());
    var seen = new HashSet<UUID>();
    for (var id : raw) {
      if (id == null) throw new IllegalArgumentException("试听课程标识不能为空");
      if (!seen.add(id)) throw new TrialConflict("DUPLICATE_TRIAL_COURSE");
      ids.add(id);
    }
    return ids;
  }

  /** 校验每门课程都属于本校且存在；跨校与不存在统一报同一个冲突码，避免泄露他校课程信息。 */
  private void requireCoursesInSchool(UUID tenantId, UUID schoolId, List<UUID> ids) {
    if (ids.isEmpty()) return;
    var marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    var args = new ArrayList<Object>(ids.size() + 2);
    args.add(tenantId);
    args.add(schoolId);
    args.addAll(ids);
    var found =
        sql.fetch(
                "select id from admissions.trial_course"
                    + " where tenant_id=? and school_id=? and id in (" + marks + ")",
                args.toArray())
            .getValues("id", UUID.class);
    if (found.size() != ids.size()) throw new TrialConflict("TRIAL_COURSE_NOT_FOUND");
  }

  private List<CampusTrialCourseView> items(UUID tenantId, Campus campus) {
    var rows =
        sql.fetch(
            "select c.id,c.name,c.status,"
                + "exists(select 1 from admissions.campus_trial_course x"
                + " where x.tenant_id=c.tenant_id and x.campus_id=? and x.trial_course_id=c.id)"
                + " as selected"
                + " from admissions.trial_course c"
                + " where c.tenant_id=? and c.school_id=?"
                + " order by case when c.status='ACTIVE' then 0 else 1 end,c.name,c.id",
            campus.id(),
            tenantId,
            campus.schoolId());
    return rows.stream()
        .map(
            row ->
                new CampusTrialCourseView(
                    row.get("id", UUID.class),
                    row.get("name", String.class),
                    row.get("status", String.class),
                    row.get("selected", Boolean.class)))
        .toList();
  }

  private CampusTrialCoursesView view(Campus campus, List<CampusTrialCourseView> items) {
    return new CampusTrialCoursesView(campus.id(), campus.name(), items);
  }

  /** 校区必须是当前租户的组织节点且类型为 CAMPUS；跨租户与不存在都按不可访问处理。 */
  private Campus requireCampus(UUID tenantId, UUID campusId) {
    var row =
        sql.fetchOne(
            "select id,school_id,kind,name,active from organization.unit"
                + " where tenant_id=? and id=?",
            tenantId,
            campusId);
    if (row == null) throw new AccessDeniedException("校区不存在或不可访问");
    if (!"CAMPUS".equals(row.get("kind", String.class))) {
      throw new IllegalArgumentException("所选组织不是校区");
    }
    return new Campus(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("active", Boolean.class));
  }

  private void requireActive(Campus campus) {
    if (!campus.active()) throw new TrialConflict("CAMPUS_INACTIVE");
  }

  private void requireReadable(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) {
      throw new AccessDeniedException("无权查看该校区试听课程");
    }
  }

  private void requireMaintainable(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) {
      throw new AccessDeniedException("无权维护该校区试听课程");
    }
    if (!schools.require(schoolId).active()) {
      throw new IllegalArgumentException("学校已停用");
    }
  }

  /** 写一条试听审计事件；集合替换只记动作、字段与课程标识，不把整表快照写入审计。 */
  private void audit(Actor actor, Campus campus, List<UUID> ids) {
    var detail =
        truncate(
            "trialCourseIds="
                + ids.stream().map(UUID::toString).collect(Collectors.joining(",")),
            500);
    sql.execute(
        "insert into audit.trial_event"
            + "(tenant_id,actor_id,school_id,action,changed_fields,detail,trace_id)"
            + " values (?,?,?,'CAMPUS_TRIAL_COURSES_UPDATED','trialCourseIds',?,?)",
        actor.tenantId(),
        actor.accountId(),
        campus.schoolId(),
        detail,
        RequestTrace.id());
  }

  private static void requireCampusId(UUID campusId) {
    if (campusId == null) throw new IllegalArgumentException("缺少校区标识");
  }

  private static String truncate(String value, int limit) {
    if (value == null) return null;
    return value.length() <= limit ? value : value.substring(0, limit);
  }

  private record Campus(UUID id, UUID schoolId, String name, boolean active) {}
}
