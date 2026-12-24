package org.teraschool.identity.api;

import java.util.UUID;

/** 仅在一次表单认证调用期间保留已解析的机构与账号。 */
public final class LoginScope {
  public static boolean invalidName(String value) {
    return value
        .codePoints()
        .anyMatch(
            c ->
                Character.isSpaceChar(c)
                    || Character.isWhitespace(c)
                    || Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT);
  }

  private static final ThreadLocal<LoginScope> CURRENT = new ThreadLocal<>();
  private final String code;
  private UUID account;
  private long version;

  private LoginScope(String code) {
    this.code = code;
  }

  public static void begin(String code) {
    CURRENT.set(new LoginScope(code));
  }

  public static void end() {
    CURRENT.remove();
  }

  public static LoginScope current() {
    return CURRENT.get();
  }

  public String code() {
    return code;
  }

  public UUID account() {
    return account;
  }

  public long version() {
    return version;
  }

  public void resolved(UUID account, long version) {
    this.account = account;
    this.version = version;
  }
}
