package org.teraschool.funds.api;

import java.util.UUID;

/** 学校收款银行账号；账号仅在具备资金权限的接口内返回，前端列表做掩码展示。 */
public record BankAccount(
    UUID id,
    UUID schoolId,
    String accountName,
    String bankName,
    String branchName,
    String accountNumber,
    String currency,
    boolean isDefault,
    String status,
    long version) {}
