package org.teraschool.server;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessAttachmentOwnerAccess;
import org.teraschool.platform.api.LegacyPersonnelAttachmentImporter;
import org.teraschool.platform.api.ObjectStorage;
import org.teraschool.platform.api.TenantTransactions;

@Service
class BusinessAttachmentService implements LegacyPersonnelAttachmentImporter {
  enum OwnerKind {
    CONTRACT(BusinessAttachmentOwnerAccess.Kind.CONTRACT, "ENROLLMENT_READ", "ENROLLMENT_MAINTAIN"),
    RECEIPT(BusinessAttachmentOwnerAccess.Kind.RECEIPT, "FUNDS_READ", "FUNDS_RECEIPT"),
    CASH_REFUND(BusinessAttachmentOwnerAccess.Kind.CASH_REFUND, "REFUND_READ", "REFUND_PAY"),
    SERVICE_FEE_REFUND(
        BusinessAttachmentOwnerAccess.Kind.SERVICE_FEE_REFUND, "REFUND_READ", "REFUND_APPLY"),
    PERSONNEL(BusinessAttachmentOwnerAccess.Kind.PERSONNEL, "PERSONNEL_READ", "PERSONNEL_MAINTAIN");

    private final BusinessAttachmentOwnerAccess.Kind ownerKind;
    private final String readAction;
    private final String writeAction;

    OwnerKind(BusinessAttachmentOwnerAccess.Kind ownerKind, String readAction, String writeAction) {
      this.ownerKind = ownerKind;
      this.readAction = readAction;
      this.writeAction = writeAction;
    }

    String action(boolean write) {
      return write ? writeAction : readAction;
    }
  }

  record BusinessAttachmentView(
      UUID id,
      UUID fileId,
      UUID slotId,
      int version,
      String name,
      String contentType,
      long size,
      String status,
      String createdAt) {}

  record AttachmentContent(String name, String contentType, byte[] content) {
    @Override
    public String toString() {
      return "AttachmentContent[content=<redacted>]";
    }
  }

  record Upload(UUID requestId, UUID slotId, Integer expectedVersion, String name, byte[] content) {
    @Override
    public String toString() {
      return "Upload[requestId=" + requestId + ", content=<redacted>]";
    }
  }

  record Remove(Long expectedVersion) {}

  private record Prepared(BusinessAttachmentView completed, String objectKey) {}

  private record ReadTarget(
      UUID school, String objectKey, String name, String contentType, long size, String sha256) {}

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final ObjectStorage storage;
  private final List<BusinessAttachmentOwnerAccess> ownerAccess;

  BusinessAttachmentService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      ObjectStorage storage,
      List<BusinessAttachmentOwnerAccess> ownerAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.storage = storage;
    this.ownerAccess = ownerAccess;
  }

  List<BusinessAttachmentView> list(OwnerKind kind, UUID owner) {
    requireInput(kind, owner);
    var actor = actors.requireAction(kind.action(false));
    return tx.execute(
        actor.tenantId(),
        () -> {
          Actor verified = actors.requireActionInTransaction(kind.action(false));
          UUID school = authorizeOwner(kind, owner, verified, false);
          return sql.fetch(
                  "select id,file_id,slot_id,version,original_name,content_type,content_size,status,created_at"
                      + " from infra.business_attachment where owner_kind=? and owner_id=? and school_id=?"
                      + " order by slot_id,version",
                  kind.name(),
                  owner,
                  school)
              .map(this::view);
        });
  }

  BusinessAttachmentView upload(OwnerKind kind, UUID owner, Upload input) {
    requireInput(kind, owner);
    validate(input);
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("附件上传不能嵌入外层事务");
    var actor = actors.requireAction(kind.action(true));
    if (!storage.configured()) throw new OrganizationConflict("STORAGE_NOT_CONFIGURED");
    String contentType = detectContentType(input.name(), input.content());
    String digest = digest(input.content());

    Prepared prepared =
        tx.execute(
            actor.tenantId(),
            () -> {
              schools.lockTenant(actor.tenantId());
              Actor verified = actors.requireActionInTransaction(kind.action(true));
              UUID school = authorizeOwner(kind, owner, verified, true);
              var completed =
                  sql.fetchOne(
                      "select * from infra.business_attachment where tenant_id=? and actor_id=? and request_id=?",
                      actor.tenantId(),
                      actor.accountId(),
                      input.requestId());
              if (completed != null) {
                if (!owner.equals(completed.get("owner_id", UUID.class))
                    || !kind.name().equals(completed.get("owner_kind", String.class))
                    || !sameOptionalId(input.slotId(), completed.get("slot_id", UUID.class))
                    || !java.util.Objects.equals(
                        input.expectedVersion(), completed.get("expected_version", Integer.class))
                    || !input.name().strip().equals(completed.get("original_name", String.class))
                    || !contentType.equals(completed.get("content_type", String.class))
                    || !digest.equals(completed.get("sha256", String.class)))
                  throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
                return new Prepared(view(completed), null);
              }

              cleanupPending(actor.tenantId());
              var pending =
                  sql.fetchOne(
                      "select * from infra.business_attachment_pending where tenant_id=? and actor_id=? and request_id=?",
                      actor.tenantId(),
                      actor.accountId(),
                      input.requestId());
              UUID slot = input.slotId();
              String key;
              if (pending != null) {
                if (!owner.equals(pending.get("owner_id", UUID.class))
                    || !kind.name().equals(pending.get("owner_kind", String.class))
                    || !sameOptionalId(input.slotId(), pending.get("slot_id", UUID.class))
                    || !java.util.Objects.equals(
                        input.expectedVersion(), pending.get("expected_version", Integer.class))
                    || !input.name().strip().equals(pending.get("original_name", String.class))
                    || !contentType.equals(pending.get("content_type", String.class))
                    || !digest.equals(pending.get("sha256", String.class)))
                  throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
                slot = pending.get("slot_id", UUID.class);
                key = pending.get("object_key", String.class);
                sql.execute(
                    "update infra.business_attachment_pending set touched_at=current_timestamp"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    actor.tenantId(),
                    actor.accountId(),
                    input.requestId());
              } else {
                slot = slot == null ? UUID.randomUUID() : slot;
                key =
                    "business-attachments/"
                        + actor.tenantId()
                        + "/"
                        + fileId(actor.tenantId(), digest);
                sql.execute(
                    "insert into infra.business_attachment_pending"
                        + "(tenant_id,actor_id,request_id,school_id,owner_kind,owner_id,slot_id,expected_version,file_id,object_key,original_name,content_type,content_size,sha256)"
                        + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    actor.tenantId(),
                    actor.accountId(),
                    input.requestId(),
                    school,
                    kind.name(),
                    owner,
                    slot,
                    input.expectedVersion(),
                    fileId(actor.tenantId(), digest),
                    key,
                    input.name().strip(),
                    contentType,
                    input.content().length,
                    digest);
              }
              return new Prepared(null, key);
            });
    if (prepared.completed() != null) return prepared.completed();

    try {
      storage.put(prepared.objectKey(), input.content(), contentType);
    } catch (RuntimeException failure) {
      throw new org.teraschool.platform.api.DocumentUnavailable(failure);
    }

    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          Actor verified = actors.requireActionInTransaction(kind.action(true));
          UUID school = authorizeOwner(kind, owner, verified, true);
          var completed =
              sql.fetchOne(
                  "select * from infra.business_attachment where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  input.requestId());
          if (completed != null) return view(completed);
          var pending =
              sql.fetchOne(
                  "select * from infra.business_attachment_pending where tenant_id=? and actor_id=? and request_id=? for update",
                  actor.tenantId(),
                  actor.accountId(),
                  input.requestId());
          if (pending == null) throw new OrganizationConflict("UPLOAD_RESERVATION_EXPIRED");
          UUID slot = pending.get("slot_id", UUID.class);
          Integer expectedVersion = pending.get("expected_version", Integer.class);
          int version = 1;
          if (expectedVersion != null) {
            var old =
                sql.fetchOne(
                    "select version from infra.business_attachment where tenant_id=? and school_id=?"
                        + " and owner_kind=? and owner_id=? and slot_id=? and status='ACTIVE' for update",
                    actor.tenantId(),
                    school,
                    kind.name(),
                    owner,
                    slot);
            if (old == null) throw new AccessDeniedException("附件不可访问");
            if (old.get("version", Integer.class).intValue() != expectedVersion)
              throw new OrganizationConflict("VERSION_CONFLICT");
            version = expectedVersion + 1;
          } else {
            long activeCount =
                sql.fetchOne(
                        "select count(*) from infra.business_attachment where owner_kind=? and owner_id=? and status='ACTIVE'",
                        kind.name(),
                        owner)
                    .get(0, Long.class);
            if (activeCount >= 100) throw new OrganizationConflict("ATTACHMENT_LIMIT_REACHED");
          }
          if (expectedVersion != null)
            sql.execute(
                "update infra.business_attachment set status='SUPERSEDED' where owner_kind=? and owner_id=? and slot_id=? and status='ACTIVE'",
                kind.name(),
                owner,
                slot);
          var row =
              sql.fetchOne(
                  "insert into infra.business_attachment"
                      + "(tenant_id,school_id,owner_kind,owner_id,slot_id,version,expected_version,actor_id,request_id,file_id,object_key,original_name,content_type,content_size,sha256)"
                      + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) returning id,file_id,slot_id,version,original_name,content_type,content_size,status,created_at",
                  actor.tenantId(),
                  school,
                  kind.name(),
                  owner,
                  slot,
                  version,
                  expectedVersion,
                  actor.accountId(),
                  input.requestId(),
                  pending.get("file_id", UUID.class),
                  prepared.objectKey(),
                  input.name().strip(),
                  contentType,
                  input.content().length,
                  digest);
          sql.execute(
              "delete from infra.business_attachment_pending where tenant_id=? and actor_id=? and request_id=?",
              actor.tenantId(),
              actor.accountId(),
              input.requestId());
          audit(
              verified,
              school,
              owner,
              row.get("id", UUID.class),
              "BUSINESS_ATTACHMENT_UPLOAD",
              kind);
          return view(row);
        });
  }

  /** 迁移专用导入：只接受已由迁移应用核验摘要的本校员工附件，不要求员工日常写权限。 */
  @Override
  public UUID importPersonnelAttachment(LegacyPersonnelAttachmentImporter.ImportCommand input) {
    validateLegacyImport(input);
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("附件导入不能嵌入外层事务");
    var actor = actors.requireAction("MIGRATION_MANAGE");
    if (!storage.configured()) throw new OrganizationConflict("STORAGE_NOT_CONFIGURED");
    String contentType = "application/octet-stream";
    String objectKey =
        "business-attachments/" + actor.tenantId() + "/" + fileId(actor.tenantId(), input.sha256());

    var prepared =
        tx.execute(
            actor.tenantId(),
            () -> {
              schools.lockTenant(actor.tenantId());
              Actor verified = actors.requireActionInTransaction("MIGRATION_MANAGE");
              requireMigrationOwner(verified, input.schoolId(), input.employeeId());
              var completed =
                  sql.fetchOne(
                      "select * from infra.business_attachment where id=?", input.attachmentId());
              if (completed != null) {
                verifyLegacyImport(completed, verified, input, objectKey, contentType);
                return new Prepared(view(completed), null);
              }
              cleanupPending(actor.tenantId());
              var pending =
                  sql.fetchOne(
                      "select * from infra.business_attachment_pending where tenant_id=? and actor_id=? and request_id=?",
                      actor.tenantId(),
                      actor.accountId(),
                      input.requestId());
              if (pending == null) {
                sql.execute(
                    "insert into infra.business_attachment_pending"
                        + "(tenant_id,actor_id,request_id,school_id,owner_kind,owner_id,slot_id,expected_version,file_id,object_key,original_name,content_type,content_size,sha256)"
                        + " values (?,?,?,?, 'PERSONNEL',?,?,null,?,?,?,?,?,?)",
                    actor.tenantId(),
                    actor.accountId(),
                    input.requestId(),
                    input.schoolId(),
                    input.employeeId(),
                    input.slotId(),
                    fileId(actor.tenantId(), input.sha256()),
                    objectKey,
                    input.name().strip(),
                    contentType,
                    input.content().length,
                    input.sha256());
              } else if (!legacyPendingMatches(pending, actor, input, objectKey, contentType)) {
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              } else {
                sql.execute(
                    "update infra.business_attachment_pending set touched_at=current_timestamp"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    actor.tenantId(),
                    actor.accountId(),
                    input.requestId());
              }
              return new Prepared(null, objectKey);
            });
    if (prepared.completed() != null) return prepared.completed().id();

    try {
      storage.put(prepared.objectKey(), input.content(), contentType);
    } catch (RuntimeException failure) {
      throw new org.teraschool.platform.api.DocumentUnavailable(failure);
    }

    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          Actor verified = actors.requireActionInTransaction("MIGRATION_MANAGE");
          requireMigrationOwner(verified, input.schoolId(), input.employeeId());
          var completed =
              sql.fetchOne(
                  "select * from infra.business_attachment where id=?", input.attachmentId());
          if (completed != null) {
            verifyLegacyImport(completed, verified, input, objectKey, contentType);
            sql.execute(
                "delete from infra.business_attachment_pending where tenant_id=? and actor_id=? and request_id=?",
                actor.tenantId(),
                actor.accountId(),
                input.requestId());
            return input.attachmentId();
          }
          var pending =
              sql.fetchOne(
                  "select * from infra.business_attachment_pending where tenant_id=? and actor_id=? and request_id=? for update",
                  actor.tenantId(),
                  actor.accountId(),
                  input.requestId());
          if (pending == null
              || !legacyPendingMatches(pending, actor, input, objectKey, contentType))
            throw new OrganizationConflict("UPLOAD_RESERVATION_EXPIRED");
          var inserted =
              sql.fetchOne(
                  "insert into infra.business_attachment"
                      + "(id,tenant_id,school_id,owner_kind,owner_id,slot_id,version,expected_version,status,actor_id,request_id,file_id,object_key,original_name,content_type,content_size,sha256)"
                      + " values (?,?,?,'PERSONNEL',?,?,1,null,'ACTIVE',?,?,?,?,?,?,?,?) returning id",
                  input.attachmentId(),
                  actor.tenantId(),
                  input.schoolId(),
                  input.employeeId(),
                  input.slotId(),
                  actor.accountId(),
                  input.requestId(),
                  fileId(actor.tenantId(), input.sha256()),
                  objectKey,
                  input.name().strip(),
                  contentType,
                  input.content().length,
                  input.sha256());
          sql.execute(
              "delete from infra.business_attachment_pending where tenant_id=? and actor_id=? and request_id=?",
              actor.tenantId(),
              actor.accountId(),
              input.requestId());
          audit(
              verified,
              input.schoolId(),
              input.employeeId(),
              inserted.get("id", UUID.class),
              "BUSINESS_ATTACHMENT_IMPORT",
              OwnerKind.PERSONNEL);
          return inserted.get("id", UUID.class);
        });
  }

  private void validateLegacyImport(LegacyPersonnelAttachmentImporter.ImportCommand input) {
    if (input == null
        || input.schoolId() == null
        || input.employeeId() == null
        || input.attachmentId() == null
        || input.slotId() == null
        || input.requestId() == null
        || input.name() == null
        || input.name().isBlank()
        || input.name().length() > 200
        || input.name().contains("/")
        || input.name().contains("\\")
        || input.name().strip().equals(".")
        || input.name().strip().equals("..")
        || input.name().codePoints().anyMatch(Character::isISOControl)
        || input.content() == null
        || input.content().length == 0
        || input.content().length > 5 * 1024 * 1024
        || input.sha256() == null
        || !input.sha256().matches("[0-9a-f]{64}")
        || !digest(input.content()).equals(input.sha256()))
      throw new IllegalArgumentException("旧附件导入身份、名称、摘要或内容无效");
  }

  private void requireMigrationOwner(Actor actor, UUID school, UUID employee) {
    if (!actor.schools().contains(school)) throw new AccessDeniedException("无该学校的附件迁移权限");
    if (!sql.fetchExists(
        sql.selectOne()
            .from("organization.unit")
            .where(
                "tenant_id=? and id=? and school_id=? and kind='SCHOOL'",
                actor.tenantId(),
                school,
                school))) throw new AccessDeniedException("学校不可访问");
    if (!sql.fetchExists(
        sql.selectOne()
            .from("organization.employee")
            .where("tenant_id=? and school_id=? and id=?", actor.tenantId(), school, employee)))
      throw new AccessDeniedException("员工不可访问");
  }

  private boolean legacyPendingMatches(
      org.jooq.Record pending,
      Actor actor,
      LegacyPersonnelAttachmentImporter.ImportCommand input,
      String objectKey,
      String contentType) {
    return input.schoolId().equals(pending.get("school_id", UUID.class))
        && input.requestId().equals(pending.get("request_id", UUID.class))
        && "PERSONNEL".equals(pending.get("owner_kind", String.class))
        && input.employeeId().equals(pending.get("owner_id", UUID.class))
        && input.slotId().equals(pending.get("slot_id", UUID.class))
        && pending.get("expected_version", Integer.class) == null
        && fileId(actor.tenantId(), input.sha256()).equals(pending.get("file_id", UUID.class))
        && objectKey.equals(pending.get("object_key", String.class))
        && input.name().strip().equals(pending.get("original_name", String.class))
        && contentType.equals(pending.get("content_type", String.class))
        && (long) input.content().length == pending.get("content_size", Long.class)
        && input.sha256().equals(pending.get("sha256", String.class));
  }

  private void verifyLegacyImport(
      org.jooq.Record row,
      Actor actor,
      LegacyPersonnelAttachmentImporter.ImportCommand input,
      String objectKey,
      String contentType) {
    if (!actor.tenantId().equals(row.get("tenant_id", UUID.class))
        || !input.schoolId().equals(row.get("school_id", UUID.class))
        || !"PERSONNEL".equals(row.get("owner_kind", String.class))
        || !input.employeeId().equals(row.get("owner_id", UUID.class))
        || !input.slotId().equals(row.get("slot_id", UUID.class))
        || !input.requestId().equals(row.get("request_id", UUID.class))
        || !fileId(actor.tenantId(), input.sha256()).equals(row.get("file_id", UUID.class))
        || !objectKey.equals(row.get("object_key", String.class))
        || !input.name().strip().equals(row.get("original_name", String.class))
        || !contentType.equals(row.get("content_type", String.class))
        || input.content().length != row.get("content_size", Long.class)
        || !input.sha256().equals(row.get("sha256", String.class)))
      throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
  }

  private void requireDownload(OwnerKind kind, UUID school) {
    var grant =
        kind == OwnerKind.PERSONNEL
            ? actors.requireActionInTransaction("PERSONNEL_ATTACHMENT_DOWNLOAD")
            : actors.requireActionInTransaction("ATTACHMENT_DOWNLOAD");
    if (!grant.schools().contains(school)) throw new AccessDeniedException("无该学校附件下载权限");
  }

  AttachmentContent read(OwnerKind kind, UUID owner, UUID attachment) {
    requireInput(kind, owner);
    if (attachment == null) throw new IllegalArgumentException("需要附件身份");
    var actor = actors.requireAction(kind.action(false));
    ReadTarget target =
        tx.execute(
            actor.tenantId(),
            () -> {
              Actor verified = actors.requireActionInTransaction(kind.action(false));
              UUID school = authorizeOwner(kind, owner, verified, false);
              requireDownload(kind, school);
              var row =
                  sql.fetchOne(
                      "select object_key,original_name,content_type,content_size,sha256,status"
                          + " from infra.business_attachment where id=? and owner_kind=? and owner_id=? and school_id=?",
                      attachment,
                      kind.name(),
                      owner,
                      school);
              if (row == null || "REMOVED".equals(row.get("status", String.class)))
                throw new AccessDeniedException("附件不可访问");
              return new ReadTarget(
                  school,
                  row.get("object_key", String.class),
                  row.get("original_name", String.class),
                  row.get("content_type", String.class),
                  row.get("content_size", Long.class),
                  row.get("sha256", String.class));
            });
    if (!storage.configured()) throw new OrganizationConflict("STORAGE_NOT_CONFIGURED");
    byte[] bytes;
    try {
      bytes = storage.get(target.objectKey());
    } catch (RuntimeException failure) {
      throw new org.teraschool.platform.api.DocumentUnavailable(failure);
    }
    if (bytes.length != target.size() || !digest(bytes).equals(target.sha256()))
      throw new IllegalStateException("附件内容校验失败");
    String contentType = target.contentType();
    if ("application/octet-stream".equals(contentType)) {
      try {
        contentType = detectContentType(target.name(), bytes);
      } catch (IllegalArgumentException unsupportedLegacyType) {
        // 既有人事附件没有可信媒体类型；无法确认的文件继续作为下载返回。
      }
    }
    String resolvedContentType = contentType;
    return tx.execute(
        actor.tenantId(),
        () -> {
          Actor verified = actors.requireActionInTransaction(kind.action(false));
          UUID school = authorizeOwner(kind, owner, verified, false);
          requireDownload(kind, school);
          var row =
              sql.fetchOne(
                  "select status from infra.business_attachment where id=? and owner_kind=? and owner_id=? and school_id=?",
                  attachment,
                  kind.name(),
                  owner,
                  school);
          if (row == null || "REMOVED".equals(row.get("status", String.class)))
            throw new AccessDeniedException("附件不可访问");
          audit(verified, school, owner, attachment, "BUSINESS_ATTACHMENT_READ", kind);
          return new AttachmentContent(target.name(), resolvedContentType, bytes);
        });
  }

  void remove(OwnerKind kind, UUID owner, UUID attachment, Remove input) {
    requireInput(kind, owner);
    if (attachment == null || input == null || input.expectedVersion() == null)
      throw new IllegalArgumentException("需要附件身份和预期版本");
    var actor = actors.requireAction(kind.action(true));
    tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          Actor verified = actors.requireActionInTransaction(kind.action(true));
          UUID school = authorizeOwner(kind, owner, verified, true);
          var row =
              sql.fetchOne(
                  "select version,status from infra.business_attachment where id=? and owner_kind=? and owner_id=? and school_id=? for update",
                  attachment,
                  kind.name(),
                  owner,
                  school);
          if (row == null || !"ACTIVE".equals(row.get("status", String.class)))
            throw new AccessDeniedException("附件不可访问");
          if (row.get("version", Integer.class).longValue() != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          sql.execute(
              "update infra.business_attachment set status='REMOVED' where id=? and status='ACTIVE'",
              attachment);
          audit(verified, school, owner, attachment, "BUSINESS_ATTACHMENT_REMOVE", kind);
          return null;
        });
  }

  private UUID authorizeOwner(OwnerKind kind, UUID owner, Actor actor, boolean write) {
    BusinessAttachmentOwnerAccess.Owner record =
        ownerAccess.stream()
            .filter(access -> access.supports(kind.ownerKind))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("业务附件归属查询未注册"))
            .resolve(kind.ownerKind, owner, write);
    if (record == null) throw new AccessDeniedException("业务记录不可访问");
    UUID school = record.schoolId();
    if (!actor.schools().contains(school)) throw new AccessDeniedException("业务记录不可访问");
    if (write && !schools.require(school).active()) throw new AccessDeniedException("学校已停用");
    return school;
  }

  private void audit(
      Actor actor, UUID school, UUID owner, UUID attachment, String action, OwnerKind kind) {
    sql.execute(
        "insert into audit.business_attachment_event"
            + "(id,tenant_id,school_id,actor_id,owner_kind,owner_id,attachment_id,action)"
            + " values (?,?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        actor.tenantId(),
        school,
        actor.accountId(),
        kind.name(),
        owner,
        attachment,
        action);
  }

  private BusinessAttachmentView view(org.jooq.Record row) {
    return new BusinessAttachmentView(
        row.get("id", UUID.class),
        row.get("file_id", UUID.class),
        row.get("slot_id", UUID.class),
        row.get("version", Integer.class),
        row.get("original_name", String.class),
        row.get("content_type", String.class),
        row.get("content_size", Long.class),
        row.get("status", String.class),
        row.get("created_at", java.time.OffsetDateTime.class).toString());
  }

  private String digest(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** 同一租户同一内容使用稳定文件 ID 与对象键，业务附件行可安全共享这份不可变内容。 */
  private UUID fileId(UUID tenant, String sha256) {
    return UUID.nameUUIDFromBytes((tenant + ":" + sha256).getBytes(StandardCharsets.US_ASCII));
  }

  private boolean sameOptionalId(UUID requested, UUID stored) {
    return requested == null || requested.equals(stored);
  }

  /** 限量清理超时预留；正式上传和下载的对象网络传输始终在业务事务之外。 */
  private void cleanupPending(UUID tenant) {
    var stale =
        sql.fetch(
            "select actor_id,request_id,object_key from infra.business_attachment_pending"
                + " where tenant_id=? and touched_at < current_timestamp - interval '24 hours'"
                + " order by touched_at limit 3",
            tenant);
    for (var row : stale) {
      String key = row.get("object_key", String.class);
      if (!key.startsWith("business-attachments/" + tenant + "/"))
        throw new IllegalStateException("业务附件对象路径无效");
      sql.execute(
          "delete from infra.business_attachment_pending where tenant_id=? and actor_id=? and request_id=?",
          tenant,
          row.get("actor_id", UUID.class),
          row.get("request_id", UUID.class));
      boolean referenced =
          sql.fetchOne(
                  "select exists(select 1 from infra.business_attachment where tenant_id=? and object_key=?)"
                      + " or exists(select 1 from infra.business_attachment_pending where tenant_id=? and object_key=?)",
                  tenant,
                  key,
                  tenant,
                  key)
              .get(0, Boolean.class);
      if (!referenced) storage.delete(key);
    }
  }

  private String detectContentType(String name, byte[] content) {
    String lower = name.strip().toLowerCase(java.util.Locale.ROOT);
    if (lower.endsWith(".pdf") && startsWith(content, "%PDF-")) return "application/pdf";
    if (lower.endsWith(".png")
        && startsWith(content, new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10}))
      return "image/png";
    if ((lower.endsWith(".jpg") || lower.endsWith(".jpeg"))
        && startsWith(content, new byte[] {(byte) 0xff, (byte) 0xd8, (byte) 0xff}))
      return "image/jpeg";
    if (lower.endsWith(".webp")
        && content.length >= 12
        && startsWith(content, "RIFF")
        && new String(content, 8, 4, StandardCharsets.US_ASCII).equals("WEBP")) return "image/webp";
    if (lower.endsWith(".docx") && startsWith(content, new byte[] {'P', 'K', 3, 4}))
      return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    if (lower.endsWith(".xlsx") && startsWith(content, new byte[] {'P', 'K', 3, 4}))
      return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    if (lower.endsWith(".txt") || lower.endsWith(".csv")) {
      try {
        StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content));
        return lower.endsWith(".csv") ? "text/csv" : "text/plain";
      } catch (CharacterCodingException invalid) {
        throw new IllegalArgumentException("文本附件必须使用 UTF-8");
      }
    }
    throw new IllegalArgumentException("仅允许 PDF、PNG、JPEG、WebP、DOCX、XLSX、TXT 或 CSV 附件");
  }

  private boolean startsWith(byte[] value, String prefix) {
    return startsWith(value, prefix.getBytes(StandardCharsets.US_ASCII));
  }

  private boolean startsWith(byte[] value, byte[] prefix) {
    if (value.length < prefix.length) return false;
    for (int i = 0; i < prefix.length; i++) if (value[i] != prefix[i]) return false;
    return true;
  }

  private void validate(Upload input) {
    if (input == null
        || input.requestId() == null
        || input.name() == null
        || input.name().isBlank()
        || input.name().length() > 200
        || input.name().contains("/")
        || input.name().contains("\\")
        || input.name().strip().equals(".")
        || input.name().strip().equals("..")
        || input.name().codePoints().anyMatch(Character::isISOControl)
        || input.content() == null
        || input.content().length == 0
        || input.content().length > 5 * 1024 * 1024)
      throw new IllegalArgumentException("附件需有有效名称及不超过 5 MB 的允许类型文件");
    if ((input.slotId() == null) != (input.expectedVersion() == null))
      throw new IllegalArgumentException("替换附件必须同时提供附件组和预期版本");
  }

  private void requireInput(OwnerKind kind, UUID owner) {
    if (kind == null || owner == null) throw new IllegalArgumentException("需要附件业务记录");
  }
}
