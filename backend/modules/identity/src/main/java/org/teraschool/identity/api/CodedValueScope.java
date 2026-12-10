package org.teraschool.identity.api;

import java.util.Set;

/** 按稳定代码限制的资源子范围；unrestricted 表示兼容未配置范围的旧账号。 */
public record CodedValueScope(boolean unrestricted, Set<String> itemCodes) {
  public CodedValueScope {
    itemCodes = Set.copyOf(itemCodes);
    if (unrestricted && !itemCodes.isEmpty()) throw new IllegalArgumentException("不受限范围不能同时携带代码列表");
  }

  public boolean allows(String itemCode) {
    return unrestricted || itemCodes.contains(itemCode);
  }

  public static CodedValueScope all() {
    return new CodedValueScope(true, Set.of());
  }
}
