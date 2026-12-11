package org.teraschool.funds.api;

/**
 * 修改学校银行账号；值为 {@code null} 的字段保持不变。
 *
 * <p>{@code expectedVersion} 必填，用于乐观并发；停用账号会同时取消默认标记。
 */
public record UpdateBankAccount(
    Long expectedVersion,
    String accountName,
    String bankName,
    String branchName,
    String accountNumber,
    String status,
    Boolean isDefault,
    String reason) {}
