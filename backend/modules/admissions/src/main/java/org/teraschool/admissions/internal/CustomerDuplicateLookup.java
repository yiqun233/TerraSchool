package org.teraschool.admissions.internal;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.DuplicateScope;

/**
 * 同校/他校匿名判重查询：只读取是否存在同号客户，select 中不出现他校客户、校区、归属人等任何字段。
 *
 * <p>所有查询都显式带 tenant_id 与 school_id，跨租户不可见；调用方负责先做权限与学校校验。
 */
@Service
class CustomerDuplicateLookup {
  private final DSLContext sql;

  CustomerDuplicateLookup(DSLContext sql) {
    this.sql = sql;
  }

  DuplicateScope scope(UUID tenantId, UUID schoolId, String normalizedPhone) {
    if (tenantId == null || schoolId == null || normalizedPhone == null) return DuplicateScope.NONE;
    var row =
        sql.fetchOne(
            "select exists(select 1 from admissions.customer where tenant_id=? and school_id=? and normalized_phone=?) as same_school,"
                + " exists(select 1 from admissions.customer where tenant_id=? and school_id<>? and normalized_phone=?) as other_school",
            tenantId,
            schoolId,
            normalizedPhone,
            tenantId,
            schoolId,
            normalizedPhone);
    if (row == null) return DuplicateScope.NONE;
    if (Boolean.TRUE.equals(row.get("same_school", Boolean.class)))
      return DuplicateScope.SAME_SCHOOL;
    if (Boolean.TRUE.equals(row.get("other_school", Boolean.class)))
      return DuplicateScope.OTHER_SCHOOL;
    return DuplicateScope.NONE;
  }

  /** 批量判重：键为规范化号码，值只含范围枚举，供导入预览一次性算出他校提示。 */
  Map<String, DuplicateScope> scopes(
      UUID tenantId, UUID schoolId, Collection<String> normalizedPhones) {
    if (tenantId == null || schoolId == null || normalizedPhones == null) return Map.of();
    var joined =
        normalizedPhones.stream()
            .filter(Objects::nonNull)
            .filter(phone -> !phone.isBlank())
            .distinct()
            .collect(Collectors.joining(","));
    if (joined.isEmpty()) return Map.of();
    var scopes = new HashMap<String, DuplicateScope>();
    sql.fetch(
            "select normalized_phone,bool_or(school_id=?) as same_school,bool_or(school_id<>?) as other_school"
                + " from admissions.customer where tenant_id=? and normalized_phone=any(string_to_array(?,','))"
                + " group by normalized_phone",
            schoolId,
            schoolId,
            tenantId,
            joined)
        .forEach(
            row -> {
              var phone = row.get("normalized_phone", String.class);
              var same = Boolean.TRUE.equals(row.get("same_school", Boolean.class));
              var other = Boolean.TRUE.equals(row.get("other_school", Boolean.class));
              scopes.put(
                  phone,
                  same
                      ? DuplicateScope.SAME_SCHOOL
                      : other ? DuplicateScope.OTHER_SCHOOL : DuplicateScope.NONE);
            });
    return scopes;
  }
}
