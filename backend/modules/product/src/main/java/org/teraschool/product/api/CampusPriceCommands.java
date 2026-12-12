package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/** 校区差异价命令；只允许在草稿版本上维护，发布时冻结。 */
public interface CampusPriceCommands {
  List<CampusPrice> saveCampusPrices(UUID priceVersionId, SaveCampusPrices command);
}
