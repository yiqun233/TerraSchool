package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

public interface ChannelQueries {
  record ChannelSchoolOption(UUID id, String name, boolean maintainable, boolean canReadContact) {}

  record ChannelCapabilities(List<ChannelSchoolOption> schools) {}

  record ChannelPage(List<Channel> items, int page, int size, boolean hasMore) {}

  /** 仅供角色范围编辑使用；不返回地址或联系人等渠道敏感字段。 */
  record ChannelScopeOption(UUID id, UUID schoolId, String name, boolean active) {}

  record ChannelAddress(UUID id, String address, long version) {}

  ChannelAddress address(UUID id);

  ChannelCapabilities capabilities();

  ChannelPage list(UUID schoolId, int page, int size);

  /** 仅授权管理者可读取其可管理学校内的渠道名称，用于配置角色实体范围。 */
  List<ChannelScopeOption> roleScopeOptions(List<UUID> schoolIds);
}
