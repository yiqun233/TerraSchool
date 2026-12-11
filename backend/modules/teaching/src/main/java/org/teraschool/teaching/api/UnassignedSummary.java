package org.teraschool.teaching.api;

/** 未进班汇总：总数、已付清未进班、未付款未进班。 */
public record UnassignedSummary(long total, long paidNotEntered, long unpaidNotEntered) {}
