package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.RoomCapacityProjection;
import org.teraschool.organization.api.RoomCapacityProjection.FutureLesson;

/**
 * 教室新增容量约束/降低容量预览与确认令牌。
 *
 * <p>令牌不是授权凭据：执行时仍在机构锁内重新复核资源维护范围、教室版本和未来超容课次。它只保证“操作人看到的
 * 影响清单就是执行时的影响清单”，避免预览后新增课次、增加学员或改动教室造成静默超容。旧容量未维护时第一次 填写正整数也走同一判断；历史 0 与未维护保持区分。
 */
@Component
class RoomCapacityImpactSupport {
  private final List<RoomCapacityProjection> projections;

  RoomCapacityImpactSupport(List<RoomCapacityProjection> projections) {
    this.projections = projections;
  }

  record Impact(
      UUID roomId,
      long version,
      Integer currentCapacity,
      Integer targetCapacity,
      List<FutureLesson> lessons,
      long total,
      String token) {
    Impact {
      lessons = List.copyOf(lessons);
    }

    boolean truncated() {
      return total > lessons.size();
    }
  }

  /**
   * 同一业务判断：目标容量成为新的可执行上限时，才需要核对并确认影响。
   *
   * <p>覆盖两类新增约束：旧容量未维护（NULL→正整数）和既有正容量降低。历史 0 是明确的旧零值，不是未维护；从 0
   * 提高到正整数只会放宽限制，不按新增约束处理。清空或提高既有正容量同样沿既有语义直接保存。
   */
  static boolean requiresImpact(Integer currentCapacity, Integer targetCapacity) {
    if (targetCapacity == null || targetCapacity <= 0) return false;
    if (currentCapacity == null) return true;
    return currentCapacity > 0 && targetCapacity < currentCapacity;
  }

  Impact compute(
      UUID schoolId, UUID roomId, long version, Integer currentCapacity, Integer targetCapacity) {
    if (schoolId == null || roomId == null || !requiresImpact(currentCapacity, targetCapacity))
      return new Impact(roomId, version, currentCapacity, targetCapacity, List.of(), 0, null);
    RoomCapacityProjection.FutureLessons result;
    if (projections.isEmpty())
      result = new RoomCapacityProjection.FutureLessons(List.of(), 0, null);
    else result = projections.getFirst().futureOverCapacity(schoolId, roomId, targetCapacity);
    String token =
        result.items().isEmpty() && result.total() == 0
            ? null
            : token(roomId, version, currentCapacity, targetCapacity, result);
    return new Impact(
        roomId, version, currentCapacity, targetCapacity, result.items(), result.total(), token);
  }

  void requireToken(String provided, Impact impact) {
    if (impact.token() == null) return;
    if (provided == null || provided.isBlank())
      throw new OrganizationConflict("CAPACITY_IMPACT_REQUIRED");
    if (!impact.token().equals(provided)) throw new OrganizationConflict("CAPACITY_IMPACT_CHANGED");
  }

  /** 投影必须给出覆盖全部命中的摘要；只有空结果允许没有摘要。 */
  private static String fullDigest(RoomCapacityProjection.FutureLessons result) {
    if (result.digest() != null && !result.digest().isBlank()) return result.digest();
    if (result.total() == 0) return "";
    if (result.total() != result.items().size()) throw new IllegalStateException("容量影响投影缺少完整摘要");
    return result.items().stream()
        .sorted(java.util.Comparator.comparing(FutureLesson::lessonId))
        .map(lesson -> lesson.lessonId() + ":" + lesson.version() + ":" + lesson.memberCount())
        .collect(java.util.stream.Collectors.joining(","));
  }

  private static String token(
      UUID roomId,
      long version,
      Integer currentCapacity,
      Integer targetCapacity,
      RoomCapacityProjection.FutureLessons result) {
    StringBuilder canonical =
        new StringBuilder()
            .append("room=")
            .append(roomId)
            .append("\nversion=")
            .append(version)
            .append("\ncurrent=")
            .append(currentCapacity)
            .append("\ntarget=")
            .append(targetCapacity)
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
