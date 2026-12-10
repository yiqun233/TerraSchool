package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.admissions.api.CustomerStatistics;

/** 客户资源与转化统计：只读汇总，权限与数据范围由统计服务按客户查看口径校验。 */
@RestController
@RequestMapping(value = "/api/admissions/customers/statistics", produces = "application/json")
class CustomerStatisticsHttp {
  private final CustomerStatistics.Queries queries;

  CustomerStatisticsHttp(CustomerStatistics.Queries queries) {
    this.queries = queries;
  }

  @GetMapping
  ResponseEntity<CustomerStatistics> statistics(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "CHANNEL") String groupBy) {
    return noStore(queries.statistics(schoolId, from, to, groupBy));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
