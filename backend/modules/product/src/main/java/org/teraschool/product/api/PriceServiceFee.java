package org.teraschool.product.api;

/** 价格版本中单独列示的服务费项目。金额用十进制字符串。 */
public record PriceServiceFee(String name, String amount, String refundPolicy) {
  public PriceServiceFee(String name, String amount) {
    this(name, amount, null);
  }
}
