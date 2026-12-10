package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.admissions.api.CustomerProfileView;
import org.teraschool.admissions.api.CustomerProfiles;
import org.teraschool.admissions.api.UpdateCustomerProfile;

/** 客户类型与签约/在读状态维护；PUT 携带 expectedVersion 做乐观锁。 */
@RestController
@RequestMapping(value = "/api/admissions/customers", produces = "application/json")
class CustomerProfileHttp {
  private final CustomerProfiles profiles;

  CustomerProfileHttp(CustomerProfiles profiles) {
    this.profiles = profiles;
  }

  @GetMapping("/{id}/profile")
  ResponseEntity<CustomerProfileView> profile(@PathVariable UUID id, @RequestParam UUID schoolId) {
    return noStore(profiles.profile(id, schoolId));
  }

  @PutMapping(value = "/{id}/profile", consumes = "application/json")
  ResponseEntity<CustomerProfileView> updateProfile(
      @PathVariable UUID id, @RequestBody UpdateCustomerProfile command) {
    return noStore(profiles.updateProfile(id, command));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
