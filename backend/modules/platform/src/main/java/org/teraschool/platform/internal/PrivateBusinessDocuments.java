package org.teraschool.platform.internal;

import java.time.LocalDate;
import java.util.Locale;
import java.util.UUID;
import org.jooq.DSLContext;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.teraschool.platform.api.BusinessDocumentFiles;
import org.teraschool.platform.api.DocumentUnavailable;
import org.teraschool.platform.api.ObjectStorage;

@Component
class PrivateBusinessDocuments implements BusinessDocumentFiles {
  private final DSLContext sql;
  private final ObjectStorage storage;

  PrivateBusinessDocuments(DSLContext sql, ObjectStorage storage) {
    this.sql = sql;
    this.storage = storage;
  }

  @Override
  public String number(UUID tenant, String kind, LocalDate date) {
    var serial =
        sql.fetchOne(
                "insert into infra.business_document_number(tenant_id,kind,year,last_number)"
                    + " values (?,?,?,1) on conflict (tenant_id,kind,year)"
                    + " do update set last_number=infra.business_document_number.last_number+1"
                    + " returning last_number",
                tenant,
                kind,
                date.getYear())
            .get(0, Long.class);
    return String.format(Locale.ROOT, "%s-%d-%06d", kind, date.getYear(), serial);
  }

  @Override
  public String storePdf(UUID tenant, String area, byte[] pdf) {
    if (pdf == null
        || pdf.length < 6
        || pdf.length > 5 * 1024 * 1024
        || pdf[0] != '%'
        || pdf[1] != 'P'
        || pdf[2] != 'D'
        || pdf[3] != 'F'
        || pdf[4] != '-') throw new IllegalArgumentException("需要有效的 PDF，大小上限为 5 MB");
    if (!storage.configured()) throw new DocumentUnavailable(null);
    if (!TransactionSynchronizationManager.isSynchronizationActive())
      throw new IllegalStateException("正式原件写入需要租户事务");
    var key = "business-documents/" + tenant + "/" + area + "/" + UUID.randomUUID() + ".pdf";
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status == STATUS_ROLLED_BACK) {
              try {
                storage.delete(key);
              } catch (RuntimeException cleanup) {
                LoggerFactory.getLogger(PrivateBusinessDocuments.class)
                    .warn("未提交的正式文档对象待清理，事务已回滚", cleanup);
              }
            }
          }
        });
    try {
      storage.put(key, pdf, "application/pdf");
      return key;
    } catch (RuntimeException failure) {
      throw new DocumentUnavailable(failure);
    }
  }

  @Override
  public byte[] readPdf(String objectKey) {
    if (!storage.configured()) throw new DocumentUnavailable(null);
    try {
      return storage.get(objectKey);
    } catch (RuntimeException failure) {
      throw new DocumentUnavailable(failure);
    }
  }

  @Override
  public void audit(
      UUID tenant, UUID school, UUID actor, UUID objectId, String action, String detail) {
    sql.execute(
        "insert into audit.admission_event(id,tenant_id,school_id,actor_id,object_id,action,detail)"
            + " values (?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        tenant,
        school,
        actor,
        objectId,
        action,
        detail);
  }
}
