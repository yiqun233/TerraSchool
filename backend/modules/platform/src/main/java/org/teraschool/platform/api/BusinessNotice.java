package org.teraschool.platform.api;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 供业务模块提交的站内消息事件；只保存经业务权限校验的目标和跳转路径。 */
public record BusinessNotice(
    UUID tenantId,
    UUID schoolId,
    UUID actorId,
    String kind,
    String requiredAction,
    String eventKey,
    String title,
    String body,
    String refType,
    UUID refId,
    String businessUrl,
    String todoKey,
    List<UUID> todoAccountRecipients,
    List<UUID> todoRoleRecipients,
    List<UUID> selfReadRecipients,
    List<UUID> accountRecipients,
    List<UUID> roleRecipients,
    Map<String, String> variables) {
  public BusinessNotice {
    todoAccountRecipients =
        todoAccountRecipients == null ? List.of() : List.copyOf(todoAccountRecipients);
    todoRoleRecipients = todoRoleRecipients == null ? List.of() : List.copyOf(todoRoleRecipients);
    selfReadRecipients = selfReadRecipients == null ? List.of() : List.copyOf(selfReadRecipients);
    accountRecipients = accountRecipients == null ? List.of() : List.copyOf(accountRecipients);
    roleRecipients = roleRecipients == null ? List.of() : List.copyOf(roleRecipients);
    variables = variables == null ? Map.of() : Map.copyOf(variables);
  }
}
