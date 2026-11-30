package org.teraschool.admissions.api;

import java.util.UUID;

public interface ChannelCommands {
  record ChannelCreate(UUID requestId, UUID schoolId, String name) {}

  record ChannelUpdate(String name, Boolean active, Long expectedVersion) {}

  record ChannelAddressUpdate(String address, Long expectedVersion) {}

  /** 两个字段独立更新。省略保留原值，空字符串清空。 */
  record ChannelContactUpdate(String contactName, String contactMethod, Long expectedVersion) {}

  /** 仅显式查看响应使用，普通列表和维护响应不含联系方式。 */
  record ChannelContact(String contactName, String contactMethod, long version) {}

  ChannelQueries.ChannelAddress updateAddress(UUID id, ChannelAddressUpdate command);

  Channel create(ChannelCreate command);

  Channel update(UUID id, ChannelUpdate command);

  Channel updateContact(UUID id, ChannelContactUpdate command);

  ChannelContact revealContact(UUID id);
}
