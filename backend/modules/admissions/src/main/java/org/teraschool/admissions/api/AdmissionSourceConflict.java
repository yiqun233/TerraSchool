package org.teraschool.admissions.api;

public final class AdmissionSourceConflict extends RuntimeException {
  private final String code;

  public AdmissionSourceConflict(String code) {
    super(code);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
