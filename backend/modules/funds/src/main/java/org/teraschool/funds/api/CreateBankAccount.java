package org.teraschool.funds.api;

import java.util.UUID;

/** 新增学校银行账号；{@code currency} 为空按 CNY，{@code isDefault=true} 会替换同校原默认账号。 */
public record CreateBankAccount(
    UUID requestId,
    UUID schoolId,
    String accountName,
    String bankName,
    String branchName,
    String accountNumber,
    String currency,
    Boolean isDefault) {}
