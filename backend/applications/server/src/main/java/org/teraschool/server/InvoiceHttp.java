package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.teraschool.funds.api.*;

/** 发票的 HTTP 适配：号码唯一、收款关联合计与作废/红冲审计都在应用服务内处理。 */
@RestController
@RequestMapping(produces = "application/json")
class InvoiceHttp {
  private final InvoiceQueries queries;
  private final InvoiceCommands commands;

  InvoiceHttp(InvoiceQueries queries, InvoiceCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  @GetMapping("/api/funds/invoices")
  List<Invoice> invoices(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String number) {
    return queries.invoices(schoolId, from, to, status, number);
  }

  /** 可关联的收款：已确认且未被有效发票占用。 */
  @GetMapping("/api/funds/invoices/receipt-options")
  List<InvoiceReceiptOption> receiptOptions(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return queries.receiptOptions(schoolId, from, to);
  }

  @PostMapping(value = "/api/funds/invoices", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  Invoice create(@RequestBody CreateInvoice command) {
    return commands.create(command);
  }

  @PutMapping(value = "/api/funds/invoices/{id}", consumes = "application/json")
  Invoice update(@PathVariable UUID id, @RequestBody UpdateInvoice command) {
    return commands.update(
        new UpdateInvoice(
            command.requestId(),
            id,
            command.expectedVersion(),
            command.titleType(),
            command.title(),
            command.taxNumber(),
            command.bankName(),
            command.bankAccount(),
            command.addressPhone(),
            command.invoiceNumber(),
            command.issuedOn(),
            command.amount(),
            command.receipts()));
  }

  @PostMapping(value = "/api/funds/invoices/{id}/void", consumes = "application/json")
  Invoice voidInvoice(@PathVariable UUID id, @RequestBody VoidInvoice command) {
    return commands.voidInvoice(
        new VoidInvoice(command.requestId(), id, command.expectedVersion(), command.reason()));
  }

  /** 红冲生成负数新票并关联原票，原票置 RED_FLUSHED。 */
  @PostMapping(value = "/api/funds/invoices/{id}/red-flush", consumes = "application/json")
  Invoice redFlush(@PathVariable UUID id, @RequestBody RedFlushInvoice command) {
    return commands.redFlush(
        new RedFlushInvoice(
            command.requestId(),
            id,
            command.expectedVersion(),
            command.reason(),
            command.invoiceNumber(),
            command.issuedOn()));
  }
}
