package org.teraschool.server;

import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.teraschool.platform.api.BusinessPdf;
import org.teraschool.platform.api.DocumentUnavailable;

@Component
class OfficialPdf implements BusinessPdf {
  private final String chromiumPath;

  OfficialPdf(Environment env) {
    chromiumPath = env.getProperty("teraschool.export.pdf.chromium-path");
  }

  @Override
  public byte[] render(
      String title,
      String number,
      List<List<String>> fields,
      List<List<String>> rows,
      String terms) {
    return renderHtml(title, number, fields, rows, terms, true);
  }

  @Override
  public byte[] renderNotice(
      String title, String number, List<List<String>> fields, String body) {
    return renderHtml(title, number, fields, List.of(), body, false);
  }

  private byte[] renderHtml(
      String title,
      String number,
      List<List<String>> fields,
      List<List<String>> rows,
      String terms,
      boolean signature) {
    var html =
        new StringBuilder(
            """
        <!doctype html><html lang="zh-CN"><meta charset="utf-8">
        <style>
          @page{size:A4;margin:20mm}body{font:11pt/1.6 sans-serif;color:#171717}
          h1{font-size:22pt;margin:0}header{border-bottom:1px solid #444;padding-bottom:10px}
          header p{margin:4px 0}dl{display:grid;grid-template-columns:max-content 1fr;gap:5px 14px}
          dt,th{font-weight:600}dd{margin:0;overflow-wrap:anywhere}
          table{width:100%;border-collapse:collapse}thead{display:table-header-group}
          th,td{border-bottom:1px solid #aaa;text-align:left;padding:6px 8px;overflow-wrap:anywhere}
          tr{break-inside:avoid}.terms{white-space:pre-wrap;overflow-wrap:anywhere;margin-top:18px}
          footer{margin-top:32px;display:flex;justify-content:space-between;break-inside:avoid}
        </style><body><header><h1>
        """);
    html.append(ExportPdf.escape(title))
        .append("</h1><p>编号 ")
        .append(ExportPdf.escape(number))
        .append("</p></header><dl>");
    for (var field : fields) {
      html.append("<dt>")
          .append(ExportPdf.escape(field.get(0)))
          .append("</dt><dd>")
          .append(ExportPdf.escape(field.get(1)))
          .append("</dd>");
    }
    html.append("</dl>");
    if (!rows.isEmpty()) {
      html.append("<table><thead><tr>");
      for (var titleCell : rows.getFirst())
        html.append("<th>").append(ExportPdf.escape(titleCell)).append("</th>");
      html.append("</tr></thead><tbody>");
      for (int i = 1; i < rows.size(); i++) {
        html.append("<tr>");
        for (var field : rows.get(i))
          html.append("<td>").append(ExportPdf.escape(field)).append("</td>");
        html.append("</tr>");
      }
      html.append("</tbody></table>");
    }
    if (terms != null) {
      html.append("<div class='terms'>").append(ExportPdf.escape(terms)).append("</div>");
      if (signature)
        html.append("<footer><span>培训机构签章 ____________________</span>")
            .append("<span>学员或监护人签字 ____________________</span></footer>");
    }
    html.append("</body></html>");
    try {
      return ExportPdf.renderHtml(html.toString(), chromiumPath);
    } catch (RuntimeException failure) {
      throw new DocumentUnavailable(failure);
    }
  }
}
