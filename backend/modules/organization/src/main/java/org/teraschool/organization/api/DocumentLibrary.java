package org.teraschool.organization.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 学校共享文档资源库：分类、文档档案与文件版本。
 *
 * <p>分类只停用不删除，历史文档继续引用原分类；文档状态按草稿、已发布、已归档流转，归档是终态。
 * 文件二进制存放在对象存储，本契约只暴露文件名、类型、大小、校验和与上传信息。
 *
 * <p>学校内账号可查阅本校“全校”范围的已发布文档；带校区范围的文档在无校区级数据范围入口时按同校可见处理，
 * 该限制在实现中注释说明，不另造权限体系。未发布与已归档文档只有文档维护者可以查看和下载。
 */
public interface DocumentLibrary {

  /** 分类视图；排序值越小越靠前。 */
  record CategoryView(
      UUID id, UUID schoolId, String name, int sortOrder, boolean active, long version) {}

  /** 新建分类；requestId 是客户端请求身份，同一身份携带不同参数时拒绝。 */
  record CategoryCreate(UUID requestId, String name, Integer sortOrder) {}

  /** 修改分类；版本不一致表示分类已被他人改过。 */
  record CategoryUpdate(Long expectedVersion, String name, Integer sortOrder, Boolean active) {}

  /**
   * 文档视图。
   *
   * <p>{@code visibility} 取 SCHOOL 或 CAMPUS；CAMPUS 时 {@code campusId} 必填，{@code campusName} 仅为展示。
   * {@code currentVersion} 为空表示尚未上传任何版本，此时不能发布。
   */
  record DocumentView(
      UUID id,
      UUID schoolId,
      UUID categoryId,
      String categoryName,
      String title,
      String description,
      String visibility,
      UUID campusId,
      String campusName,
      String status,
      UUID currentVersionId,
      Integer currentVersionNo,
      String currentVersionName,
      Long currentVersionSize,
      int versionCount,
      long version,
      Instant updatedAt) {}

  /** 新建文档；文档创建时处于草稿状态，需先上传版本再发布。 */
  record DocumentCreate(
      UUID requestId,
      String title,
      String description,
      UUID categoryId,
      String visibility,
      UUID campusId) {}

  /** 修改文档元数据；不改变状态与版本文件。 */
  record DocumentUpdate(
      Long expectedVersion,
      String title,
      String description,
      UUID categoryId,
      String visibility,
      UUID campusId) {}

  /** 文件版本；版本号从 1 递增，历史版本保留。 */
  record VersionView(
      UUID id,
      UUID documentId,
      int versionNo,
      String name,
      String contentType,
      long size,
      String sha256,
      UUID uploadedBy,
      Instant uploadedAt,
      boolean current) {}

  /** 上传新版本；requestId 幂等，内容不超过 5MB。 */
  record UploadVersion(UUID requestId, String name, String contentType, byte[] content) {
    @Override
    public String toString() {
      return "UploadVersion[requestId=" + requestId + ", name=" + name + ", content=<redacted>]";
    }
  }

  /** 发布或归档命令；requestId 幂等，已处于目标状态时按成功返回当前文档。 */
  record StatusCommand(UUID requestId) {}

  /** 下载内容；对象键与存储凭据不暴露给调用方。 */
  record DocumentContent(String name, String contentType, byte[] content) {
    @Override
    public String toString() {
      return "DocumentContent[name=" + name + ", content=<redacted>]";
    }
  }

  /** 当前账号可读学校内的分类；维护者可同时读取停用分类。 */
  List<CategoryView> listCategories(UUID schoolId, boolean includeInactive);

  CategoryView createCategory(UUID schoolId, CategoryCreate input);

  CategoryView updateCategory(UUID categoryId, CategoryUpdate input);

  /** 文档列表；维护者可按状态筛选并看到未发布文档，其他账号只看已发布文档。 */
  List<DocumentView> listDocuments(UUID schoolId, UUID categoryId, String status);

  DocumentView createDocument(UUID schoolId, DocumentCreate input);

  DocumentView updateDocument(UUID documentId, DocumentUpdate input);

  List<VersionView> listVersions(UUID documentId);

  VersionView uploadVersion(UUID documentId, UploadVersion input);

  DocumentView publish(UUID documentId, StatusCommand input);

  DocumentView archive(UUID documentId, StatusCommand input);

  DocumentContent download(UUID documentId, UUID versionId);
}
