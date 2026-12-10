package org.teraschool.server;

import java.util.*;

/** 现有持久导出类型的稳定字段键、CSV 表头、类型与敏感字段映射。 */
final class ExportColumnCatalog {
  enum Kind {
    TEXT,
    NUMBER,
    DATE,
    TIME,
    DATE_TIME
  }

  record Column(String key, String label, Kind kind, String sensitiveField) {}

  private static final Map<String, List<Column>> COLUMNS =
      Map.of(
          "STUDENT",
          List.of(
              new Column("studentNo", "学员号", Kind.TEXT, null),
              new Column("name", "姓名", Kind.TEXT, null),
              new Column("sex", "性别", Kind.TEXT, null),
              new Column("birthday", "出生日期", Kind.DATE, "STUDENT_BIRTHDAY"),
              new Column("certCode", "证件号", Kind.TEXT, "STUDENT_CERT"),
              new Column("phone", "电话", Kind.TEXT, "STUDENT_PHONE"),
              new Column("email", "邮箱", Kind.TEXT, "STUDENT_EMAIL")),
          "ENROLLMENT",
          List.of(
              new Column("enrollmentNo", "报名号", Kind.TEXT, null),
              new Column("studentNo", "学员号", Kind.TEXT, null),
              new Column("studentName", "学员姓名", Kind.TEXT, null),
              new Column("product", "产品", Kind.TEXT, null),
              new Column("curriculum", "课程", Kind.TEXT, null),
              new Column("price", "价格", Kind.NUMBER, null),
              new Column("hours", "课时", Kind.NUMBER, null),
              new Column("netAmount", "净应收", Kind.NUMBER, null),
              new Column("status", "状态", Kind.TEXT, null),
              new Column("createdAt", "报名时间", Kind.DATE_TIME, null)),
          "RECEIPTS",
          List.of(
              new Column("studentNo", "学员号", Kind.TEXT, null),
              new Column("studentName", "学员姓名", Kind.TEXT, null),
              new Column("amount", "金额", Kind.NUMBER, null),
              new Column("method", "方式", Kind.TEXT, null),
              new Column("occurredOn", "收款日期", Kind.DATE, null),
              new Column("status", "状态", Kind.TEXT, null)),
          "LESSONS",
          List.of(
              new Column("className", "班级", Kind.TEXT, null),
              new Column("date", "日期", Kind.DATE, null),
              new Column("start", "开始", Kind.TIME, null),
              new Column("end", "结束", Kind.TIME, null),
              new Column("teacher", "教师", Kind.TEXT, null),
              new Column("room", "教室", Kind.TEXT, null),
              new Column("hours", "课时", Kind.NUMBER, null),
              new Column("status", "状态", Kind.TEXT, null)));

  private ExportColumnCatalog() {}

  static List<Column> columns(String exportType) {
    var columns = COLUMNS.get(exportType);
    if (columns == null) throw new IllegalArgumentException("不支持的导出类型");
    return columns;
  }

  static Column require(String exportType, String key) {
    return columns(exportType).stream()
        .filter(column -> column.key().equals(key))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("导出列无效"));
  }

  static String viewKey(String exportType) {
    columns(exportType);
    return "export." + exportType;
  }

  static String project(String exportType, String csv, List<String> selectedKeys) {
    var rows = ExportWorkbook.parseRows(csv);
    if (rows.isEmpty()) return "";
    var headers = rows.getFirst();
    var selected = selectedKeys.stream().map(key -> require(exportType, key)).toList();
    var indexes =
        selected.stream()
            .map(
                column -> {
                  var index = headers.indexOf(column.label());
                  if (index < 0) throw new IllegalStateException("导出数据缺少字段：" + column.label());
                  return index;
                })
            .toList();
    var result = new StringBuilder();
    for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
      var row = rows.get(rowIndex);
      for (int columnIndex = 0; columnIndex < indexes.size(); columnIndex++) {
        if (columnIndex > 0) result.append(',');
        var index = indexes.get(columnIndex);
        result.append(csvCell(index < row.size() ? row.get(index) : ""));
      }
      result.append('\n');
    }
    return result.toString();
  }

  static List<Kind> selectedKinds(String exportType, List<String> selectedKeys) {
    return selectedKeys.stream().map(key -> require(exportType, key).kind()).toList();
  }

  static Set<String> sensitiveFields(String exportType, List<String> selectedKeys) {
    var result = new LinkedHashSet<String>();
    for (var key : selectedKeys) {
      var field = require(exportType, key).sensitiveField();
      if (field != null) result.add(field);
    }
    return Set.copyOf(result);
  }

  static String csvCell(String value) {
    if (value.indexOf(',') >= 0
        || value.indexOf('"') >= 0
        || value.indexOf('\r') >= 0
        || value.indexOf('\n') >= 0) return '"' + value.replace("\"", "\"\"") + '"';
    return value;
  }
}
