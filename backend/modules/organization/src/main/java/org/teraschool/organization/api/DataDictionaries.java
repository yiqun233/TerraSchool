package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/** 租户默认及学校补充业务字典；固定系统代码不由此接口修改。 */
public interface DataDictionaries {
  record Item(
      UUID id,
      UUID schoolId,
      String dictionaryCode,
      String itemCode,
      String label,
      int sortOrder,
      boolean active,
      long version,
      boolean tenantDefault) {}

  record TenantCapabilities(boolean canManageTenantDefaults) {}

  record CreateItem(UUID requestId, String itemCode, String label, Integer sortOrder) {}

  record UpdateItem(Long expectedVersion, String label, Integer sortOrder, Boolean active) {}

  record ImportItem(String itemCode, String label, Integer sortOrder) {}

  record ImportRequest(UUID requestId, List<ImportItem> rows) {}

  record ImportResult(int importedCount, boolean replayed) {}

  List<Item> list(UUID schoolId, String dictionaryCode, boolean includeInactive);

  /** 租户默认字典项供所有学校使用；只有覆盖当前租户全部学校的维护者可直接维护。 */
  TenantCapabilities tenantCapabilities();

  List<Item> tenantItems(String dictionaryCode, boolean includeInactive);

  Item create(UUID schoolId, String dictionaryCode, CreateItem command);

  Item createTenant(String dictionaryCode, CreateItem command);

  /** 导入先在页面预览；服务端会重新校验并在单事务中写入全部行。 */
  ImportResult importItems(UUID schoolId, String dictionaryCode, ImportRequest command);

  ImportResult importTenant(String dictionaryCode, ImportRequest command);

  Item update(UUID id, UpdateItem command);
}
