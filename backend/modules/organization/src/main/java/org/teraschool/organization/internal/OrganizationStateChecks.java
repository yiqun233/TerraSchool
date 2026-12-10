package org.teraschool.organization.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.teraschool.organization.api.OrganizationStateCheck;

/**
 * 聚合各业务模块贡献的停用阻断。
 *
 * <p>业务模块只实现 organization.api 的公开接口，organization 不反向依赖 funds/approval/teaching；
 * 停用提交的调用方必须已经取得机构写锁并在同一事务中执行，只读预览不持写锁、也不作为最终判断。 排序固定，便于页面稳定展示和逐项定位。
 */
@Service
public class OrganizationStateChecks {
  private final List<OrganizationStateCheck> checks;

  public OrganizationStateChecks(List<OrganizationStateCheck> checks) {
    this.checks = checks == null ? List.of() : List.copyOf(checks);
  }

  public List<OrganizationStateCheck.Blocker> blockers(UUID schoolId, UUID campusId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var result = new ArrayList<OrganizationStateCheck.Blocker>();
    for (var check : checks)
      result.addAll(check.blockers(new OrganizationStateCheck.Scope(schoolId, campusId)));
    result.sort(
        Comparator.comparing(
                OrganizationStateCheck.Blocker::category,
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(
                OrganizationStateCheck.Blocker::reference,
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(
                OrganizationStateCheck.Blocker::resourceId,
                Comparator.nullsLast(Comparator.naturalOrder())));
    return List.copyOf(result);
  }

  /** 测试和排障用：当前装配的贡献来源。 */
  public List<String> sources() {
    return checks.stream().map(OrganizationStateCheck::source).sorted().toList();
  }
}
