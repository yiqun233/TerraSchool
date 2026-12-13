package org.teraschool.servicerecords.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.ResourceScope;

/** 服务记录三个用例共享的校验、范围与格式工具。 */
@Component
public class ServiceRecordSupport {
  static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
  private final DSLContext sql;

  ServiceRecordSupport(DSLContext sql) {
    this.sql = sql;
  }

  static Set<UUID> readable(ResourceScope scope, Actor action) {
    var result = new LinkedHashSet<>(scope.readableSchoolIds());
    result.retainAll(action.schools());
    return result;
  }

  static void requireSchool(Set<UUID> schools, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!schools.contains(schoolId)) throw new AccessDeniedException("无该学校的服务记录权限");
  }

  static void requirePage(int page, int size) {
    if (page < 0 || page > 100000) throw new IllegalArgumentException("分页页码无效");
    if (size < 1 || size > 100) throw new IllegalArgumentException("分页大小须在 1 到 100 之间");
  }

  static String text(String value, String label, int max) {
    var text = value == null ? "" : value.strip();
    if (text.isEmpty() || text.length() > max)
      throw new IllegalArgumentException(label + "必填且不超过 " + max + " 字");
    if (text.codePoints()
        .anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t'))
      throw new IllegalArgumentException(label + "含无效字符");
    return text;
  }

  static String optionalText(String value, String label, int max) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max) throw new IllegalArgumentException(label + "不能超过 " + max + " 字");
    if (text.codePoints()
        .anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t'))
      throw new IllegalArgumentException(label + "含无效字符");
    return text;
  }

  static LocalDate date(String input, String label, boolean optional) {
    if (optional && (input == null || input.isBlank())) return null;
    try {
      if (input == null || !input.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
        throw new IllegalArgumentException(label + "格式无效");
      var value = LocalDate.parse(input);
      if (value.getYear() < 2000 || value.getYear() > 2100)
        throw new IllegalArgumentException(label + "超出允许范围");
      return value;
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  static OffsetDateTime instant(String input, String label, boolean optional) {
    if (input == null || input.isBlank()) {
      if (optional) return null;
      throw new IllegalArgumentException(label + "必填");
    }
    var text = input.strip();
    try {
      if (text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2})?"))
        return LocalDateTime.parse(text).atZone(BUSINESS_ZONE).toOffsetDateTime();
      return OffsetDateTime.parse(text);
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  static String iso(OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }

  static BigDecimal score(BigDecimal value, String label, BigDecimal max) {
    if (value == null) throw new IllegalArgumentException(label + "必填");
    var normalized = value.setScale(2, RoundingMode.HALF_UP);
    if (normalized.signum() < 0) throw new IllegalArgumentException(label + "不能为负数");
    if (max != null && normalized.compareTo(max) > 0)
      throw new IllegalArgumentException(label + "不能超过满分");
    return normalized;
  }

  static String fingerprint(String... values) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      digest.update(String.join("\u001f", values).getBytes(StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  static String ids(List<UUID> values) {
    if (values == null || values.isEmpty()) return "";
    return String.join(",", values.stream().map(UUID::toString).sorted().toList());
  }

  static String marks(int count) {
    return String.join(",", Collections.nCopies(count, "?"));
  }

  static LocalDate today() {
    return LocalDate.now(BUSINESS_ZONE);
  }

  String accountName(UUID accountId) {
    if (accountId == null) return "";
    var row =
        sql.fetchOne(
            "select coalesce(e.name,a.login,'') as name from identity.account a"
                + " left join organization.employee e on e.tenant_id=a.tenant_id and e.account_id=a.id"
                + " where a.id=?",
            accountId);
    return row == null ? "" : row.get("name", String.class);
  }

  String className(UUID classId) {
    if (classId == null) return null;
    var row = sql.fetchOne("select name from teaching.class where id=?", classId);
    return row == null ? null : row.get("name", String.class);
  }

  static List<UUID> distinct(List<UUID> values) {
    if (values == null) return List.of();
    var result = new java.util.ArrayList<UUID>();
    for (var value : values) if (value != null && !result.contains(value)) result.add(value);
    return result;
  }

  static Record requireRow(Record row, String message) {
    if (row == null) throw new AccessDeniedException(message);
    return row;
  }
}
