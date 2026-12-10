package org.teraschool.archive.api;

/** 当前学校下可选择导出的学员字段；敏感字段只在请求人有权读取时返回。 */
public record StudentExportField(String key, String label) {}
