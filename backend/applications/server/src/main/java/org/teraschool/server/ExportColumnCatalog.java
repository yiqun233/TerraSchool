package org.teraschool.server;

import java.util.*;

/** 持久导出（含统计报表）的稳定字段键、CSV 表头、类型与敏感字段映射。 */
public final class ExportColumnCatalog {
  public enum Kind {
    TEXT,
    NUMBER,
    DATE,
    TIME,
    DATE_TIME
  }

  public record Column(String key, String label, Kind kind, String sensitiveField) {}

  /** 导出类型与界面显示名，用于「导出类型 × 角色」列配置页的类型列表。 */
  public record TypeOption(String type, String label) {}

  private static final List<TypeOption> TYPES =
      List.of(
          new TypeOption("STUDENT", "学员档案"),
          new TypeOption("ENROLLMENT", "报名"),
          new TypeOption("RECEIPTS", "收款"),
          new TypeOption("LESSONS", "课消"),
          new TypeOption("REPORT_DAILY", "日报统计"),
          new TypeOption("REPORT_SUMMARY", "汇总统计"),
          new TypeOption("REPORT_ACADEMIC", "教务统计"),
          new TypeOption("REPORT_ATTENDANCE", "考勤统计"),
          new TypeOption("REPORT_ROOM", "教室排课"));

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
              new Column("status", "状态", Kind.TEXT, null)),
          // 以下五类是统计报表的导出列：key/label 与报表 CSV 表头一一对应，
          // 因此报表导出也能复用 project() 的列选择与别名顺序。
          "REPORT_DAILY",
          List.of(
              new Column("date", "日期", Kind.DATE, null),
              new Column("campusName", "校区", Kind.TEXT, null),
              new Column("registeredCount", "登记数", Kind.NUMBER, null),
              new Column("enrolledCount", "报名数", Kind.NUMBER, null),
              new Column("receiptCount", "收款笔数", Kind.NUMBER, null),
              new Column("receiptAmount", "收款金额", Kind.NUMBER, null),
              new Column("refundCount", "退费笔数", Kind.NUMBER, null),
              new Column("refundAmount", "退费金额", Kind.NUMBER, null),
              new Column("lessonCount", "课次数", Kind.NUMBER, null),
              new Column("consumptionHours", "耗课课时", Kind.NUMBER, null),
              new Column("consumptionAmount", "耗课金额", Kind.NUMBER, null),
              new Column("attendanceCount", "考勤记录数", Kind.NUMBER, null),
              new Column("presentCount", "出勤人次", Kind.NUMBER, null),
              new Column("partialCount", "部分出勤人次", Kind.NUMBER, null),
              new Column("absentCount", "缺勤人次", Kind.NUMBER, null),
              new Column("leaveCount", "请假人次", Kind.NUMBER, null),
              new Column("activeStudentCount", "在读学员数", Kind.NUMBER, null)),
          "REPORT_SUMMARY",
          List.of(
              new Column("groupLabel", "分组", Kind.TEXT, null),
              new Column("registeredCount", "登记数", Kind.NUMBER, null),
              new Column("enrolledCount", "报名数", Kind.NUMBER, null),
              new Column("receiptCount", "收款笔数", Kind.NUMBER, null),
              new Column("receiptAmount", "收款金额", Kind.NUMBER, null),
              new Column("refundCount", "退费笔数", Kind.NUMBER, null),
              new Column("refundAmount", "退费金额", Kind.NUMBER, null),
              new Column("lessonCount", "课次数", Kind.NUMBER, null),
              new Column("consumptionHours", "耗课课时", Kind.NUMBER, null),
              new Column("consumptionAmount", "耗课金额", Kind.NUMBER, null),
              new Column("attendanceCount", "考勤记录数", Kind.NUMBER, null),
              new Column("presentCount", "出勤人次", Kind.NUMBER, null),
              new Column("partialCount", "部分出勤人次", Kind.NUMBER, null),
              new Column("absentCount", "缺勤人次", Kind.NUMBER, null),
              new Column("leaveCount", "请假人次", Kind.NUMBER, null),
              new Column("activeStudentCount", "在读学员数", Kind.NUMBER, null)),
          "REPORT_ACADEMIC",
          List.of(
              new Column("className", "班级", Kind.TEXT, null),
              new Column("status", "班级状态", Kind.TEXT, null),
              new Column("teacherName", "教师", Kind.TEXT, null),
              new Column("lessonCount", "课次数", Kind.NUMBER, null),
              new Column("attendanceRate", "考勤率", Kind.TEXT, null),
              new Column("studentCount", "在读学员数", Kind.NUMBER, null),
              new Column("totalHours", "报名课时", Kind.NUMBER, null),
              new Column("consumedHours", "已耗课时", Kind.NUMBER, null),
              new Column("hoursBalance", "课时余量", Kind.NUMBER, null),
              new Column("totalAmount", "报名金额", Kind.NUMBER, null),
              new Column("consumedAmount", "已耗金额", Kind.NUMBER, null),
              new Column("amountBalance", "金额余量", Kind.NUMBER, null)),
          "REPORT_ATTENDANCE",
          List.of(
              new Column("period", "时段", Kind.TEXT, null),
              new Column("className", "班级", Kind.TEXT, null),
              new Column("teacherName", "教师", Kind.TEXT, null),
              new Column("campusName", "校区", Kind.TEXT, null),
              new Column("lessonCount", "课次数", Kind.NUMBER, null),
              new Column("enrollmentCount", "应到人次", Kind.NUMBER, null),
              new Column("presentCount", "出勤人次", Kind.NUMBER, null),
              new Column("partialCount", "部分出勤人次", Kind.NUMBER, null),
              new Column("absentCount", "缺勤人次", Kind.NUMBER, null),
              new Column("leaveCount", "请假人次", Kind.NUMBER, null),
              new Column("attendanceRate", "出勤率", Kind.TEXT, null)),
          "REPORT_ROOM",
          List.of(
              new Column("date", "日期", Kind.DATE, null),
              new Column("campusName", "校区", Kind.TEXT, null),
              new Column("roomName", "教室", Kind.TEXT, null),
              new Column("start", "开始", Kind.TIME, null),
              new Column("end", "结束", Kind.TIME, null),
              new Column("className", "班级", Kind.TEXT, null),
              new Column("teacherName", "教师", Kind.TEXT, null),
              new Column("topic", "课题", Kind.TEXT, null),
              new Column("status", "状态", Kind.TEXT, null)));

  private ExportColumnCatalog() {}

  /** 全部可配置的导出类型，顺序即界面顺序。 */
  public static List<TypeOption> types() {
    return TYPES;
  }

  public static List<Column> columns(String exportType) {
    var columns = COLUMNS.get(exportType);
    if (columns == null) throw new IllegalArgumentException("不支持的导出类型");
    return columns;
  }

  public static Column require(String exportType, String key) {
    return columns(exportType).stream()
        .filter(column -> column.key().equals(key))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("导出列无效"));
  }

  public static String viewKey(String exportType) {
    columns(exportType);
    return "export." + exportType;
  }

  public static String project(String exportType, String csv, List<String> selectedKeys) {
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

  public static List<Kind> selectedKinds(String exportType, List<String> selectedKeys) {
    return selectedKeys.stream().map(key -> require(exportType, key).kind()).toList();
  }

  public static Set<String> sensitiveFields(String exportType, List<String> selectedKeys) {
    var result = new LinkedHashSet<String>();
    for (var key : selectedKeys) {
      var field = require(exportType, key).sensitiveField();
      if (field != null) result.add(field);
    }
    return Set.copyOf(result);
  }

  public static String csvCell(String value) {
    if (value.indexOf(',') >= 0
        || value.indexOf('"') >= 0
        || value.indexOf('\r') >= 0
        || value.indexOf('\n') >= 0) return '"' + value.replace("\"", "\"\"") + '"';
    return value;
  }
}
