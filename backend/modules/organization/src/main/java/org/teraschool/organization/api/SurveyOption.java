package org.teraschool.organization.api;

import java.util.List;

/** 问卷选项：code 是答案里保存的稳定值，label 是对外展示文案。 */
public record SurveyOption(String code, String label) {
  /** 单选/多选的选项上限，超出不接受的问卷无法填写。 */
  public static final int MAX_OPTIONS = 20;

  /** 按 code 找回展示文案，找不到返回 code 本身。 */
  public static String label(List<SurveyOption> options, String code) {
    if (options == null) return code;
    return options.stream()
        .filter(option -> option.code().equals(code))
        .map(SurveyOption::label)
        .findFirst()
        .orElse(code);
  }
}
