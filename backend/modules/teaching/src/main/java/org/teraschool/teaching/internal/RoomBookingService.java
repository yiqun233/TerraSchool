package org.teraschool.teaching.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.sql.Time;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.RoomBookingOperations;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 教室预订（F15-01）：按教室 + 日期登记行政占位，撤销即释放。
 *
 * <p>预订与排课共用同一份教室事实：登记时同教室同日只要与在用课次、已登记不可用时间或其他有效预订重叠就拒绝， 反过来 {@code TeachingService} 与 {@code
 * SchedulingService} 判定教室占用时也读本表，因此两侧不会各说各话。 数据库层另有 BEFORE INSERT/UPDATE 触发器兜底同一教室同日的 ACTIVE
 * 重叠，服务层先按咨询锁串行再查， 正常请求只会看到业务错误码，触发器只在并发漏检时兜底。
 */
@Service
class RoomBookingService implements RoomBookingOperations {
  /** 一次最多查询 62 天（含首尾日），避免日历控件把整年数据拉成一次请求。 */
  private static final int MAX_SPAN_DAYS = 61;

  private static final int MAX_LIST = 1000;
  private static final int MAX_PURPOSE = 100;
  private static final int MAX_NAME = 50;
  private static final int MAX_MEMO = 200;
  private static final List<String> STATUSES = List.of("ACTIVE", "CANCELED");
  private static final Map<String, String> STATUS_LABELS =
      Map.of("ACTIVE", "有效", "CANCELED", "已撤销");
  private static final String MAINTAIN = "ROOM_BOOKING_MAINTAIN";
  private static final String READ = "ROOM_BOOKING_READ";
  private static final String RESOURCE = "TEACHING";
  private static final String ALL = "ALL";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final TeachingClock clock;

  RoomBookingService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      TeachingClock clock) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.clock = clock;
  }

  @Override
  public List<RoomBookingView> bookings(
      UUID schoolId, String from, String to, UUID roomId, String status) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope(RESOURCE);
      actors.requireAction(READ);
      return tx.execute(
          scope.tenantId(),
          () -> {
            var readable = actors.requireResourceScopeInTransaction(RESOURCE);
            actors.requireActionInTransaction(READ);
            requireReadable(readable, schoolId);
            var window = window(from, to);
            return list(scope.tenantId(), schoolId, window, roomId, status, MAX_LIST);
          });
    }
  }

  @Override
  public RoomBookingView create(CreateRoomBooking command) {
    if (command == null) throw new IllegalArgumentException("需要预订内容");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.roomId() == null) throw new IllegalArgumentException("需要教室");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var bookDate = date(command.bookDate(), "预订日期");
    var startsAt = time(command.startsAt(), "开始时间");
    var endsAt = time(command.endsAt(), "结束时间");
    if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
    var purpose = requiredTrim(command.purpose(), MAX_PURPOSE, "用途");
    var reservedBy = requiredTrim(command.reservedBy(), MAX_NAME, "预订人");
    var contact = trim(command.contact(), MAX_NAME);
    var memo = trim(command.memo(), MAX_MEMO);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            requireWritableSchool(verified, command.schoolId());
            var room = requireRoom(command.schoolId(), command.roomId());
            requireDepartment(command.schoolId(), command.departmentId());
            var fingerprint =
                fingerprint(
                    "room-booking",
                    command.schoolId(),
                    command.roomId(),
                    bookDate,
                    startsAt,
                    endsAt,
                    purpose,
                    reservedBy,
                    contact,
                    command.departmentId(),
                    memo);
            var replayed =
                sql.fetchOne(
                    "select id,fingerprint from teaching.room_booking"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (replayed != null) {
              if (!fingerprint.equals(replayed.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return view(bookingRow(replayed.get("id", UUID.class)));
            }
            // 同教室同日的登记与撤销串行化，避免两个并发登记同时通过重叠检查。
            sql.fetchOne(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                "teaching:room-booking:" + command.roomId() + ":" + bookDate);
            requireOccupancyFree(verified.tenantId(), command.roomId(), bookDate, startsAt, endsAt);
            var id = UUID.randomUUID();
            try {
              sql.execute(
                  "insert into teaching.room_booking"
                      + "(id,tenant_id,school_id,room_id,book_date,starts_at,ends_at,purpose,reserved_by,contact,"
                      + "department_id,source,status,memo,created_by,request_id,fingerprint)"
                      + " values (?,?,?,?,?,?,?,?,?,?,?,'BOOKING','ACTIVE',?,?,?,?)",
                  id,
                  verified.tenantId(),
                  command.schoolId(),
                  command.roomId(),
                  bookDate,
                  Time.valueOf(startsAt),
                  Time.valueOf(endsAt),
                  purpose,
                  reservedBy,
                  contact,
                  command.departmentId(),
                  memo,
                  verified.accountId(),
                  command.requestId(),
                  fingerprint);
            } catch (RuntimeException error) {
              if (overlapViolation(error)) throw new TeachingConflict("ROOM_BOOKING_OVERLAP");
              throw error;
            }
            audit(
                verified.tenantId(),
                verified.accountId(),
                "ROOM_BOOKING_CREATED",
                id,
                command.schoolId(),
                "room="
                    + Objects.toString(room.get("name", String.class), "")
                    + ";date="
                    + bookDate
                    + ";time="
                    + startsAt
                    + "-"
                    + endsAt);
            return view(bookingRow(id));
          });
    }
  }

  @Override
  public RoomBookingView cancel(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要预订编号");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            var row =
                sql.fetchOne(
                    "select id,school_id,room_id,book_date,status from teaching.room_booking"
                        + " where tenant_id=? and id=? for update",
                    verified.tenantId(),
                    id);
            if (row == null) throw new TeachingConflict("ROOM_BOOKING_NOT_FOUND");
            var schoolId = row.get("school_id", UUID.class);
            requireWritableSchool(verified, schoolId);
            // 撤销是状态迁移：重复撤销返回同一条已撤销记录，不重复写审计。
            if ("CANCELED".equals(row.get("status", String.class))) return view(bookingRow(id));
            sql.execute(
                "update teaching.room_booking set status='CANCELED',"
                    + "canceled_at=CURRENT_TIMESTAMP,canceled_by=?,version=version+1"
                    + " where tenant_id=? and id=? and status='ACTIVE'",
                verified.accountId(),
                verified.tenantId(),
                id);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "ROOM_BOOKING_CANCELED",
                id,
                schoolId,
                "date=" + row.get("book_date", LocalDate.class));
            return view(bookingRow(id));
          });
    }
  }

  @Override
  public String exportCsv(UUID schoolId, String from, String to, UUID roomId, String status) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope(RESOURCE);
      actors.requireAction(READ);
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction(RESOURCE);
            actors.requireActionInTransaction(READ);
            requireReadable(verified, schoolId);
            var window = window(from, to);
            var rows =
                load(scope.tenantId(), schoolId, window, roomId, status, CsvExport.MAX_ROWS + 1);
            CsvExport.requireComplete(rows.size());
            var csv = new StringBuilder("\ufeff");
            csv.append("教室,教室编码,校区,日期,开始,结束,用途,预订人,联系人,部门,来源,状态,备注,登记人,登记时间,撤销人,撤销时间\r\n");
            for (var row : rows) {
              csv.append(CsvExport.cell(row.get("room_name", String.class)))
                  .append(',')
                  .append(CsvExport.cell(row.get("room_code", String.class)))
                  .append(',')
                  .append(CsvExport.cell(row.get("campus_name", String.class)))
                  .append(',')
                  .append(row.get("book_date", LocalDate.class))
                  .append(',')
                  .append(row.get("starts_at", LocalTime.class))
                  .append(',')
                  .append(row.get("ends_at", LocalTime.class))
                  .append(',')
                  .append(CsvExport.cell(row.get("purpose", String.class)))
                  .append(',')
                  .append(CsvExport.cell(row.get("reserved_by", String.class)))
                  .append(',')
                  .append(CsvExport.cell(row.get("contact", String.class)))
                  .append(',')
                  .append(CsvExport.cell(row.get("department_name", String.class)))
                  .append(',')
                  .append(CsvExport.cell(row.get("source", String.class)))
                  .append(',')
                  .append(
                      CsvExport.cell(
                          STATUS_LABELS.getOrDefault(row.get("status", String.class), "")))
                  .append(',')
                  .append(CsvExport.cell(row.get("memo", String.class)))
                  .append(',')
                  .append(CsvExport.cell(row.get("created_by_login", String.class)))
                  .append(',')
                  .append(CsvExport.cell(timestamp(row.get("created_at", OffsetDateTime.class))))
                  .append(',')
                  .append(CsvExport.cell(row.get("canceled_by_login", String.class)))
                  .append(',')
                  .append(CsvExport.cell(timestamp(row.get("canceled_at", OffsetDateTime.class))))
                  .append("\r\n");
            }
            audit(
                verified.tenantId(),
                verified.accountId(),
                "ROOM_BOOKING_EXPORTED",
                schoolId,
                schoolId,
                "range=" + window.from() + ".." + window.to() + ";rows=" + rows.size());
            return csv.toString();
          });
    }
  }

  private record Window(LocalDate from, LocalDate to) {}

  private List<RoomBookingView> list(
      UUID tenantId, UUID schoolId, Window window, UUID roomId, String status, int limit) {
    var out = new ArrayList<RoomBookingView>();
    for (var row : load(tenantId, schoolId, window, roomId, status, limit)) out.add(view(row));
    return List.copyOf(out);
  }

  private List<Record> load(
      UUID tenantId, UUID schoolId, Window window, UUID roomId, String status, int limit) {
    var sqlText =
        new StringBuilder(
                "select b.id,b.school_id,s.name as school_name,b.room_id,r.name as room_name,")
            .append("r.code as room_code,u.name as campus_name,b.book_date,b.starts_at,b.ends_at,")
            .append("b.purpose,b.reserved_by,b.contact,b.department_id,d.name as department_name,")
            .append(
                "b.source,b.status,b.memo,b.created_by,ca.login as created_by_login,b.created_at,")
            .append("b.canceled_at,cca.login as canceled_by_login,b.version")
            .append(" from teaching.room_booking b")
            .append(" join organization.room r on r.tenant_id=b.tenant_id and r.id=b.room_id")
            .append(
                " left join organization.unit s on s.tenant_id=b.tenant_id and s.id=b.school_id")
            .append(
                " left join organization.unit u on u.tenant_id=b.tenant_id and u.id=r.campus_id")
            .append(
                " left join organization.unit d on d.tenant_id=b.tenant_id and d.id=b.department_id")
            .append(
                " left join identity.account ca on ca.tenant_id=b.tenant_id and ca.id=b.created_by")
            .append(
                " left join identity.account cca on cca.tenant_id=b.tenant_id and cca.id=b.canceled_by")
            .append(" where b.tenant_id=? and b.school_id=? and b.book_date between ? and ?");
    var params = new ArrayList<Object>();
    params.add(tenantId);
    params.add(schoolId);
    params.add(window.from());
    params.add(window.to());
    if (roomId != null) {
      sqlText.append(" and b.room_id=?");
      params.add(roomId);
    }
    var wanted = statusFilter(status);
    if (wanted != null) {
      sqlText.append(" and b.status=?");
      params.add(wanted);
    }
    sqlText.append(" order by b.book_date,b.starts_at,b.id limit ?");
    params.add(limit);
    return sql.fetch(sqlText.toString(), params.toArray());
  }

  /** 省略状态只看有效预订；ALL 表示有效与已撤销都要。 */
  private static String statusFilter(String value) {
    if (value == null || value.isBlank()) return "ACTIVE";
    var text = value.strip().toUpperCase(Locale.ROOT);
    if (ALL.equals(text)) return null;
    if (!STATUSES.contains(text))
      throw new IllegalArgumentException("预订状态只能是 ACTIVE、CANCELED 或 ALL");
    return text;
  }

  private Window window(String fromText, String toText) {
    var from = fromText == null || fromText.isBlank() ? clock.today() : date(fromText, "开始日期");
    var to = toText == null || toText.isBlank() ? from.plusDays(30) : date(toText, "结束日期");
    if (to.isBefore(from)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(from, to) > MAX_SPAN_DAYS)
      throw new IllegalArgumentException("一次最多查看 62 天");
    return new Window(from, to);
  }

  /** 教室必须是本校本租户的在用教室；停用教室不再接受新预订，历史预订照常可查可撤销。 */
  private Record requireRoom(UUID schoolId, UUID roomId) {
    var row =
        sql.fetchOne(
            "select id,name,code,campus_id,active from organization.room where school_id=? and id=?",
            schoolId,
            roomId);
    if (row == null) throw new TeachingConflict("ROOM_NOT_FOUND");
    if (!Boolean.TRUE.equals(row.get("active", Boolean.class)))
      throw new TeachingConflict("ROOM_INACTIVE");
    return row;
  }

  private void requireDepartment(UUID schoolId, UUID departmentId) {
    if (departmentId == null) return;
    var found =
        sql.fetchExists(
            sql.selectOne()
                .from("organization.unit")
                .where("id=?", departmentId)
                .and("school_id=?", schoolId));
    if (!found) throw new TeachingConflict("DEPARTMENT_NOT_FOUND");
  }

  /** 预订与课次、不可用时间、其他有效预订互斥；三类分别给出可区分的错误码，便于前端指明原因。 */
  private void requireOccupancyFree(
      UUID tenantId, UUID roomId, LocalDate bookDate, LocalTime startsAt, LocalTime endsAt) {
    var booking =
        sql.fetchOne(
            "select id,purpose from teaching.room_booking where tenant_id=? and room_id=?"
                + " and book_date=? and status='ACTIVE' and starts_at<? and ends_at>?",
            tenantId,
            roomId,
            bookDate,
            Time.valueOf(endsAt),
            Time.valueOf(startsAt));
    if (booking != null) throw new TeachingConflict("ROOM_BOOKING_OVERLAP");
    var lesson =
        sql.fetchOne(
            "select id from teaching.occupied_lesson where room_id=? and lesson_date=?"
                + " and starts_at<? and ends_at>? limit 1",
            roomId,
            bookDate,
            Time.valueOf(endsAt),
            Time.valueOf(startsAt));
    if (lesson != null) throw new TeachingConflict("ROOM_BOOKING_LESSON_CONFLICT");
    var block =
        sql.fetchOne(
            "select id from teaching.resource_block where room_id=? and block_date=?"
                + " and starts_at<? and ends_at>? and revoked_at is null limit 1",
            roomId,
            bookDate,
            Time.valueOf(endsAt),
            Time.valueOf(startsAt));
    if (block != null) throw new TeachingConflict("ROOM_BOOKING_BLOCK_CONFLICT");
  }

  private Record bookingRow(UUID id) {
    var row =
        sql.fetchOne(
            "select b.id,b.school_id,s.name as school_name,b.room_id,r.name as room_name,"
                + "r.code as room_code,u.name as campus_name,b.book_date,b.starts_at,b.ends_at,"
                + "b.purpose,b.reserved_by,b.contact,b.department_id,d.name as department_name,"
                + "b.source,b.status,b.memo,b.created_by,ca.login as created_by_login,b.created_at,"
                + "b.canceled_at,cca.login as canceled_by_login,b.version"
                + " from teaching.room_booking b"
                + " join organization.room r on r.id=b.room_id"
                + " left join organization.unit s on s.id=b.school_id"
                + " left join organization.unit u on u.id=r.campus_id"
                + " left join organization.unit d on d.id=b.department_id"
                + " left join identity.account ca on ca.id=b.created_by"
                + " left join identity.account cca on cca.id=b.canceled_by"
                + " where b.id=?",
            id);
    if (row == null) throw new TeachingConflict("ROOM_BOOKING_NOT_FOUND");
    return row;
  }

  private static RoomBookingView view(Record row) {
    var startsAt = row.get("starts_at", LocalTime.class);
    var endsAt = row.get("ends_at", LocalTime.class);
    var createdAt = row.get("created_at", OffsetDateTime.class);
    var canceledAt = row.get("canceled_at", OffsetDateTime.class);
    return new RoomBookingView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        row.get("room_id", UUID.class),
        row.get("room_name", String.class),
        row.get("room_code", String.class),
        row.get("campus_name", String.class),
        row.get("book_date", LocalDate.class).toString(),
        startsAt == null ? null : startsAt.toString(),
        endsAt == null ? null : endsAt.toString(),
        row.get("purpose", String.class),
        row.get("reserved_by", String.class),
        row.get("contact", String.class),
        row.get("department_id", UUID.class),
        row.get("department_name", String.class),
        row.get("source", String.class),
        row.get("status", String.class),
        row.get("memo", String.class),
        row.get("created_by", UUID.class),
        row.get("created_by_login", String.class),
        createdAt == null ? null : createdAt.toString(),
        row.get("canceled_by_login", String.class),
        canceledAt == null ? null : canceledAt.toString(),
        row.get("version", Long.class));
  }

  private static String timestamp(OffsetDateTime value) {
    return value == null ? "" : value.toString();
  }

  private void requireReadable(ResourceScope scope, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务读取权限");
  }

  private void requireWritableSchool(Actor verified, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的教务维护权限");
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能维护教室预订");
  }

  private void audit(
      UUID tenantId, UUID accountId, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.teaching_event"
            + "(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        tenantId,
        accountId,
        action,
        resourceId,
        schoolId,
        fields.length() > 400 ? fields.substring(0, 400) : fields,
        RequestTrace.id());
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  private static LocalTime time(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      var text = value.strip();
      return text.length() == 5 ? LocalTime.parse(text + ":00") : LocalTime.parse(text);
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  private static String trim(String value, int max) {
    if (value == null) return null;
    var text = value.strip();
    if (text.isEmpty()) return null;
    if (text.length() > max) throw new IllegalArgumentException("最长 " + max + " 字");
    return text;
  }

  private static String requiredTrim(String value, int max, String label) {
    var text = trim(value, max);
    if (text == null) throw new IllegalArgumentException("需要" + label);
    return text;
  }

  private static String fingerprint(Object... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      var builder = new StringBuilder();
      for (var part : parts) builder.append(Objects.toString(part, "")).append('\n');
      return HexFormat.of()
          .formatHex(digest.digest(builder.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  /** 触发器兜底的重叠错误：SQLSTATE 23P01 或约束名 room_booking_no_overlap。 */
  private static boolean overlapViolation(Throwable error) {
    for (var cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sqlError
          && ("23P01".equals(sqlError.getSQLState())
              || Objects.toString(sqlError.getMessage(), "").contains("room_booking_no_overlap")))
        return true;
    }
    return false;
  }
}
