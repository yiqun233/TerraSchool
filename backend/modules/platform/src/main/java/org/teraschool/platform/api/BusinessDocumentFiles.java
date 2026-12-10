package org.teraschool.platform.api;

import java.util.UUID;

/** 正式业务凭证私有原件与审计，调用方在当前租户事务内完成授权。编号由组织模块统一管理。 */
public interface BusinessDocumentFiles {
  String storePdf(UUID tenant, String area, byte[] pdf);

  byte[] readPdf(String objectKey);

  void audit(UUID tenant, UUID school, UUID actor, UUID objectId, String action, String detail);
}
