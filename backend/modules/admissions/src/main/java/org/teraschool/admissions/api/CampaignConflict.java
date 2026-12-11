package org.teraschool.admissions.api;

public class CampaignConflict extends RuntimeException {
  public CampaignConflict(String code) {
    super(code);
  }

  public String code() {
    return getMessage();
  }
}
