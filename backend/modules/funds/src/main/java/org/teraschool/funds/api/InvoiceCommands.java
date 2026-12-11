package org.teraschool.funds.api;

public interface InvoiceCommands {
  Invoice create(CreateInvoice command);

  Invoice update(UpdateInvoice command);

  Invoice voidInvoice(VoidInvoice command);

  /** 生成负数红字票并回写原票状态，返回新红字票。 */
  Invoice redFlush(RedFlushInvoice command);
}
