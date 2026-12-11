package org.teraschool.admissions.api;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 试听写命令指纹：逐字段带长度前缀后做 SHA-256，避免相邻字段拼接产生歧义。
 *
 * <p>落库为 64 位小写十六进制串；同一请求号重放时指纹不同即报 IDEMPOTENCY_MISMATCH。 跨模块的转报名编排（applications/server 的
 * TrialConversionService）与 admissions 内部服务共用同一算法。
 */
public final class TrialFingerprints {
  private TrialFingerprints() {}

  public static String of(Object... values) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var value : values) {
        var bytes =
            value == null ? new byte[0] : String.valueOf(value).getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("缺少 SHA-256 实现", error);
    }
  }
}
