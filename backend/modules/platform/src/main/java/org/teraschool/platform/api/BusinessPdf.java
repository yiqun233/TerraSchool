package org.teraschool.platform.api;

import java.util.List;

/** 固定版式的正式文档渲染，标题、正文与表格内容均按纯文本处理。 */
public interface BusinessPdf {
  byte[] render(
      String title,
      String number,
      List<List<String>> fields,
      List<List<String>> rows,
      String terms);

  /** 版式化通知单（听课证等）：正文按纯文本渲染，不带签署栏。 */
  byte[] renderNotice(String title, String number, List<List<String>> fields, String body);
}
