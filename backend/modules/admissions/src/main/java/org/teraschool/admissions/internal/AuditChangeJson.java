package org.teraschool.admissions.internal;

/**
 * 构造 audit.customer_event.change_detail：只记录真正发生变化的字段及其变前变后值。
 *
 * <p>查询侧按字段名与权限脱敏；这里只做结构拼装，不判断敏感字段。所有值统一转成字符串，null 记为 JSON null。
 */
final class AuditChangeJson {
  private final StringBuilder text = new StringBuilder("{");
  private boolean empty = true;

  static AuditChangeJson create() {
    return new AuditChangeJson();
  }

  /** 值相同时跳过，因此调用方可以无脑传入全部候选字段。 */
  AuditChangeJson field(String name, Object before, Object after) {
    var from = text(before);
    var to = text(after);
    if (java.util.Objects.equals(from, to)) return this;
    if (!empty) text.append(',');
    empty = false;
    text.append('"').append(escape(name)).append("\":{\"before\":");
    value(from);
    text.append(",\"after\":");
    value(to);
    text.append('}');
    return this;
  }

  /** 没有任何字段变化时返回 null，避免写入空对象。 */
  String json() {
    return empty ? null : text.append('}').toString();
  }

  private void value(String raw) {
    if (raw == null) text.append("null");
    else text.append('"').append(escape(raw)).append('"');
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  private static String escape(String raw) {
    var out = new StringBuilder(raw.length() + 8);
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> out.append(c);
      }
    }
    return out.toString();
  }
}
