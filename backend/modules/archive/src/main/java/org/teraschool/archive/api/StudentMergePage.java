package org.teraschool.archive.api;

import java.util.List;

/** 学校级学员合并记录分页：一条记录对应一次合并，撤销后仍保留并标记撤销人。 */
public record StudentMergePage(List<StudentMergeHistory> items, int page, int size, long total) {
  public StudentMergePage {
    items = List.copyOf(items);
  }
}
