package org.teraschool.identity.api;

import java.util.List;
import java.util.UUID;

/**
 * 导出列与可用数据配置：按「导出类型 × 角色」保存可用列。
 *
 * <p>未配置的角色按全列处理；账号命中多个已配置角色时取允许列的并集；导出时按该上限裁剪所选列， 裁剪结果非空以保证导出仍然可用。发生裁剪时写 {@code
 * audit.setting_event}（EXPORT_COLUMNS_TRIMMED）。
 */
public interface ExportColumns {
  record ColumnRule(
      String exportType, UUID roleId, String roleName, List<String> columns, long version) {
    public ColumnRule {
      columns = List.copyOf(columns);
    }
  }

  /** applied 为实际参与裁剪的角色配置，removed 为被裁掉的列。 */
  record Applied(List<String> columns, List<String> removed, List<ColumnRule> applied) {
    public Applied {
      columns = List.copyOf(columns);
      removed = List.copyOf(removed);
      applied = applied == null ? List.of() : List.copyOf(applied);
    }
  }

  record View(
      UUID schoolId, List<ColumnRule> rules, List<AuthorizationManagement.RoleOption> roles) {
    public View {
      rules = rules == null ? List.of() : List.copyOf(rules);
      roles = roles == null ? List.of() : List.copyOf(roles);
    }
  }

  record SaveRule(
      UUID schoolId,
      String exportType,
      UUID roleId,
      UUID requestId,
      Long expectedVersion,
      List<String> columns) {}

  /**
   * 按账号在该校的角色裁剪导出列。
   *
   * <p>{@code exportTaskId} 非空且发生裁剪时写审计，保证每次实际被裁剪的导出都有记录。
   */
  Applied apply(
      UUID tenantId,
      UUID accountId,
      UUID schoolId,
      String exportType,
      List<String> requested,
      UUID exportTaskId);

  View view(UUID schoolId);

  View save(SaveRule input);

  /** 重置某导出类型下某角色的配置，回到该角色全列可用。 */
  View delete(UUID schoolId, String exportType, UUID roleId);
}
