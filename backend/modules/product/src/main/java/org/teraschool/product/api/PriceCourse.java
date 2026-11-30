package org.teraschool.product.api;

import java.util.UUID;

/** 价格发布时固化的课程、课时与分摊金额。 */
public record PriceCourse(UUID curriculumId, String curriculumName, String hours, String amount) {}
