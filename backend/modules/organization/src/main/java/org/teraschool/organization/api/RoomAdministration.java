package org.teraschool.organization.api;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/**
 * 教室档案的组合检索、新增容量约束/降低容量预览与按所选教室的批量维护。
 *
 * <p>教室是实体资源，新增时必须有归属校区；历史无校区记录仍可读取、补归属和核对，不在读取时自动补值。容量为空表示 “未维护”，历史 0 保留为“旧零值”，两者都不由读取或批量操作静默改写。
 *
 * <p>批量只改明确提交的校区或容量字段，按租户+账号+请求号保持幂等。每个教室在独立事务和同一机构授权锁内重新
 * 复核权限、版本及容量影响；成功项持久化，原样重试返回历史成功结果并只续办未成功项。容量降低必须先预览，执行时
 * 用预览令牌核对同一教室版本和同一批未来超容课次；人员、课次或教室在预览后变化会拒绝，要求重新预览。
 */
public interface RoomAdministration {
  /**
   * 组合筛选。search 同时匹配名称或编码的字面子串；capacityStatus 取 MAINTAINED / UNMAINTAINED / LEGACY_ZERO。
   * campusMissing=true 用于核对旧记录未归属校区。
   */
  record RoomFilter(
      String search,
      UUID campusId,
      Boolean active,
      String capacityStatus,
      Boolean campusMissing,
      Integer minCapacity,
      Integer maxCapacity) {
    public static RoomFilter none() {
      return new RoomFilter(null, null, null, null, null, null, null);
    }
  }

  record RoomCapacityLesson(
      UUID lessonId,
      UUID classId,
      String className,
      LocalDate lessonDate,
      LocalTime startsAt,
      LocalTime endsAt,
      String status,
      long memberCount,
      long version) {}

  /**
   * 单间教室的容量影响。
   *
   * <p>detailsVisible=false 表示当前账号没有该学校的教务读取范围：affectedLessonCount 为 null，truncated 为 false，lessons
   * 为空；不返回准确总数、截断暗示或班级/课次定位。impactToken 仍可返回，由它绑定完整的服务端 影响摘要，供有教务权限的确认或执行时复核。
   *
   * <p>impactToken 在旧容量未维护（NULL→正整数）或既有正容量降低且存在未来超容课次时生成，绑定教室版本、原/ 目标容量及当前全部未来超容课次；没有影响时为 null。
   */
  record RoomCapacityImpact(
      UUID roomId,
      String roomName,
      UUID campusId,
      String campusName,
      long version,
      Integer currentCapacity,
      Integer targetCapacity,
      Long affectedLessonCount,
      boolean truncated,
      boolean detailsVisible,
      List<RoomCapacityLesson> lessons,
      String impactToken) {
    public RoomCapacityImpact {
      lessons = List.copyOf(lessons);
    }
  }

  record RoomCapacityPreviewRequest(
      UUID schoolId, List<UUID> roomIds, UUID campusId, Integer capacity) {
    public RoomCapacityPreviewRequest {
      roomIds = roomIds == null ? List.of() : List.copyOf(roomIds);
    }
  }

  record RoomCapacityPreview(List<RoomCapacityImpact> items) {
    public RoomCapacityPreview {
      items = List.copyOf(items);
    }
  }

  /** 批量目标：版本来自预览/读取；容量降低时必须有同一轮预览生成的令牌。 */
  record RoomBatchTarget(UUID roomId, Long expectedVersion, String impactToken) {}

  record RoomBatchRequest(
      UUID requestId, UUID schoolId, List<RoomBatchTarget> rooms, UUID campusId, Integer capacity) {
    public RoomBatchRequest {
      rooms = rooms == null ? List.of() : List.copyOf(rooms);
    }
  }

  record RoomBatchItem(
      UUID roomId, boolean ok, String code, Long version, Integer capacity, UUID campusId) {}

  record RoomBatchResult(
      int scopeCount, int succeeded, int failed, String scopeLabel, List<RoomBatchItem> items) {
    public RoomBatchResult {
      items = List.copyOf(items);
    }
  }

  List<ResourceManagement.ResourceOption> schools(String search);

  List<ResourceManagement.ResourceOption> campuses(UUID schoolId, String search);

  ResourceManagement.ResourcePage list(UUID schoolId, RoomFilter filter, int page, int size);

  /**
   * 教室生命周期预览：目标启停与有效期按完整事实提交。
   *
   * <p>effectiveMode 取 KEEP（不改有效期）、PERMANENT（两列都空）或 PERIOD（起止日都必填且首尾包含）。 detailsVisible=false
   * 表示当前账号没有该学校的教务读取范围：affectedLessonCount 为 null，lessons 为空， 不返回准确总数、截断暗示或班级/课次定位；impactToken
   * 仍绑定完整的服务端影响摘要。
   */
  record RoomLifecyclePreviewRequest(
      UUID schoolId,
      List<UUID> roomIds,
      Boolean active,
      String effectiveMode,
      LocalDate effectiveFrom,
      LocalDate effectiveTo) {
    public RoomLifecyclePreviewRequest {
      roomIds = roomIds == null ? List.of() : List.copyOf(roomIds);
    }
  }

  record RoomLifecycleImpact(
      UUID roomId,
      String roomName,
      UUID campusId,
      String campusName,
      long version,
      boolean active,
      LocalDate effectiveFrom,
      LocalDate effectiveTo,
      boolean targetActive,
      LocalDate targetEffectiveFrom,
      LocalDate targetEffectiveTo,
      Long affectedLessonCount,
      boolean truncated,
      boolean detailsVisible,
      List<RoomCapacityLesson> lessons,
      String impactToken) {
    public RoomLifecycleImpact {
      lessons = List.copyOf(lessons);
    }
  }

  record RoomLifecyclePreview(List<RoomLifecycleImpact> items) {
    public RoomLifecyclePreview {
      items = List.copyOf(items);
    }
  }

  /** 批量目标：版本来自预览/读取；目标事实变化且有受影响课次时必须有同一轮预览生成的令牌。 */
  record RoomLifecycleTarget(UUID roomId, Long expectedVersion, String impactToken) {}

  record RoomLifecycleRequest(
      UUID requestId,
      UUID schoolId,
      List<RoomLifecycleTarget> rooms,
      Boolean active,
      String effectiveMode,
      LocalDate effectiveFrom,
      LocalDate effectiveTo) {
    public RoomLifecycleRequest {
      rooms = rooms == null ? List.of() : List.copyOf(rooms);
    }
  }

  record RoomLifecycleItem(
      UUID roomId,
      boolean ok,
      String code,
      Long version,
      Boolean active,
      LocalDate effectiveFrom,
      LocalDate effectiveTo) {}

  record RoomLifecycleResult(
      int scopeCount, int succeeded, int failed, String scopeLabel, List<RoomLifecycleItem> items) {
    public RoomLifecycleResult {
      items = List.copyOf(items);
    }
  }

  RoomCapacityPreview preview(RoomCapacityPreviewRequest request);

  RoomBatchResult batch(RoomBatchRequest request);

  RoomLifecyclePreview previewLifecycle(RoomLifecyclePreviewRequest request);

  RoomLifecycleResult batchLifecycle(RoomLifecycleRequest request);
}
