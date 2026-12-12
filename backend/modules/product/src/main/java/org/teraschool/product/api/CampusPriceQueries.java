package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/** 校区差异价查询。 */
public interface CampusPriceQueries {
  List<CampusPrice> campusPrices(UUID priceVersionId);

  /** 本校可维护的校区列表：差异价按校区覆盖，需要先列出校区。 */
  List<CampusOption> campuses(UUID schoolId);

  record CampusOption(UUID id, String name, boolean active) {}
}
