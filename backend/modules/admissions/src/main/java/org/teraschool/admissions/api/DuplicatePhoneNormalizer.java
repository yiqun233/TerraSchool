package org.teraschool.admissions.api;

import java.util.regex.Pattern;

/**
 * 客户联系电话规范化：判重只比较规范化后的号码，避免空格、横线、括号和 86 前缀造成漏判。
 *
 * <p>规则：中国大陆手机统一为 11 位（去掉 +86、0086 与分隔符）；座机保留区号与横线；
 * 其他国际号码保留加号与数字。无法识别的输入只做分隔符清理，由调用方的格式校验拒绝。
 */
public final class DuplicatePhoneNormalizer {
  private static final Pattern MOBILE = Pattern.compile("1[3-9]\\d{9}");

  private DuplicatePhoneNormalizer() {}

  /** 规范化号码；null 原样返回，空串返回空串。 */
  public static String normalize(String input) {
    if (input == null) return null;
    var trimmed = input.strip();
    if (trimmed.isEmpty()) return "";
    var hasPlus = trimmed.startsWith("+");
    var digits = trimmed.replaceAll("[^0-9]", "");
    if (digits.isEmpty()) return hasPlus ? "+" : "";
    var mainlandPrefix = false;
    if (digits.startsWith("0086")) {
      digits = digits.substring(4);
      mainlandPrefix = true;
    } else if (hasPlus && digits.startsWith("86") && digits.length() > 2) {
      digits = digits.substring(2);
      mainlandPrefix = true;
    } else if (!hasPlus
        && digits.startsWith("86")
        && digits.length() == 13
        && MOBILE.matcher(digits.substring(2)).matches()) {
      digits = digits.substring(2);
      mainlandPrefix = true;
    }
    if (hasPlus && !mainlandPrefix) return "+" + digits;
    if (MOBILE.matcher(digits).matches()) return digits;
    var landline = landline(trimmed, digits);
    if (landline != null) return landline;
    if (digits.startsWith("00") && digits.length() > 4) return "+" + digits.substring(2);
    return digits;
  }

  /** 是否为规范化后的中国大陆手机号。 */
  public static boolean isMobile(String input) {
    var normalized = normalize(input);
    return normalized != null && MOBILE.matcher(normalized).matches();
  }

  private static String landline(String original, String digits) {
    if (!digits.startsWith("0") || digits.length() < 10 || digits.length() > 12) return null;
    var separator = firstAreaSeparator(original);
    if (separator > 0) return digits.substring(0, separator) + "-" + digits.substring(separator);
    if (digits.length() == 11) return digits.substring(0, 3) + "-" + digits.substring(3);
    if (digits.length() == 12) return digits.substring(0, 4) + "-" + digits.substring(4);
    return digits;
  }

  /** 取区号后的第一个分隔符位置（以数字个数计），用于保留用户写明的区号切分。 */
  private static int firstAreaSeparator(String value) {
    int digits = 0;
    for (int index = 0; index < value.length(); index++) {
      char current = value.charAt(index);
      if (Character.isDigit(current)) {
        digits++;
        continue;
      }
      if (digits >= 3 && " -()".indexOf(current) >= 0) return digits;
    }
    return -1;
  }
}
