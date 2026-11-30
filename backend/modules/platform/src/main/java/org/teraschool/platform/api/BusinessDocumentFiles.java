package org.teraschool.platform.api;

import java.time.LocalDate;
import java.util.UUID;

/** 正式业务凭证编号、私有原件与审计，调用方在当前租户事务内完成授权。 */
public interface BusinessDocumentFiles {
  String number(UUID tenant, String kind, LocalDate date);

  String storePdf(UUID tenant, String area, byte[] pdf);

  byte[] readPdf(String objectKey);

  void audit(UUID tenant, UUID school, UUID actor, UUID objectId, String action, String detail);
}
