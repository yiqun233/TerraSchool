package org.teraschool.organization.api;

import java.util.List;

/** 问卷模板分页结果：hasMore 由多取一条判断，不用总数扫描。 */
public record SurveyPage(List<SurveyRow> items, int page, int size, boolean hasMore) {}
