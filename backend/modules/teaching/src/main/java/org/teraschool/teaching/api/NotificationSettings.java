package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/** 站内消息类型目录、模板与接收人配置的对外端口。 */
public interface NotificationSettings {
  record Recipient(UUID id, String targetType, UUID targetId, String name) {}

  record Candidate(String targetType, UUID targetId, String name) {}

  record SchoolOption(UUID id, String name) {}

  /** 是否可读、可维护，以及可操作的学校。 */
  record Capabilities(boolean canRead, boolean canManage, List<SchoolOption> schools) {
    public Capabilities {
      schools = List.copyOf(schools);
    }
  }

  /**
   * 类型目录项：内置语义（显示名、说明、业务域、查看/维护权限动作）叠加本校启用状态与模板。
   *
   * <p>{@code kind} 是类型代码，{@code version} 是启停配置版本（缺行为 0）， {@code templateVersion} 是模板版本（未配置为 0）。
   */
  record TypeView(
      String kind,
      String label,
      String description,
      String domain,
      String readAction,
      String manageAction,
      boolean active,
      long version,
      String titleTemplate,
      String bodyTemplate,
      int templateVersion,
      int recipientCount,
      List<String> variables) {
    public TypeView {
      variables = List.copyOf(variables);
    }
  }

  record View(
      UUID schoolId,
      String kind,
      String titleTemplate,
      String bodyTemplate,
      int version,
      List<String> variables,
      List<Recipient> additionalRecipients) {
    public View {
      variables = List.copyOf(variables);
      additionalRecipients = List.copyOf(additionalRecipients);
    }
  }

  /** 模板保存：{@code expectedVersion} 为加载时的模板版本，0 表示新建。 */
  record TemplateCommand(
      UUID requestId,
      UUID schoolId,
      String kind,
      String titleTemplate,
      String bodyTemplate,
      Integer expectedVersion) {}

  /** 启停保存：{@code expectedVersion} 为加载时的类型版本，0 表示缺行新建。 */
  record TypeCommand(
      UUID requestId, UUID schoolId, String kind, boolean active, Integer expectedVersion) {}

  record RecipientCommand(
      UUID requestId, UUID schoolId, String kind, String targetType, UUID targetId) {}

  Capabilities capabilities();

  List<TypeView> types(UUID schoolId);

  View get(UUID schoolId, String kind);

  List<SchoolOption> schools();

  List<Candidate> candidates(UUID schoolId, String kind, String search);

  View saveTemplate(TemplateCommand command);

  TypeView saveType(TypeCommand command);

  View addRecipient(RecipientCommand command);

  View removeRecipient(UUID recipientId);
}
