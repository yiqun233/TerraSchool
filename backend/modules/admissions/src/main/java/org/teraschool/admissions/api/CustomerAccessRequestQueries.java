package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

public interface CustomerAccessRequestQueries {
  default CustomerAccessRequest.CustomerAccessRequestPage transferRequests(
      UUID schoolId, int page, int size) {
    return transferRequests(schoolId, null, page, size);
  }

  /** status 为空表示全部；按创建时间倒序。 */
  CustomerAccessRequest.CustomerAccessRequestPage transferRequests(
      UUID schoolId, String status, int page, int size);

  default CustomerAccessRequest.CustomerAccessRequestPage shareRequests(
      UUID schoolId, int page, int size) {
    return shareRequests(schoolId, null, page, size);
  }

  CustomerAccessRequest.CustomerAccessRequestPage shareRequests(
      UUID schoolId, String status, int page, int size);

  /** 某客户当前生效的共享关系。 */
  List<CustomerAccessRequest.ShareGrant> shares(UUID customerId);
}
