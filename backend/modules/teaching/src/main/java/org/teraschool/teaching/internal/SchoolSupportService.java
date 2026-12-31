package org.teraschool.teaching.internal;

import java.util.*;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.*;
import org.teraschool.organization.api.PersonnelDirectory;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.*;

@Service
class SchoolSupportService implements SchoolSupport {
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final PersonnelDirectory personnel;
  private final AuthorizationEligibility auth;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final TeachingClock clock;

  SchoolSupportService(
      CurrentActor actors,
      SchoolAccess schools,
      PersonnelDirectory personnel,
      AuthorizationEligibility auth,
      TenantTransactions tx,
      DSLContext sql,
      TeachingClock clock) {
    this.actors = actors;
    this.schools = schools;
    this.personnel = personnel;
    this.auth = auth;
    this.tx = tx;
    this.sql = sql;
    this.clock = clock;
  }

  public List<School> schools() {
    var ctx = actors.sessionContext();
    return tx.execute(
        ctx.tenantId(),
        () -> {
          var a = TeachingReporting.workbenchActor(actors::requireActionInTransaction);
          return a.schools().stream()
              .sorted()
              .filter(id -> schools.require(id).active())
              .map(id -> new School(id, schools.require(id).name(), manage(a.accountId(), id)))
              .toList();
        });
  }

  private boolean manage(UUID account, UUID school) {
    return auth.hasActionAtSchool(account, "TEACHING_MAINTAIN", school);
  }

  private Actor check(UUID school) {
    var a = TeachingReporting.workbenchActor(actors::requireActionInTransaction);
    if (!a.schools().contains(school) || !schools.require(school).active()) throw denied();
    return a;
  }

  private AccessDeniedException denied() {
    return new AccessDeniedException("无此学校或工单权限");
  }

  private List<Person> handlers(UUID school, List<PersonnelDirectory.Employee> employees) {
    return employees.stream()
        .filter(PersonnelDirectory.Employee::active)
        .filter(e -> manage(e.accountId(), school))
        .map(e -> new Person(e.accountId(), e.name()))
        .distinct()
        .toList();
  }

  public Board board(UUID school) {
    var ctx = actors.sessionContext();
    return tx.execute(
        ctx.tenantId(),
        () -> {
          var me = check(school).accountId();
          var manager = manage(me, school);
          var employees = personnel.linkedEmployees(school);
          var names = new HashMap<UUID, String>();
          employees.forEach(e -> names.put(e.accountId(), e.name()));
          var rows =
              sql.fetch(
                  "select t.id,t.author_id,t.assignee_id,t.state,t.version from teaching.help_ticket t where t.school_id=? and (t.author_id=? or ?) order by t.updated_at desc,t.id",
                  school,
                  me,
                  manager);
          var history = new HashMap<UUID, List<Event>>();
          for (var r :
              sql.fetch(
                  "select h.ticket_id,h.actor_id,h.assignee_id,h.state,h.note,h.created_at from teaching.help_event h join teaching.help_ticket t on t.id=h.ticket_id where t.school_id=? and (t.author_id=? or ?) order by h.version",
                  school,
                  me,
                  manager)) {
            history
                .computeIfAbsent(r.get("ticket_id", UUID.class), k -> new ArrayList<>())
                .add(
                    new Event(
                        names.get(r.get("actor_id", UUID.class)),
                        names.get(r.get("assignee_id", UUID.class)),
                        r.get("state", String.class),
                        r.get("note", String.class),
                        r.get("created_at", java.time.OffsetDateTime.class)
                            .toInstant()
                            .toString()));
          }
          return new Board(
              manager ? handlers(school, employees) : List.of(),
              rows.map(
                  r ->
                      new Ticket(
                          r.get("id", UUID.class),
                          names.getOrDefault(r.get("author_id", UUID.class), "校内用户"),
                          me.equals(r.get("author_id", UUID.class)),
                          me.equals(r.get("assignee_id", UUID.class)),
                          r.get("state", String.class),
                          r.get("version", Long.class),
                          history.getOrDefault(r.get("id", UUID.class), List.of()))));
        });
  }

  public void change(Change cmd) {
    if (cmd == null || cmd.schoolId() == null || cmd.ticketId() == null || cmd.action() == null)
      throw new IllegalArgumentException("缺少工单信息");
    var note = cmd.note() == null ? "" : cmd.note().strip();
    if (note.isEmpty() || note.length() > 1000) throw new IllegalArgumentException("请填写1至1000字说明");
    var ctx = actors.sessionContext();
    tx.execute(
        ctx.tenantId(),
        () -> {
          var school = cmd.schoolId();
          var me = check(school).accountId();
          var id = cmd.ticketId();
          UUID handler = null;
          String state;
          long version = 0;
          if ("CREATE".equals(cmd.action())) {
            state = "OPEN";
            if (sql.execute(
                    "insert into teaching.help_ticket(tenant_id,school_id,id,author_id,message,state) values(?,?,?,?,?,?) on conflict do nothing",
                    ctx.tenantId(),
                    school,
                    id,
                    me,
                    note,
                    state)
                != 1) throw new TeachingConflict("VERSION_CONFLICT");
          } else {
            var r =
                sql.fetchOne(
                    "select author_id,assignee_id,state,version from teaching.help_ticket where school_id=? and id=? for update",
                    school,
                    id);
            if (r == null) throw denied();
            var old = r.get("state", String.class);
            handler = r.get("assignee_id", UUID.class);
            switch (cmd.action()) {
              case "ASSIGN" -> {
                if (!manage(me, school)
                    || !Set.of("OPEN", "ASSIGNED").contains(old)
                    || handlers(school, personnel.linkedEmployees(school)).stream()
                        .noneMatch(h -> h.id().equals(cmd.handler()))) throw denied();
                handler = cmd.handler();
                state = "ASSIGNED";
              }
              case "RESOLVE" -> {
                if (!manage(me, school) || !me.equals(handler) || !"ASSIGNED".equals(old))
                  throw denied();
                state = "RESOLVED";
              }
              case "CLOSE", "REOPEN" -> {
                if (!me.equals(r.get("author_id", UUID.class)) || !"RESOLVED".equals(old))
                  throw denied();
                state = "CLOSE".equals(cmd.action()) ? "CLOSED" : "OPEN";
                if ("OPEN".equals(state)) handler = null;
              }
              default -> throw new IllegalArgumentException("不支持的工单操作");
            }
            if (!Objects.equals(cmd.version(), r.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            version = cmd.version() + 1;
            sql.execute(
                "update teaching.help_ticket set assignee_id=?,state=?,version=?,updated_at=now() where id=?",
                handler,
                state,
                version,
                id);
          }
          sql.execute(
              "insert into teaching.help_event(tenant_id,ticket_id,version,actor_id,assignee_id,state,note) values(?,?,?,?,?,?,?)",
              ctx.tenantId(),
              id,
              version,
              me,
              handler,
              state,
              note);
          return true;
        });
  }

  public List<SmsItem> sms(UUID school, List<UUID> ids) {
    var scope = actors.requireAction("TEACHING_MAINTAIN");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var actor = actors.requireActionInTransaction("TEACHING_MAINTAIN");
          if (!actor.schools().contains(school) || !schools.require(school).active())
            throw denied();
          var day = clock.today();
          var start = day.atStartOfDay(clock.zone()).toOffsetDateTime();
          var end = day.plusDays(1).atStartOfDay(clock.zone()).toOffsetDateTime();
          if (ids != null) {
            if (ids.isEmpty() || ids.size() > 500)
              throw new IllegalArgumentException("每批选择1至500条调整");
            schools.lockTenant(actor.tenantId());
          }
          var batch = UUID.randomUUID();
          var rows =
              sql.fetch(
                  "select r.id,l.teacher_id,r.old_lesson_date,r.old_starts_at,r.new_lesson_date,r.new_starts_at,r.new_ends_at,s.state from teaching.lesson_reschedule r join teaching.lesson l on l.id=r.lesson_id join teaching.class c on c.id=l.class_id left join teaching.reschedule_sms s on s.change_id=r.id and s.teacher_id=l.teacher_id where c.school_id=? and r.created_at>=?::timestamptz and r.created_at<?::timestamptz and l.status='PUBLISHED' and l.lesson_date=r.new_lesson_date and l.starts_at=r.new_starts_at and l.ends_at=r.new_ends_at and not exists(select 1 from teaching.lesson_reschedule newer where newer.lesson_id=r.lesson_id and (newer.created_at,newer.id)>(r.created_at,r.id)) order by r.created_at desc",
                  school,
                  start,
                  end);
          var teachers = personnel.activeTeacherNames(rows.getValues("teacher_id", UUID.class));
          var result = new ArrayList<SmsItem>();
          for (var r : rows) {
            var id = r.get("id", UUID.class);
            var name = teachers.get(r.get("teacher_id", UUID.class));
            var after =
                r.get("new_lesson_date", java.time.LocalDate.class)
                    .atTime(r.get("new_starts_at", java.time.LocalTime.class));
            String state =
                !after.isAfter(clock.now())
                    ? "EXPIRED"
                    : name == null ? "NO_TEACHER" : r.get("state", String.class);
            if (state == null && ids != null && ids.contains(id)) {
              sql.execute(
                  "insert into teaching.reschedule_sms(tenant_id,school_id,change_id,teacher_id,batch_id,created_by,business_day) values(?,?,?,?,?,?,?) on conflict do nothing",
                  actor.tenantId(),
                  school,
                  id,
                  r.get("teacher_id", UUID.class),
                  batch,
                  actor.accountId(),
                  day);
              state = "BLOCKED";
            }
            result.add(
                new SmsItem(
                    id,
                    name,
                    r.get("old_lesson_date") + " " + r.get("old_starts_at"),
                    after.toString().replace('T', ' '),
                    state == null ? "READY" : state));
          }
          if (ids != null && !rows.getValues("id", UUID.class).containsAll(ids))
            throw new TeachingConflict("VERSION_CONFLICT");
          return result;
        });
  }
}
