package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

public interface CampaignQueries {
  /** status 为空返回全部；只接受 PLANNED/ACTIVE/CLOSED。 */
  List<Campaign> list(UUID schoolId, String status);

  CampaignSummary summary(UUID campaignId);
}
