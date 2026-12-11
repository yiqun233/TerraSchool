package org.teraschool.enrollment.api;

/** 优惠活动与优惠券的稳定错误码；不暴露数据库约束与内部异常。 */
public class PromotionConflict extends RuntimeException {
  private final String code;

  public PromotionConflict(String code) {
    super(code);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
