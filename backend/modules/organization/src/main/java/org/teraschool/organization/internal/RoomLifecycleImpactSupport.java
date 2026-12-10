package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.RoomCapacityProjection.FutureLesson;
import org.teraschool.organization.api.RoomCapacityProjection.FutureLessons;
import org.teraschool.organization.api.RoomLifecycleProjection;

/**
 * 教室启停/有效期预览与确认令牌。
 *
 * <p>令牌不是授权凭据：执行时仍在机构锁内重新复核资源维护范围、教室版本、目标启停/有效期和全部未来 DRAFT/PUBLISHED
 * 课次。目标停用或目标有效期外会命中未来课次；目标仅放宽限制时没有影响。旧令牌在任一目标事实或 命中课次变化后拒绝，要求重新预览。
 */
@Component
class RoomLifecycleImpactSupport {
  private final List<RoomLifecycleProjection> projections;

  RoomLifecycleImpactSupport(List<RoomLifecycleProjection> projections) {
    this.projections = projections;
  }

  record Impact(
      UUID schoolId,
      UUID roomId,
      long version,
      boolean currentActive,
      LocalDate currentEffectiveFrom,
      LocalDate currentEffectiveTo,
      boolean targetActive,
      LocalDate targetEffectiveFrom,
      LocalDate targetEffectiveTo,
      List<FutureLesson> lessons,
      long total,
      String token) {
    Impact {
      lessons = List.copyOf(lessons);
    }

    boolean truncated() {
      return total > lessons.size();
    }

    boolean changed() {
      return currentActive != targetActive
          || !Objects.equals(currentEffectiveFrom, targetEffectiveFrom)
          || !Objects.equals(currentEffectiveTo, targetEffectiveTo);
    }
  }

  Impact compute(
      UUID schoolId,
      UUID roomId,
      long version,
      boolean currentActive,
      LocalDate currentEffectiveFrom,
      LocalDate currentEffectiveTo,
      boolean targetActive,
      LocalDate targetEffectiveFrom,
      LocalDate targetEffectiveTo) {
    boolean changed =
        currentActive != targetActive
            || !Objects.equals(currentEffectiveFrom, targetEffectiveFrom)
            || !Objects.equals(currentEffectiveTo, targetEffectiveTo);
    if (schoolId == null || roomId == null || !changed)
      return new Impact(
          schoolId,
          roomId,
          version,
          currentActive,
          currentEffectiveFrom,
          currentEffectiveTo,
          targetActive,
          targetEffectiveFrom,
          targetEffectiveTo,
          List.of(),
          0,
          null);
    FutureLessons result;
    if (projections.isEmpty()) result = new FutureLessons(List.of(), 0, null);
    else
      result =
          projections
              .getFirst()
              .futureAffected(
                  schoolId, roomId, targetActive, targetEffectiveFrom, targetEffectiveTo);
    String token =
        result.total() == 0
            ? null
            : token(
                schoolId,
                roomId,
                version,
                currentActive,
                currentEffectiveFrom,
                currentEffectiveTo,
                targetActive,
                targetEffectiveFrom,
                targetEffectiveTo,
                result);
    return new Impact(
        schoolId,
        roomId,
        version,
        currentActive,
        currentEffectiveFrom,
        currentEffectiveTo,
        targetActive,
        targetEffectiveFrom,
        targetEffectiveTo,
        result.items(),
        result.total(),
        token);
  }

  void requireToken(String provided, Impact impact) {
    if (impact.token() == null) {
      // 预览后影响课次被移走/取消时旧令牌也不再生效，必须重新预览确认当前没有影响。
      if (provided != null && !provided.isBlank())
        throw new OrganizationConflict("LIFECYCLE_IMPACT_CHANGED");
      return;
    }
    if (provided == null || provided.isBlank())
      throw new OrganizationConflict("LIFECYCLE_IMPACT_REQUIRED");
    if (!impact.token().equals(provided))
      throw new OrganizationConflict("LIFECYCLE_IMPACT_CHANGED");
  }

  private static String fullDigest(FutureLessons result) {
    if (result.digest() != null && !result.digest().isBlank()) return result.digest();
    if (result.total() == 0) return "";
    if (result.total() != result.items().size())
      throw new IllegalStateException("教室生命周期影响投影缺少完整摘要");
    return result.items().stream()
        .sorted(java.util.Comparator.comparing(FutureLesson::lessonId))
        .map(lesson -> lesson.lessonId() + ":" + lesson.version() + ":" + lesson.memberCount())
        .collect(java.util.stream.Collectors.joining(","));
  }

  private static String token(
      UUID schoolId,
      UUID roomId,
      long version,
      boolean currentActive,
      LocalDate currentEffectiveFrom,
      LocalDate currentEffectiveTo,
      boolean targetActive,
      LocalDate targetEffectiveFrom,
      LocalDate targetEffectiveTo,
      FutureLessons result) {
    StringBuilder canonical =
        new StringBuilder()
            .append("school=")
            .append(schoolId)
            .append("\nroom=")
            .append(roomId)
            .append("\nversion=")
            .append(version)
            .append("\ncurrentActive=")
            .append(currentActive)
            .append("\ncurrentFrom=")
            .append(Objects.toString(currentEffectiveFrom, ""))
            .append("\ncurrentTo=")
            .append(Objects.toString(currentEffectiveTo, ""))
            .append("\ntargetActive=")
            .append(targetActive)
            .append("\ntargetFrom=")
            .append(Objects.toString(targetEffectiveFrom, ""))
            .append("\ntargetTo=")
            .append(Objects.toString(targetEffectiveTo, ""))
            .append("\ntotal=")
            .append(result.total())
            .append("\ndigest=")
            .append(fullDigest(result));
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of()
          .formatHex(digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }
}
