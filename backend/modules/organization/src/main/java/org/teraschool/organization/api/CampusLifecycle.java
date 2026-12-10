package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/**
 * 校区启停：单校区动作与按当前筛选/所选行批量动作。
 *
 * <p>批量请求把“范围”与“数量”一起提交：SELECTED 用 campusIds，FILTERED 用
 * schoolId/search/currentActive/campusGroupId/ungrouped 由服务端按名称或编码（均不区分大小写的字面子串）
 * 以及可选的同校分组重新解析；FILTERED 必须携带确认框里显示的行作为 campusIds，服务端会同时核对成员集合与数量，
 * 只要集合不同（即使数量相同）就整批拒绝，避免按旧范围操作错校区。expectedCount 是操作人在确认框中看到的数量；
 * 解析结果不一致时整批拒绝。每个条目独立复查权限、版本和阻断，逐项返回结果，可原样重试。
 *
 * <p>分组筛选只对 FILTERED 生效：campusGroupId 表示指定同校分组，ungrouped=true 表示未分组；两者不能同时出现。 未填写分组条件时沿用 V125
 * 的原有指纹算法，旧请求重放不会因新增字段被误判为换参。
 */
public interface CampusLifecycle {
  record UpdateCampusStatus(Long expectedVersion, Boolean active) {}

  record BatchRequest(
      UUID requestId,
      String mode,
      List<UUID> campusIds,
      UUID schoolId,
      String search,
      Boolean currentActive,
      Boolean targetActive,
      Long expectedCount,
      UUID campusGroupId,
      Boolean ungrouped) {
    /** 兼容 V125 旧调用：没有分组条件时与旧请求形状一致。 */
    public BatchRequest(
        UUID requestId,
        String mode,
        List<UUID> campusIds,
        UUID schoolId,
        String search,
        Boolean currentActive,
        Boolean targetActive,
        Long expectedCount) {
      this(
          requestId,
          mode,
          campusIds,
          schoolId,
          search,
          currentActive,
          targetActive,
          expectedCount,
          null,
          null);
    }
  }

  record CampusItem(
      UUID campusId,
      boolean ok,
      String code,
      Long version,
      boolean active,
      List<OrganizationStateCheck.Blocker> blockers) {
    public CampusItem {
      blockers = List.copyOf(blockers);
    }
  }

  record BatchResult(
      int scopeCount, int succeeded, int failed, String scopeLabel, List<CampusItem> items) {
    public BatchResult {
      items = List.copyOf(items);
    }
  }

  record CampusBlockers(List<OrganizationStateCheck.Blocker> items) {
    public CampusBlockers {
      items = List.copyOf(items);
    }
  }

  CampusBlockers campusBlockers(UUID id);

  OrganizationUnit updateCampusStatus(UUID id, UpdateCampusStatus input);

  BatchResult batchStatus(BatchRequest input);
}
