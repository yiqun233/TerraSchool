package org.teraschool.organization.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 租户业务编号规则配置及原子出号契约。业务模块只申请编号，不自行维护编号规则或流水。 */
public interface BusinessNumbering {
  record RuleView(
      String kind,
      String label,
      String prefix,
      int yearDigits,
      int serialWidth,
      String counterScope,
      long version,
      String sourceScope,
      long sourceVersion,
      boolean inherited,
      boolean canManageTenantDefaults) {}

  record RuleChange(
      Long expectedVersion,
      Long expectedSourceVersion,
      String prefix,
      Integer yearDigits,
      Integer serialWidth,
      String counterScope) {
    public RuleChange(
        Long expectedVersion,
        String prefix,
        Integer yearDigits,
        Integer serialWidth,
        String counterScope) {
      this(expectedVersion, null, prefix, yearDigits, serialWidth, counterScope);
    }
  }

  record NumberExample(
      UUID schoolId,
      String schoolName,
      UUID campusId,
      String campusName,
      String number,
      String blockedReason) {}

  record RuleImpact(
      RuleView current,
      List<NumberExample> examples,
      int omittedExamples,
      String effectBoundary,
      boolean existingNumbersChanged) {}

  record RuleHistory(
      UUID id,
      String kind,
      long version,
      String action,
      String occurredAt,
      UUID restoredFrom,
      String prefix,
      int yearDigits,
      int serialWidth,
      String counterScope,
      boolean inherited) {}

  record LegacyNumberConflict(String number, List<String> sourceKinds) {}

  record LegacyConflictReport(
      List<LegacyNumberConflict> conflicts, long totalConflicts, long omittedConflicts) {}

  /** 返回租户默认规则，或指定学校的有效规则及来源。 */
  List<RuleView> rules(UUID schoolId);

  /** 计算下一号码样例，不消费流水。 */
  RuleImpact preview(UUID schoolId, String kind, RuleChange change);

  /** 写入租户默认或学校覆盖；版本变化时拒绝过期提交。 */
  RuleView update(UUID schoolId, String kind, RuleChange change);

  /** 学校规则改为继承租户默认，作为新版本记录。 */
  RuleView inherit(UUID schoolId, String kind, Long expectedVersion);

  List<RuleHistory> history(UUID schoolId, String kind);

  RuleView restore(UUID schoolId, String kind, UUID historyId, Long expectedVersion);

  /** 展示既有跨表重复号码及来源类型，供旧数据迁移预检；不返回跨校个人资料。 */
  LegacyConflictReport legacyConflicts();

  /** 必须在已设置租户上下文的业务事务中调用；编号登记与调用方业务写入同事务提交。 */
  String next(UUID sourceId, String kind, UUID schoolId, UUID campusId, LocalDate businessDate);
}
