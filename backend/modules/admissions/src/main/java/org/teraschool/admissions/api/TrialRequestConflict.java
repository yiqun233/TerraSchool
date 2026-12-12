package org.teraschool.admissions.api;

/** 试听申请稳定错误码。 */
public class TrialRequestConflict extends RuntimeException {
  private final String code;

  public TrialRequestConflict(String code) {
    super(code);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
