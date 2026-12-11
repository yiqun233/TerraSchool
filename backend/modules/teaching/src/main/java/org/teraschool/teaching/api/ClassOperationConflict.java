package org.teraschool.teaching.api;

/** 班级合并与预进班操作的稳定错误码；不暴露数据库约束与内部异常。 */
public class ClassOperationConflict extends RuntimeException {
  private final String code;

  public ClassOperationConflict(String code) {
    super(code);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
