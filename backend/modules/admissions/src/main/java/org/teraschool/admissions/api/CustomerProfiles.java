package org.teraschool.admissions.api;

import java.util.UUID;

public interface CustomerProfiles {
  CustomerProfileView profile(UUID customerId, UUID schoolId);

  CustomerProfileView updateProfile(UUID customerId, UpdateCustomerProfile command);
}
