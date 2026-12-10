package org.teraschool.admissions.api;

/** 客户资料更新命令；expectedVersion 用于乐观锁，reason 进入审计。 */
public record UpdateCustomerProfile(
    long expectedVersion,
    String customerTypeCode,
    Integer studentStatus,
    String noSignReasonCode,
    String reason) {}
