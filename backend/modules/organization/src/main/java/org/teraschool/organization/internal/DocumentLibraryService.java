package org.teraschool.organization.internal;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.DocumentLibrary;
import org.teraschool.organization.api.DocumentLibrary.*;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.platform.api.ObjectStorage;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 共享文档库实现。
 *
 * <p>权限按动作判定：DOCUMENT_READ 决定可读学校，DOCUMENT_MAINTAIN 决定可维护学校；文档可见性只表达业务范围。 任务约定：CAMPUS
 * 范围文档暂按“同校可见”处理，因为现有校区数据范围只对 ROOM 等既有资源开放， 这里不另造一套资源范围；该限制记录在文档与交付说明中。
 */
@Service
class DocumentLibraryService implements DocumentLibrary {
  private static final long MAX_CONTENT = 5242880L;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolWriteGuard guard;
  private final ObjectStorage storage;

  DocumentLibraryService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolWriteGuard guard,
      ObjectStorage storage) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.guard = guard;
    this.storage = storage;
  }

  private DSLContext privateSql() {
    var settings = (org.jooq.conf.Settings) sql.settings().clone();
    return org.jooq.impl.DSL.using(sql.configuration().derive(settings.withExecuteLogging(false)));
  }

  private String digest(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static Instant instant(Record row, String column) {
    OffsetDateTime value = row.get(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }

  private static void requireSchool(Actor actor, UUID school) {
    if (school == null || !actor.schools().contains(school))
      throw new AccessDeniedException("学校不可访问");
  }

  /** 文档维护者视图；没有维护动作时返回 null，由调用方按读者口径处理。 */
  private Actor maintainerOrNull() {
    try {
      return actors.requireAction("DOCUMENT_MAINTAIN");
    } catch (AccessDeniedException denied) {
      return null;
    }
  }

  private static boolean maintainerIn(Actor maintainer, UUID school) {
    return maintainer != null && maintainer.schools().contains(school);
  }

  private CategoryView categoryView(Record row) {
    return new CategoryView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("sort_order", Integer.class),
        row.get("active", Boolean.class),
        row.get("version", Long.class));
  }

  private DocumentView documentView(Record row) {
    return new DocumentView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("category_id", UUID.class),
        row.get("category_name", String.class),
        row.get("title", String.class),
        row.get("description", String.class),
        row.get("visibility", String.class),
        row.get("campus_id", UUID.class),
        row.get("campus_name", String.class),
        row.get("status", String.class),
        row.get("current_version_id", UUID.class),
        row.get("current_version_no", Integer.class),
        row.get("current_version_name", String.class),
        row.get("current_version_size", Long.class),
        row.get("version_count", Long.class).intValue(),
        row.get("version", Long.class),
        instant(row, "updated_at"));
  }

  private static final String DOCUMENT_SELECT =
      "select d.id,d.school_id,d.category_id,c.name as category_name,d.title,d.description,"
          + "d.visibility,d.campus_id,u.name as campus_name,d.status,d.current_version_id,"
          + "v.version_no as current_version_no,v.original_name as current_version_name,"
          + "v.content_size as current_version_size,"
          + "(select count(*) from organization.document_version x"
          + " where x.tenant_id=d.tenant_id and x.document_id=d.id) as version_count,"
          + "d.version,d.updated_at from organization.document d"
          + " join organization.document_category c"
          + " on c.tenant_id=d.tenant_id and c.id=d.category_id"
          + " left join organization.unit u"
          + " on u.tenant_id=d.tenant_id and u.id=d.campus_id and u.kind='CAMPUS'"
          + " left join organization.document_version v"
          + " on v.tenant_id=d.tenant_id and v.id=d.current_version_id";

  private Record documentRow(UUID tenant, UUID document) {
    return privateSql()
        .fetchOne(DOCUMENT_SELECT + " where d.tenant_id=? and d.id=?", tenant, document);
  }

  @Override
  public List<CategoryView> listCategories(UUID schoolId, boolean includeInactive) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校身份");
    var reader = actors.requireAction("DOCUMENT_READ");
    requireSchool(reader, schoolId);
    var maintainer = maintainerOrNull();
    boolean maintain = maintainerIn(maintainer, schoolId);
    return tx.execute(
        reader.tenantId(),
        () -> {
          var current = actors.requireActionInTransaction("DOCUMENT_READ");
          requireSchool(current, schoolId);
          return privateSql()
              .fetch(
                  "select id,school_id,name,sort_order,active,version from organization.document_category where tenant_id=? and school_id=? and (? or active) order by sort_order,name,id",
                  current.tenantId(),
                  schoolId,
                  maintain && includeInactive)
              .map(this::categoryView);
        });
  }

  @Override
  public CategoryView createCategory(UUID schoolId, CategoryCreate input) {
    if (schoolId == null || input == null || input.requestId() == null || input.name() == null)
      throw new IllegalArgumentException("需要学校、请求身份和分类名称");
    String name = name(input.name());
    int sortOrder = input.sortOrder() == null ? 0 : input.sortOrder();
    if (sortOrder < 0 || sortOrder > 10000) throw new IllegalArgumentException("排序值需在0到10000之间");
    var actor = actors.requireAction("DOCUMENT_MAINTAIN");
    requireSchool(actor, schoolId);
    String fingerprint = "CATEGORY|" + schoolId + "|" + name + "|" + sortOrder;
    try {
      return tx.execute(
          actor.tenantId(),
          () -> {
            guard.lock(actor.tenantId());
            var current = actors.requireActionInTransaction("DOCUMENT_MAINTAIN");
            requireSchool(current, schoolId);
            guard.requireActive(schoolId);
            var request =
                privateSql()
                    .fetchOne(
                        "select fingerprint,category_id from organization.document_category_request where tenant_id=? and actor_id=? and request_id=?",
                        current.tenantId(),
                        current.accountId(),
                        input.requestId());
            if (request != null) {
              if (!fingerprint.equals(request.get("fingerprint", String.class)))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              return categoryView(
                  category(current.tenantId(), request.get("category_id", UUID.class)));
            }
            if (privateSql()
                    .fetchOne(
                        "select 1 from organization.document_category where tenant_id=? and school_id=? and name=?",
                        current.tenantId(),
                        schoolId,
                        name)
                != null) throw new OrganizationConflict("CATEGORY_NAME_TAKEN");
            var row =
                privateSql()
                    .fetchOne(
                        "insert into organization.document_category(tenant_id,school_id,name,sort_order) values (?,?,?,?) returning id,school_id,name,sort_order,active,version",
                        current.tenantId(),
                        schoolId,
                        name,
                        sortOrder);
            UUID id = row.get("id", UUID.class);
            privateSql()
                .execute(
                    "insert into organization.document_category_request(tenant_id,actor_id,request_id,fingerprint,category_id) values (?,?,?,?,?)",
                    current.tenantId(),
                    current.accountId(),
                    input.requestId(),
                    fingerprint,
                    id);
            audit(current, schoolId, null, null, "CATEGORY_CREATED");
            return categoryView(row);
          });
    } catch (DuplicateKeyException taken) {
      throw new OrganizationConflict("CATEGORY_NAME_TAKEN");
    }
  }

  @Override
  public CategoryView updateCategory(UUID categoryId, CategoryUpdate input) {
    if (categoryId == null || input == null || input.expectedVersion() == null)
      throw new IllegalArgumentException("需要分类身份和版本");
    var actor = actors.requireAction("DOCUMENT_MAINTAIN");
    try {
      return tx.execute(
          actor.tenantId(),
          () -> {
            guard.lock(actor.tenantId());
            var current = actors.requireActionInTransaction("DOCUMENT_MAINTAIN");
            var row =
                privateSql()
                    .fetchOne(
                        "select id,school_id,name,sort_order,active,version from organization.document_category where tenant_id=? and id=? for update",
                        current.tenantId(),
                        categoryId);
            if (row == null) throw new AccessDeniedException("分类不可访问");
            UUID school = row.get("school_id", UUID.class);
            requireSchool(current, school);
            guard.requireActive(school);
            if (row.get("version", Long.class).longValue() != input.expectedVersion())
              throw new OrganizationConflict("VERSION_CONFLICT");
            String name = input.name() == null ? row.get("name", String.class) : name(input.name());
            int sortOrder =
                input.sortOrder() == null
                    ? row.get("sort_order", Integer.class)
                    : input.sortOrder();
            if (sortOrder < 0 || sortOrder > 10000)
              throw new IllegalArgumentException("排序值需在0到10000之间");
            boolean active =
                input.active() == null ? row.get("active", Boolean.class) : input.active();
            if (name.equals(row.get("name", String.class))
                && sortOrder == row.get("sort_order", Integer.class)
                && active == row.get("active", Boolean.class)) return categoryView(row);
            var updated =
                privateSql()
                    .fetchOne(
                        "update organization.document_category set name=?,sort_order=?,active=?,version=version+1 where tenant_id=? and id=? and version=? returning id,school_id,name,sort_order,active,version",
                        name,
                        sortOrder,
                        active,
                        current.tenantId(),
                        categoryId,
                        input.expectedVersion());
            if (updated == null) throw new OrganizationConflict("VERSION_CONFLICT");
            audit(current, school, null, null, "CATEGORY_UPDATED");
            return categoryView(updated);
          });
    } catch (DuplicateKeyException taken) {
      throw new OrganizationConflict("CATEGORY_NAME_TAKEN");
    }
  }

  @Override
  public List<DocumentView> listDocuments(UUID schoolId, UUID categoryId, String status) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校身份");
    String normalized = status == null ? null : status.strip().toUpperCase(Locale.ROOT);
    if (normalized != null
        && !normalized.isEmpty()
        && !List.of("DRAFT", "PUBLISHED", "ARCHIVED").contains(normalized))
      throw new IllegalArgumentException("无效文档状态");
    if (normalized != null && normalized.isEmpty()) normalized = null;
    var reader = actors.requireAction("DOCUMENT_READ");
    requireSchool(reader, schoolId);
    var maintainer = maintainerOrNull();
    boolean maintain = maintainerIn(maintainer, schoolId);
    String statusFilter = normalized;
    return tx.execute(
        reader.tenantId(),
        () -> {
          var current = actors.requireActionInTransaction("DOCUMENT_READ");
          requireSchool(current, schoolId);
          return privateSql()
              .fetch(
                  DOCUMENT_SELECT
                      + " where d.tenant_id=? and d.school_id=? and (d.status='PUBLISHED' or ?)"
                      + " and (?::uuid is null or d.category_id=?::uuid)"
                      + " and (?::varchar is null or d.status=?::varchar)"
                      + " order by d.updated_at desc,d.id limit 200",
                  current.tenantId(),
                  schoolId,
                  maintain,
                  categoryId,
                  categoryId,
                  statusFilter,
                  statusFilter)
              .map(this::documentView);
        });
  }

  @Override
  public DocumentView createDocument(UUID schoolId, DocumentCreate input) {
    if (schoolId == null
        || input == null
        || input.requestId() == null
        || input.categoryId() == null) throw new IllegalArgumentException("需要学校、请求身份和分类");
    String title = title(input.title());
    String description = description(input.description());
    var scope = scope(input.visibility(), input.campusId());
    var actor = actors.requireAction("DOCUMENT_MAINTAIN");
    requireSchool(actor, schoolId);
    String fingerprint =
        "DOCUMENT|"
            + schoolId
            + "|"
            + title
            + "|"
            + description
            + "|"
            + input.categoryId()
            + "|"
            + scope.visibility()
            + "|"
            + scope.campusId();
    return tx.execute(
        actor.tenantId(),
        () -> {
          guard.lock(actor.tenantId());
          var current = actors.requireActionInTransaction("DOCUMENT_MAINTAIN");
          requireSchool(current, schoolId);
          guard.requireActive(schoolId);
          var request =
              privateSql()
                  .fetchOne(
                      "select fingerprint,document_id from organization.document_request where tenant_id=? and actor_id=? and request_id=?",
                      current.tenantId(),
                      current.accountId(),
                      input.requestId());
          if (request != null) {
            if (!fingerprint.equals(request.get("fingerprint", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            return documentView(
                documentRow(current.tenantId(), request.get("document_id", UUID.class)));
          }
          requireActiveCategory(current.tenantId(), schoolId, input.categoryId());
          requireCampus(current.tenantId(), schoolId, scope.campusId());
          var row =
              privateSql()
                  .fetchOne(
                      "insert into organization.document(tenant_id,school_id,category_id,title,description,visibility,campus_id,campus_kind,created_by) values (?,?,?,?,?,?,?,?,?) returning id",
                      current.tenantId(),
                      schoolId,
                      input.categoryId(),
                      title,
                      description,
                      scope.visibility(),
                      scope.campusId(),
                      scope.campusId() == null ? null : "CAMPUS",
                      current.accountId());
          UUID id = row.get("id", UUID.class);
          privateSql()
              .execute(
                  "insert into organization.document_request(tenant_id,actor_id,request_id,action,fingerprint,document_id) values (?,?,?,'CREATE',?,?)",
                  current.tenantId(),
                  current.accountId(),
                  input.requestId(),
                  fingerprint,
                  id);
          audit(current, schoolId, id, null, "DOCUMENT_CREATED");
          return documentView(documentRow(current.tenantId(), id));
        });
  }

  @Override
  public DocumentView updateDocument(UUID documentId, DocumentUpdate input) {
    if (documentId == null || input == null || input.expectedVersion() == null)
      throw new IllegalArgumentException("需要文档身份和版本");
    var actor = actors.requireAction("DOCUMENT_MAINTAIN");
    return tx.execute(
        actor.tenantId(),
        () -> {
          guard.lock(actor.tenantId());
          var current = actors.requireActionInTransaction("DOCUMENT_MAINTAIN");
          var row =
              privateSql()
                  .fetchOne(
                      "select id,school_id,category_id,title,description,visibility,campus_id,status,version from organization.document where tenant_id=? and id=? for update",
                      current.tenantId(),
                      documentId);
          if (row == null) throw new AccessDeniedException("文档不可访问");
          UUID school = row.get("school_id", UUID.class);
          requireSchool(current, school);
          guard.requireActive(school);
          if (row.get("version", Long.class).longValue() != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          if ("ARCHIVED".equals(row.get("status", String.class)))
            throw new OrganizationConflict("DOCUMENT_ARCHIVED");
          String title =
              input.title() == null ? row.get("title", String.class) : title(input.title());
          String description =
              input.description() == null
                  ? row.get("description", String.class)
                  : description(input.description());
          UUID categoryId =
              input.categoryId() == null ? row.get("category_id", UUID.class) : input.categoryId();
          var scope =
              input.visibility() == null && input.campusId() == null
                  ? new Scope(row.get("visibility", String.class), row.get("campus_id", UUID.class))
                  : scope(
                      input.visibility() == null
                          ? row.get("visibility", String.class)
                          : input.visibility(),
                      input.campusId());
          if (title.equals(row.get("title", String.class))
              && description.equals(row.get("description", String.class))
              && categoryId.equals(row.get("category_id", UUID.class))
              && scope.visibility().equals(row.get("visibility", String.class))
              && java.util.Objects.equals(scope.campusId(), row.get("campus_id", UUID.class)))
            return documentView(documentRow(current.tenantId(), documentId));
          requireActiveCategory(current.tenantId(), school, categoryId);
          requireCampus(current.tenantId(), school, scope.campusId());
          var updated =
              privateSql()
                  .fetchOne(
                      "update organization.document set title=?,description=?,category_id=?,visibility=?,campus_id=?,campus_kind=?,version=version+1,updated_at=current_timestamp where tenant_id=? and id=? and version=? returning id",
                      title,
                      description,
                      categoryId,
                      scope.visibility(),
                      scope.campusId(),
                      scope.campusId() == null ? null : "CAMPUS",
                      current.tenantId(),
                      documentId,
                      input.expectedVersion());
          if (updated == null) throw new OrganizationConflict("VERSION_CONFLICT");
          audit(current, school, documentId, null, "DOCUMENT_UPDATED");
          return documentView(documentRow(current.tenantId(), documentId));
        });
  }

  @Override
  public List<VersionView> listVersions(UUID documentId) {
    if (documentId == null) throw new IllegalArgumentException("需要文档身份");
    var reader = actors.requireAction("DOCUMENT_READ");
    return tx.execute(
        reader.tenantId(),
        () -> {
          var current = actors.requireActionInTransaction("DOCUMENT_READ");
          var document = visibleDocument(current, documentId);
          var maintainer = maintainerOrNull();
          if (!visibleToReader(current, maintainer, document))
            throw new AccessDeniedException("文档不可访问");
          return privateSql()
              .fetch(
                  "select id,document_id,version_no,original_name,content_type,content_size,sha256,actor_id,created_at from organization.document_version where tenant_id=? and document_id=? order by version_no desc limit 100",
                  current.tenantId(),
                  documentId)
              .map(
                  row ->
                      new VersionView(
                          row.get("id", UUID.class),
                          row.get("document_id", UUID.class),
                          row.get("version_no", Integer.class),
                          row.get("original_name", String.class),
                          row.get("content_type", String.class),
                          row.get("content_size", Long.class),
                          row.get("sha256", String.class),
                          row.get("actor_id", UUID.class),
                          instant(row, "created_at"),
                          row.get("id", UUID.class)
                              .equals(document.get("current_version_id", UUID.class))));
        });
  }

  @Override
  public VersionView uploadVersion(UUID documentId, UploadVersion input) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager
        .isActualTransactionActive()) throw new IllegalStateException("文档上传不能嵌入外层事务");
    if (documentId == null
        || input == null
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
        || input.content().length > MAX_CONTENT)
      throw new IllegalArgumentException("文件需有有效名称、请求身份及不超过5MB的内容");
    var actor = actors.requireAction("DOCUMENT_MAINTAIN");
    if (!storage.configured()) throw new OrganizationConflict("STORAGE_NOT_CONFIGURED");
    String name = input.name().strip();
    String contentType = contentType(input.contentType());
    String sha = digest(input.content());
    String key =
        "teraschool/documents/"
            + actor.tenantId()
            + "/"
            + documentId
            + "/"
            + actor.accountId()
            + "/"
            + input.requestId();
    VersionView completed =
        tx.execute(
            actor.tenantId(),
            () -> {
              guard.lock(actor.tenantId());
              var current = actors.requireActionInTransaction("DOCUMENT_MAINTAIN");
              var document = documentRowForWrite(current, documentId);
              var replay = committedVersion(current, documentId, input.requestId(), name, sha);
              if (replay != null) return replay;
              var pending =
                  privateSql()
                      .fetchOne(
                          "select document_id,original_name,sha256 from organization.document_upload_pending where tenant_id=? and actor_id=? and request_id=?",
                          current.tenantId(),
                          current.accountId(),
                          input.requestId());
              if (pending != null
                  && (!documentId.equals(pending.get("document_id", UUID.class))
                      || !name.equals(pending.get("original_name", String.class))
                      || !sha.equals(pending.get("sha256", String.class))))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              if (pending == null)
                privateSql()
                    .execute(
                        "insert into organization.document_upload_pending(tenant_id,actor_id,request_id,document_id,object_key,original_name,sha256) values (?,?,?,?,?,?,?)",
                        current.tenantId(),
                        current.accountId(),
                        input.requestId(),
                        documentId,
                        key,
                        name,
                        sha);
              else
                sql.execute(
                    "update organization.document_upload_pending set touched_at=current_timestamp where tenant_id=? and actor_id=? and request_id=?",
                    current.tenantId(),
                    current.accountId(),
                    input.requestId());
              return null;
            });
    if (completed != null) return completed;
    return tx.execute(
        actor.tenantId(),
        () -> {
          guard.lock(actor.tenantId());
          var current = actors.requireActionInTransaction("DOCUMENT_MAINTAIN");
          var document = documentRowForWrite(current, documentId);
          UUID school = document.get("school_id", UUID.class);
          var existing = committedVersion(current, documentId, input.requestId(), name, sha);
          if (existing != null) {
            sql.execute(
                "delete from organization.document_upload_pending where tenant_id=? and actor_id=? and request_id=?",
                current.tenantId(),
                current.accountId(),
                input.requestId());
            return existing;
          }
          if (sql.fetchOne(
                  "select 1 from organization.document_upload_pending where tenant_id=? and actor_id=? and request_id=?",
                  current.tenantId(),
                  current.accountId(),
                  input.requestId())
              == null) throw new OrganizationConflict("UPLOAD_RESERVATION_EXPIRED");
          cleanupPending(current.tenantId());
          int versionNo =
              privateSql()
                  .fetchOne(
                      "select coalesce(max(version_no),0)+1 from organization.document_version where tenant_id=? and document_id=?",
                      current.tenantId(),
                      documentId)
                  .get(0, Integer.class);
          storage.put(key, input.content(), contentType);
          var row =
              privateSql()
                  .fetchOne(
                      "insert into organization.document_version(tenant_id,school_id,document_id,version_no,object_key,original_name,content_type,content_size,sha256,actor_id,request_id) values (?,?,?,?,?,?,?,?,?,?,?) returning id,document_id,version_no,original_name,content_type,content_size,sha256,actor_id,created_at",
                      current.tenantId(),
                      school,
                      documentId,
                      versionNo,
                      key,
                      name,
                      contentType,
                      input.content().length,
                      sha,
                      current.accountId(),
                      input.requestId());
          privateSql()
              .execute(
                  "update organization.document set current_version_id=?,version=version+1,updated_at=current_timestamp where tenant_id=? and id=?",
                  row.get("id", UUID.class),
                  current.tenantId(),
                  documentId);
          audit(
              current, school, documentId, row.get("id", UUID.class), "DOCUMENT_VERSION_UPLOADED");
          sql.execute(
              "delete from organization.document_upload_pending where tenant_id=? and actor_id=? and request_id=?",
              current.tenantId(),
              current.accountId(),
              input.requestId());
          return new VersionView(
              row.get("id", UUID.class),
              row.get("document_id", UUID.class),
              row.get("version_no", Integer.class),
              row.get("original_name", String.class),
              row.get("content_type", String.class),
              row.get("content_size", Long.class),
              row.get("sha256", String.class),
              row.get("actor_id", UUID.class),
              instant(row, "created_at"),
              true);
        });
  }

  private VersionView committedVersion(
      Actor actor, UUID document, UUID request, String name, String sha) {
    var row =
        privateSql()
            .fetchOne(
                "select id,document_id,version_no,original_name,content_type,content_size,sha256,actor_id,created_at from organization.document_version where tenant_id=? and actor_id=? and request_id=?",
                actor.tenantId(),
                actor.accountId(),
                request);
    if (row == null) return null;
    if (!document.equals(row.get("document_id", UUID.class))
        || !name.equals(row.get("original_name", String.class))
        || !sha.equals(row.get("sha256", String.class)))
      throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
    return new VersionView(
        row.get("id", UUID.class),
        row.get("document_id", UUID.class),
        row.get("version_no", Integer.class),
        row.get("original_name", String.class),
        row.get("content_type", String.class),
        row.get("content_size", Long.class),
        row.get("sha256", String.class),
        row.get("actor_id", UUID.class),
        instant(row, "created_at"),
        true);
  }

  /** 机构锁内仅清理超过一天、没有持久版本引用的预留；失败保留预留下次重试。 */
  private void cleanupPending(UUID tenant) {
    var stale =
        sql.fetch(
            "select actor_id,request_id,object_key from organization.document_upload_pending p where tenant_id=? and touched_at < current_timestamp - interval '24 hours' and not exists (select 1 from organization.document_version v where v.object_key=p.object_key) order by touched_at limit 3",
            tenant);
    for (var row : stale) {
      String key = row.get("object_key", String.class);
      if (!key.startsWith("teraschool/documents/" + tenant + "/"))
        throw new IllegalStateException("文档对象路径无效");
      storage.delete(key);
      sql.execute(
          "delete from organization.document_upload_pending where tenant_id=? and actor_id=? and request_id=?",
          tenant,
          row.get("actor_id", UUID.class),
          row.get("request_id", UUID.class));
    }
  }

  @Override
  public DocumentView publish(UUID documentId, StatusCommand input) {
    return transition(documentId, input, "PUBLISHED");
  }

  @Override
  public DocumentView archive(UUID documentId, StatusCommand input) {
    return transition(documentId, input, "ARCHIVED");
  }

  private DocumentView transition(UUID documentId, StatusCommand input, String target) {
    if (documentId == null || input == null || input.requestId() == null)
      throw new IllegalArgumentException("需要文档身份和请求身份");
    var actor = actors.requireAction("DOCUMENT_MAINTAIN");
    String action = "PUBLISHED".equals(target) ? "PUBLISH" : "ARCHIVE";
    String fingerprint = action + "|" + documentId;
    return tx.execute(
        actor.tenantId(),
        () -> {
          guard.lock(actor.tenantId());
          var current = actors.requireActionInTransaction("DOCUMENT_MAINTAIN");
          var request =
              privateSql()
                  .fetchOne(
                      "select fingerprint,document_id from organization.document_request where tenant_id=? and actor_id=? and request_id=?",
                      current.tenantId(),
                      current.accountId(),
                      input.requestId());
          if (request != null) {
            if (!fingerprint.equals(request.get("fingerprint", String.class))
                || !documentId.equals(request.get("document_id", UUID.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            var replay = documentRow(current.tenantId(), documentId);
            if (replay == null) throw new AccessDeniedException("文档不可访问");
            requireSchool(current, replay.get("school_id", UUID.class));
            return documentView(replay);
          }
          var document = documentRowForWrite(current, documentId);
          UUID school = document.get("school_id", UUID.class);
          String status = document.get("status", String.class);
          if (target.equals(status))
            return documentView(documentRow(current.tenantId(), documentId));
          if ("ARCHIVED".equals(status)) throw new OrganizationConflict("DOCUMENT_ARCHIVED");
          if ("PUBLISHED".equals(target) && document.get("current_version_id", UUID.class) == null)
            throw new OrganizationConflict("DOCUMENT_VERSION_REQUIRED");
          privateSql()
              .execute(
                  "update organization.document set status=?,version=version+1,updated_at=current_timestamp where tenant_id=? and id=?",
                  target,
                  current.tenantId(),
                  documentId);
          privateSql()
              .execute(
                  "insert into organization.document_request(tenant_id,actor_id,request_id,action,fingerprint,document_id) values (?,?,?,?,?,?)",
                  current.tenantId(),
                  current.accountId(),
                  input.requestId(),
                  action,
                  fingerprint,
                  documentId);
          audit(
              current,
              school,
              documentId,
              null,
              "PUBLISHED".equals(target) ? "DOCUMENT_PUBLISHED" : "DOCUMENT_ARCHIVED");
          return documentView(documentRow(current.tenantId(), documentId));
        });
  }

  @Override
  public DocumentContent download(UUID documentId, UUID versionId) {
    if (documentId == null || versionId == null) throw new IllegalArgumentException("需要文档和版本身份");
    var reader = actors.requireAction("DOCUMENT_READ");
    if (!storage.configured()) throw new OrganizationConflict("STORAGE_NOT_CONFIGURED");
    return tx.execute(
        reader.tenantId(),
        () -> {
          var current = actors.requireActionInTransaction("DOCUMENT_READ");
          var row =
              privateSql()
                  .fetchOne(
                      "select d.id,d.school_id,d.status,v.id as version_id,v.object_key,v.original_name,v.content_type,v.content_size,v.sha256 from organization.document d join organization.document_version v on v.tenant_id=d.tenant_id and v.document_id=d.id where d.tenant_id=? and d.id=? and v.id=?",
                      current.tenantId(),
                      documentId,
                      versionId);
          if (row == null) throw new AccessDeniedException("文档不可访问");
          UUID school = row.get("school_id", UUID.class);
          requireSchool(current, school);
          var maintainer = maintainerOrNull();
          if (!"PUBLISHED".equals(row.get("status", String.class))
              && !maintainerIn(maintainer, school)) throw new AccessDeniedException("文档不可访问");
          byte[] bytes = storage.get(row.get("object_key", String.class));
          if (bytes.length != row.get("content_size", Long.class)
              || !digest(bytes).equals(row.get("sha256", String.class)))
            throw new IllegalStateException("文档内容校验失败");
          audit(current, school, documentId, versionId, "DOCUMENT_DOWNLOADED");
          return new DocumentContent(
              row.get("original_name", String.class), row.get("content_type", String.class), bytes);
        });
  }

  private Record category(UUID tenant, UUID id) {
    var row =
        privateSql()
            .fetchOne(
                "select id,school_id,name,sort_order,active,version from organization.document_category where tenant_id=? and id=?",
                tenant,
                id);
    if (row == null) throw new AccessDeniedException("分类不可访问");
    return row;
  }

  private Record documentRowForWrite(Actor actor, UUID documentId) {
    var row =
        privateSql()
            .fetchOne(
                "select id,school_id,title,description,category_id,visibility,campus_id,status,current_version_id,version from organization.document where tenant_id=? and id=? for update",
                actor.tenantId(),
                documentId);
    if (row == null) throw new AccessDeniedException("文档不可访问");
    UUID school = row.get("school_id", UUID.class);
    requireSchool(actor, school);
    guard.requireActive(school);
    if ("ARCHIVED".equals(row.get("status", String.class)))
      throw new OrganizationConflict("DOCUMENT_ARCHIVED");
    return row;
  }

  private Record visibleDocument(Actor actor, UUID documentId) {
    var row =
        privateSql()
            .fetchOne(
                "select id,school_id,status,current_version_id from organization.document where tenant_id=? and id=?",
                actor.tenantId(),
                documentId);
    if (row == null) throw new AccessDeniedException("文档不可访问");
    requireSchool(actor, row.get("school_id", UUID.class));
    return row;
  }

  private boolean visibleToReader(Actor reader, Actor maintainer, Record document) {
    if ("PUBLISHED".equals(document.get("status", String.class))) return true;
    return maintainerIn(maintainer, document.get("school_id", UUID.class));
  }

  private void requireActiveCategory(UUID tenant, UUID school, UUID category) {
    if (privateSql()
            .fetchOne(
                "select 1 from organization.document_category where tenant_id=? and school_id=? and id=? and active",
                tenant,
                school,
                category)
        == null) throw new OrganizationConflict("CATEGORY_UNAVAILABLE");
  }

  private void requireCampus(UUID tenant, UUID school, UUID campus) {
    if (campus == null) return;
    if (privateSql()
            .fetchOne(
                "select 1 from organization.unit where tenant_id=? and id=? and school_id=? and kind='CAMPUS' and active",
                tenant,
                campus,
                school)
        == null) throw new OrganizationConflict("CAMPUS_UNAVAILABLE");
  }

  private static String name(String raw) {
    String value = raw == null ? "" : raw.strip();
    if (value.isEmpty() || value.length() > 100)
      throw new IllegalArgumentException("分类名称需为1到100个字符");
    return value;
  }

  private static String title(String raw) {
    String value = raw == null ? "" : raw.strip();
    if (value.isEmpty() || value.length() > 200)
      throw new IllegalArgumentException("文档标题需为1到200个字符");
    return value;
  }

  private static String description(String raw) {
    String value = raw == null ? "" : raw.strip();
    if (value.length() > 2000) throw new IllegalArgumentException("文档说明不超过2000个字符");
    return value;
  }

  private record Scope(String visibility, UUID campusId) {}

  private static Scope scope(String visibility, UUID campusId) {
    String value = visibility == null ? "SCHOOL" : visibility.strip().toUpperCase(Locale.ROOT);
    if (!"SCHOOL".equals(value) && !"CAMPUS".equals(value))
      throw new IllegalArgumentException("可见范围只能是SCHOOL或CAMPUS");
    if ("SCHOOL".equals(value)) return new Scope(value, null);
    if (campusId == null) throw new IllegalArgumentException("校区范围文档需要指定校区");
    return new Scope(value, campusId);
  }

  private static String contentType(String raw) {
    String value = raw == null ? "" : raw.strip();
    if (value.isEmpty()) return "application/octet-stream";
    if (value.length() > 120 || value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("文件类型无效");
    return value;
  }

  private void audit(Actor actor, UUID school, UUID document, UUID version, String action) {
    sql.execute(
        "insert into audit.document_event(id,tenant_id,school_id,actor_id,document_id,version_id,action) values (uuidv7(),?,?,?,?,?,?)",
        actor.tenantId(),
        school,
        actor.accountId(),
        document,
        version,
        action);
  }
}
