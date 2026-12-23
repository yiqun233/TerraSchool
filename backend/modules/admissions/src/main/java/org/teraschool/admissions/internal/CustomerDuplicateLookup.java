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

  private final org.teraschool.identity.api.CurrentActor actors;

  CustomerDuplicateLookup(DSLContext sql, org.teraschool.identity.api.CurrentActor actors) {
    this.actors = actors;
    this.sql = sql;
  }

  DuplicateScope scope(UUID tenantId, UUID schoolId, String normalizedPhone) {
    if (tenantId == null || schoolId == null || normalizedPhone == null) return DuplicateScope.NONE;
    return scopes(tenantId, schoolId, java.util.List.of(normalizedPhone))
        .getOrDefault(normalizedPhone, DuplicateScope.NONE);
  }

  private String visibleSchools(UUID schoolId) {
    try {
      var allowed = actors.requireActionInTransaction("CUSTOMER_DUPLICATE_COLLABORATE").schools();
      if (allowed.contains(schoolId))
        return allowed.stream().map(UUID::toString).collect(Collectors.joining(","));
    } catch (org.springframework.security.access.AccessDeniedException denied) {
      // 未开通协同查重时仅查本校。
    }
    return schoolId.toString();
  }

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
                + " from admissions.customer where tenant_id=? and school_id=any(string_to_array(?,',')::uuid[]) and normalized_phone=any(string_to_array(?,','))"
                + " group by normalized_phone",
            schoolId,
            schoolId,
            tenantId,
            visibleSchools(schoolId),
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
