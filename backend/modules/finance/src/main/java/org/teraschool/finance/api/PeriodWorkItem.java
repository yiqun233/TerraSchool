package org.teraschool.finance.api;

/** 锁月前可见的待处理事项汇总；仅返回数量，不暴露其他业务域明细。 */
public record PeriodWorkItem(String code, String label, long count) {}
