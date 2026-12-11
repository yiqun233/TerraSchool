package org.teraschool.teaching.api;

import java.util.List;

/** 预进班分页；items 不可变。 */
public record PreassignmentPage(List<PreassignmentView> items, int page, int size, long total) {
  public PreassignmentPage {
    items = List.copyOf(items);
  }
}
