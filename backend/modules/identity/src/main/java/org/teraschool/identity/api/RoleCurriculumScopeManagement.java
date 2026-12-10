package org.teraschool.identity.api;

import java.util.List;
import java.util.UUID;

/** 教学项目（课程）范围的角色配置；独立端点便于与角色动作编辑共用同一版本保护。 */
public interface RoleCurriculumScopeManagement {
  record CurriculumScope(
      UUID schoolId,
      String readMode,
      List<UUID> readCurriculumIds,
      String maintainMode,
      List<UUID> maintainCurriculumIds) {
    public CurriculumScope {
      readCurriculumIds = readCurriculumIds == null ? List.of() : List.copyOf(readCurriculumIds);
      maintainCurriculumIds =
          maintainCurriculumIds == null ? List.of() : List.copyOf(maintainCurriculumIds);
    }
  }

  record CurriculumScopeChange(
      Long expectedRoleVersion, List<CurriculumScope> scopes, String impactToken) {
    public CurriculumScopeChange {
      scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }
  }

  record CurriculumScopePreview(
      String impactToken,
      long roleVersion,
      int affectedAccounts,
      List<CurriculumScope> before,
      List<CurriculumScope> after) {
    public CurriculumScopePreview {
      before = List.copyOf(before);
      after = List.copyOf(after);
    }
  }

  List<CurriculumScope> curriculumScopes(UUID roleId);

  CurriculumScopePreview previewCurriculumScopes(UUID roleId, CurriculumScopeChange change);

  List<CurriculumScope> replaceCurriculumScopes(UUID roleId, CurriculumScopeChange change);
}
