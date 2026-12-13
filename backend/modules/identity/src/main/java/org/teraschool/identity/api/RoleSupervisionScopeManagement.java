package org.teraschool.identity.api;

import java.util.List;
import java.util.UUID;

/**
 * 下属团队数据范围的角色配置：配置即收窄到「本人 + 直属主管链下属」，未配置保持原学校口径。
 *
 * <p>与教学项目范围一致走独立端点，便于与角色动作编辑共用同一版本保护与影响预览； READ/MAINTAIN 各自记录是否包含间接下属。
 */
public interface RoleSupervisionScopeManagement {
  record SupervisionScope(
      String resourceKind,
      UUID schoolId,
      boolean readIncludeIndirect,
      boolean maintainIncludeIndirect) {}

  record SupervisionScopeChange(
      Long expectedRoleVersion, List<SupervisionScope> scopes, String impactToken) {
    public SupervisionScopeChange {
      scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }
  }

  record SupervisionScopePreview(
      String impactToken,
      long roleVersion,
      int affectedAccounts,
      List<SupervisionScope> before,
      List<SupervisionScope> after) {
    public SupervisionScopePreview {
      before = List.copyOf(before);
      after = List.copyOf(after);
    }
  }

  List<SupervisionScope> supervisionScopes(UUID roleId);

  SupervisionScopePreview previewSupervisionScopes(UUID roleId, SupervisionScopeChange change);

  List<SupervisionScope> replaceSupervisionScopes(UUID roleId, SupervisionScopeChange change);
}
