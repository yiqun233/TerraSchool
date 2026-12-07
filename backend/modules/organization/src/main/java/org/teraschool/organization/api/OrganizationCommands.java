package org.teraschool.organization.api;

import java.util.UUID;

public interface OrganizationCommands extends AreaGroups.Commands {
  OrganizationUnit createChild(CreateOrganizationUnit command);

  OrganizationUnit rename(UUID id, RenameOrganizationUnit command);

  java.util.List<CampusDistance> saveCampusDistances(UUID campusId, SaveCampusDistances command);

  /** 保存一对校区之间的通勤分钟数；分钟 0 删除该条。 */
  CampusDistance saveCampusDistance(SaveCampusDistance command);

}
