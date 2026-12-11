package org.teraschool.funds.api;

import java.util.List;
import java.util.UUID;

public interface InvoiceQueries {
  /** 发票列表：学校必有，日期按开票日期过滤，号码模糊匹配；未开票的发票按创建时间倒序排在前。 */
  List<Invoice> invoices(UUID schoolId, String from, String to, String status, String number);

  /** 发票登记页的收款候选：该校已确认、未被有效发票关联的收款。 */
  List<InvoiceReceiptOption> receiptOptions(UUID schoolId, String from, String to);
}
