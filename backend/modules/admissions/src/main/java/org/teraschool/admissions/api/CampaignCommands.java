package org.teraschool.admissions.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

public interface CampaignCommands {
  record CampaignCreate(
      UUID requestId,
      UUID schoolId,
      String name,
      UUID channelId,
      LocalDate startDate,
      LocalDate endDate,
      BigDecimal budgetAmount,
      UUID ownerId,
      String note) {}

  /** 省略字段保留原值；整数与金额传空表示不改，备注传空字符串表示清空。 */
  record CampaignUpdate(
      UUID requestId,
      long expectedVersion,
      BigDecimal actualAmount,
      String status,
      Integer participantCount,
      String note,
      String name) {}

  Campaign create(CampaignCreate command);

  Campaign update(UUID id, CampaignUpdate command);
}
