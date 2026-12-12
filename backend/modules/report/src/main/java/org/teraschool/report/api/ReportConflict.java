package org.teraschool.report.api;

/** 报表稳定错误码；不暴露数据库约束与内部异常。 */
public class ReportConflict extends RuntimeException {
  private final String code;

  public ReportConflict(String code) {
    super(code);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
