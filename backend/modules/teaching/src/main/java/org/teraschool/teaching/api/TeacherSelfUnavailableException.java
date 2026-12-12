package org.teraschool.teaching.api;

/**
 * 教师本人自助入口不可用：账号未关联教师档案，或试图操作其他教师的休假。
 *
 * <p>用 403 返回并携带中文说明，避免与教务维护权限不足混在一起；前端据此提示改由教务代录。
 */
public class TeacherSelfUnavailableException extends RuntimeException {
  private final String code;

  public TeacherSelfUnavailableException(String code, String message) {
    super(message);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
