package org.teraschool.servicerecords.api;

/** 学员服务记录的业务冲突；code 供 HTTP 层翻译为稳定的 problem code。 */
public class ServiceRecordsConflict extends RuntimeException {
  private final String code;

  public ServiceRecordsConflict(String code) {
    super(code);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
