package org.teraschool.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.*;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 将受限 CSV 快照转换为纯文本单工作表 XLSX，避免把导出值解释为公式。 */
final class ExportWorkbook {
  private ExportWorkbook() {}

  static byte[] fromCsv(String csv) {
    return fromCsv(csv, null);
  }

  static byte[] fromCsv(String csv, String exportType) {
    try (var workbook = new XSSFWorkbook();
        var output = new ByteArrayOutputStream()) {
      var sheet = workbook.createSheet("导出数据");
      var rows = parseRows(csv);
      var kinds =
          exportType == null || rows.isEmpty()
              ? List.<ExportColumnCatalog.Kind>of()
              : rows.getFirst().stream()
                  .map(
                      header ->
                          ExportColumnCatalog.columns(exportType).stream()
                              .filter(column -> column.label().equals(header))
                              .findFirst()
                              .map(ExportColumnCatalog.Column::kind)
                              .orElse(ExportColumnCatalog.Kind.TEXT))
                  .toList();
      var formats = new HashMap<String, org.apache.poi.ss.usermodel.CellStyle>();
      for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
        var row = sheet.createRow(rowIndex);
        var values = rows.get(rowIndex);
        for (int cellIndex = 0; cellIndex < values.size(); cellIndex++) {
          var cell = row.createCell(cellIndex);
          var value = xmlSafe(values.get(cellIndex));
          var kind =
              cellIndex < kinds.size() ? kinds.get(cellIndex) : ExportColumnCatalog.Kind.TEXT;
          setValue(workbook, cell, value, kind, formats);
        }
      }
      workbook.write(output);
      return output.toByteArray();
    } catch (IOException failure) {
      throw new IllegalStateException("无法生成 XLSX 文件", failure);
    }
  }

  private static void setValue(
      XSSFWorkbook workbook,
      org.apache.poi.ss.usermodel.Cell cell,
      String value,
      ExportColumnCatalog.Kind kind,
      Map<String, org.apache.poi.ss.usermodel.CellStyle> formats) {
    if (cell.getRowIndex() == 0 || value.isBlank()) {
      cell.setCellValue(value);
      return;
    }
    try {
      switch (kind) {
        case NUMBER -> cell.setCellValue(new BigDecimal(value).doubleValue());
        case DATE ->
            setDate(
                workbook,
                cell,
                Date.from(LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant()),
                "yyyy-mm-dd",
                formats);
        case TIME -> {
          var time = LocalTime.parse(value);
          cell.setCellValue((time.toSecondOfDay() + time.getNano() / 1_000_000_000d) / 86_400d);
          cell.setCellStyle(style(workbook, "hh:mm", formats));
        }
        case DATE_TIME -> {
          Instant instant;
          try {
            instant = OffsetDateTime.parse(value).toInstant();
          } catch (DateTimeException notOffset) {
            instant = LocalDateTime.parse(value).toInstant(ZoneOffset.UTC);
          }
          setDate(workbook, cell, Date.from(instant), "yyyy-mm-dd hh:mm", formats);
        }
        case TEXT -> cell.setCellValue(value);
      }
    } catch (NumberFormatException | DateTimeException invalidType) {
      cell.setCellValue(value);
    }
  }

  private static void setDate(
      XSSFWorkbook workbook,
      org.apache.poi.ss.usermodel.Cell cell,
      Date value,
      String format,
      Map<String, org.apache.poi.ss.usermodel.CellStyle> formats) {
    cell.setCellValue(value);
    cell.setCellStyle(style(workbook, format, formats));
  }

  private static org.apache.poi.ss.usermodel.CellStyle style(
      XSSFWorkbook workbook,
      String format,
      Map<String, org.apache.poi.ss.usermodel.CellStyle> styles) {
    return styles.computeIfAbsent(
        format,
        key -> {
          var style = workbook.createCellStyle();
          style.setDataFormat(workbook.createDataFormat().getFormat(key));
          return style;
        });
  }

  static int dataRowCount(String csv) {
    return Math.max(0, parseRows(csv).size() - 1);
  }

  private static String xmlSafe(String value) {
    return value
        .codePoints()
        .filter(
            codePoint ->
                codePoint == 0x9
                    || codePoint == 0xA
                    || codePoint == 0xD
                    || (codePoint >= 0x20 && codePoint <= 0xD7FF)
                    || (codePoint >= 0xE000 && codePoint <= 0xFFFD)
                    || (codePoint >= 0x10000 && codePoint <= 0x10FFFF))
        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
        .toString();
  }

  static List<List<String>> parseRows(String csv) {
    var rows = new ArrayList<List<String>>();
    var row = new ArrayList<String>();
    var cell = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < csv.length(); i++) {
      char current = csv.charAt(i);
      if (quoted) {
        if (current == '"') {
          if (i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
            cell.append('"');
            i++;
          } else {
            quoted = false;
          }
        } else {
          cell.append(current);
        }
      } else if (current == '"' && cell.isEmpty()) {
        quoted = true;
      } else if (current == ',') {
        row.add(cell.toString());
        cell.setLength(0);
      } else if (current == '\n' || current == '\r') {
        row.add(cell.toString());
        cell.setLength(0);
        rows.add(List.copyOf(row));
        row.clear();
        if (current == '\r' && i + 1 < csv.length() && csv.charAt(i + 1) == '\n') i++;
      } else {
        cell.append(current);
      }
    }
    if (quoted) throw new IllegalArgumentException("CSV 存在未闭合引号");
    if (!row.isEmpty() || !cell.isEmpty()) {
      row.add(cell.toString());
      rows.add(List.copyOf(row));
    }
    return rows;
  }
}
