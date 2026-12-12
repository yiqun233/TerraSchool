package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/** 问卷题目：题目随模板版本保存，已发布版本的题目行只读。 */
public record SurveyQuestion(
    UUID id,
    int seq,
    String type,
    String title,
    boolean required,
    boolean enabled,
    List<SurveyOption> options) {}
