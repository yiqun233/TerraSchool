package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

/**
 * 客户资源批量导入：预览只做逐行校验，提交按「账号+请求号」幂等落批。
 *
 * <p>归属顾问用 organization.employee.id 表达：导入方从本校可选员工里选择，服务端解析其绑定账号作为客户负责人。
 */
public interface CustomerImportCommands {
  /** 一行导入原始值；note 只参与批次指纹，不单独落库。 */
  record ImportRow(
      String name,
      String phone,
      UUID channelId,
      UUID sourceCategoryId,
      UUID ownerEmployeeId,
      String note) {}

  /** 预览入参；避免与组织模块的 Preview 同名，springdoc 按简单类名生成 schema，重名会互相覆盖。 */
  record ImportPreviewRequest(List<ImportRow> rows) {}

  /** 预览行结论：CREATABLE 可创建；DUPLICATE 将跳过（开启例外后校内已有号码可申请审批）；INVALID 需修正。 */
  record ImportPreviewRow(
      int rowNo,
      String name,
      String phone,
      String outcome,
      String errorCode,
      String message,
      DuplicateScope duplicateScope) {}

  record ImportPreview(
      List<ImportPreviewRow> rows, int total, int creatable, int duplicate, int invalid) {}

  /**
   * 提交导入；requestId 是幂等键，file/remark/行内容与例外开关共同构成指纹。
   *
   * <p>allowDuplicate 只在持有 CUSTOMER_DUPLICATE_OVERRIDE 时可用：校内已有号码按行申请主管审批，获批后由申请人建档。必须同时填写
   * duplicateReason，原因进入客户审计；文件内同号重复仍按第几行跳过。
   */
  record Commit(
      UUID requestId,
      String fileName,
      List<ImportRow> rows,
      String remark,
      boolean allowDuplicate,
      String duplicateReason) {}

  ImportPreview preview(ImportPreviewRequest command, UUID schoolId);

  CustomerImportQueries.ImportBatchView commit(Commit command, UUID schoolId);
}
