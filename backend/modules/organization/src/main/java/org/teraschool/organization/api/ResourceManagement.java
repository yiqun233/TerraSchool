package org.teraschool.organization.api;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.teraschool.organization.api.TeacherQualificationProjection.FutureLesson;

/** 员工、教师和教室分别授权；教师可独立存在，也可显式关联员工。 */
public interface ResourceManagement {
  enum Kind {
    EMPLOYEE,
    TEACHER,
    ROOM
  }

  /**
   * 资源视图。
   *
   * <p>教室的 {@code capacityStatus} 区分已维护、未维护和历史零值，{@code campusStatus} 区分已归属和旧记录未归属；
   * 两者只描述当前数据，不会在读取时改写历史。其余类型的这两个字段和 legacy 字段为 null。 legacy 字段只承接旧库原值，供试用前核对，不参与当前业务判断。
   *
   * <p>教室的 {@code effectiveFrom}/{@code effectiveTo} 为当前有效期，首尾日都包含；两者都为空表示长期有效， {@code
   * effectiveStatus} 因此只区分 PERMANENT/PERIOD，不读取系统时钟推断历史。启停仍由 {@code active} 单独表达，
   * 与有效期正交；面向用户的期间写入与影响预览走组织生命周期入口，通用资料更新只保留其他字段。
   *
   * <p>{@code type} 按 kind 解释：员工为 OFFICIAL/TRIAL/TEMP，教师为
   * FULL_TIME/SPECIAL_TIME/PART_TIME/INTERNSHIP/NO_FULL_TIME，教室为空。
   */
  record ResourceView(
      UUID id,
      UUID schoolId,
      String schoolName,
      Kind kind,
      String name,
      UUID campusId,
      String campusName,
      UUID departmentId,
      UUID employeeId,
      Integer capacity,
      String capacityStatus,
      String campusStatus,
      boolean active,
      long version,
      String code,
      String jobNumber,
      String type,
      String accountLogin,
      UUID teacherId,
      String employeeName,
      String legacyCode,
      Integer legacyNormalCapacity,
      Integer legacyMaxCapacity,
      String legacyCampusCode,
      String legacyCapacityMode,
      LocalDate effectiveFrom,
      LocalDate effectiveTo,
      String effectiveStatus,
      LocalDate hireDate,
      LocalDate terminationDate) {}

  record ResourcePage(List<ResourceView> items, int page, int size, long total) {}

  /**
   * 员工列表的组合筛选。
   *
   * <p>{@code search}
   * 只按名称、员工编码或工号做字面子串匹配；三个字段任一命中即可。学校、校区、部门、类型和开户状态都只在当前账号可读的学校范围内解释；传入了不可读范围时统一拒绝，
   * 不返回“没有记录”来掩盖越权探测。{@code active} 和 {@code accountLinked} 为空分别表示不限制员工启停和账号关联状态。
   */
  record EmployeeFilter(
      String search,
      UUID schoolId,
      UUID campusId,
      UUID departmentId,
      String type,
      Boolean active,
      Boolean accountLinked) {}

  /** 教师目录按可读学校范围收窄后再应用搜索、教师类型和启停筛选。 */
  record TeacherFilter(String search, UUID schoolId, String type, Boolean active) {}

  record ResourceCapabilities(Set<UUID> readableSchoolIds, Set<UUID> editableSchoolIds) {}

  record ResourceOption(UUID id, String name) {}

  record TeacherLifecyclePreviewRequest(Long expectedVersion, Boolean targetActive) {}

  record TeacherLifecyclePreview(
      UUID teacherId,
      UUID schoolId,
      long version,
      boolean currentActive,
      boolean targetActive,
      boolean hasAffectedLessons,
      Long affectedLessonCount,
      boolean detailsVisible,
      boolean truncated,
      List<FutureLesson> lessons) {
    public TeacherLifecyclePreview {
      lessons = List.copyOf(lessons);
    }
  }

  record CreateResource(
      UUID requestId,
      UUID schoolId,
      String name,
      UUID campusId,
      UUID departmentId,
      UUID employeeId,
      Integer capacity,
      String code,
      String jobNumber,
      String type,
      LocalDate hireDate) {
    public CreateResource(
        UUID requestId,
        UUID schoolId,
        String name,
        UUID campusId,
        UUID departmentId,
        UUID employeeId,
        Integer capacity,
        String code,
        String jobNumber,
        String type) {
      this(
          requestId,
          schoolId,
          name,
          campusId,
          departmentId,
          employeeId,
          capacity,
          code,
          jobNumber,
          type,
          null);
    }
  }

  record UpdateResource(
      Long expectedVersion,
      String name,
      UUID campusId,
      UUID departmentId,
      UUID employeeId,
      Integer capacity,
      Boolean active,
      String code,
      String jobNumber,
      String type,
      String capacityImpactToken,
      String lifecycleImpactToken,
      LocalDate hireDate,
      LocalDate terminationDate) {
    /** 兼容当前公开调用方；任职日期只允许由员工状态变更提交。 */
    public UpdateResource(
        Long expectedVersion,
        String name,
        UUID campusId,
        UUID departmentId,
        UUID employeeId,
        Integer capacity,
        Boolean active,
        String code,
        String jobNumber,
        String type,
        String capacityImpactToken,
        String lifecycleImpactToken) {
      this(
          expectedVersion,
          name,
          campusId,
          departmentId,
          employeeId,
          capacity,
          active,
          code,
          jobNumber,
          type,
          capacityImpactToken,
          lifecycleImpactToken,
          null,
          null);
    }

    /**
     * 兼容旧调用：只带容量预览令牌。
     *
     * <p>教室 active 变更若影响未来课次，服务端会要求 lifecycleImpactToken；普通资料修改和没有影响时仍可直接保存。
     */
    public UpdateResource(
        Long expectedVersion,
        String name,
        UUID campusId,
        UUID departmentId,
        UUID employeeId,
        Integer capacity,
        Boolean active,
        String code,
        String jobNumber,
        String type,
        String capacityImpactToken) {
      this(
          expectedVersion,
          name,
          campusId,
          departmentId,
          employeeId,
          capacity,
          active,
          code,
          jobNumber,
          type,
          capacityImpactToken,
          null,
          null,
          null);
    }

    /** 兼容旧调用：非教室资源没有容量或生命周期预览令牌。 */
    public UpdateResource(
        Long expectedVersion,
        String name,
        UUID campusId,
        UUID departmentId,
        UUID employeeId,
        Integer capacity,
        Boolean active,
        String code,
        String jobNumber,
        String type) {
      this(
          expectedVersion,
          name,
          campusId,
          departmentId,
          employeeId,
          capacity,
          active,
          code,
          jobNumber,
          type,
          null,
          null,
          null,
          null);
    }
  }

  /**
   * 当前账号对某类资源的学校能力范围。
   *
   * <p>EMPLOYEE 只要求读取权限：{@code readableSchoolIds} 为当前可读学校，{@code editableSchoolIds} 为其中仍启用的
   * 可维护学校；仅有 EMPLOYEE_READ 时后者为空，不能据此执行批量或单项写入。完全没有读取权限时拒绝请求。 TEACHER、ROOM 保持各自的原有权限语义。
   */
  ResourceCapabilities capabilities(Kind kind);

  ResourcePage list(Kind kind, UUID schoolId, int page, int size);

  /**
   * 员工列表：先按当前账号的可读学校收窄，再应用组合筛选、计数和分页。
   *
   * <p>这是员工目录的专用入口；教师、教室仍走 {@link #list}，避免把员工字段和筛选口径带到其他资源。
   */
  ResourcePage listEmployees(EmployeeFilter filter, int page, int size);

  /** 教师目录筛选；授权先于筛选、计数和分页。 */
  ResourcePage listTeachers(TeacherFilter filter, int page, int size);

  List<ResourceOption> options(Kind kind, String type, UUID schoolId, String search);

  ResourceView create(Kind kind, CreateResource input);

  ResourceView update(Kind kind, UUID id, UpdateResource input);

  /**
   * 员工停用前的离职阻断预览。
   *
   * <p>只允许持有 {@code EMPLOYEE_MAINTAIN} 且目标学校在可维护范围内的账号读取；没有关联账号时不会查询
   * Admissions。返回的分类、数量和方向仅供页面提示，真正停用仍由 {@link #update} 在机构写锁内重新检查。
   */
  EmployeeOffboardingPreview previewOffboarding(UUID employeeId);

  /** 停用教师前预览仍分配给该教师的未来课次；写入时仍须在教师行锁内重新检查。 */
  TeacherLifecyclePreview previewTeacherLifecycle(
      UUID teacherId, TeacherLifecyclePreviewRequest input);
}
