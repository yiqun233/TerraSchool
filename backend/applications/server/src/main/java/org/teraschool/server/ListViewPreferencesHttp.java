package org.teraschool.server;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.identity.api.ListViewPreferences;
import org.teraschool.identity.api.ListViewPreferences.*;

/** 核心列表偏好按登录主体保存；目标账号和租户均不由客户端指定。 */
@RestController
@RequestMapping(value = "/api/list-view-preferences", produces = "application/json")
class ListViewPreferencesHttp {
  private final ListViewPreferences preferences;

  ListViewPreferencesHttp(ListViewPreferences preferences) {
    this.preferences = preferences;
  }

  @GetMapping("/{viewKey}")
  View get(@PathVariable String viewKey) {
    return preferences.get(viewKey);
  }

  @PutMapping(value = "/{viewKey}/personal", consumes = "application/json")
  View savePersonal(@PathVariable String viewKey, @RequestBody SavePersonal input) {
    return preferences.savePersonal(viewKey, input);
  }

  @PostMapping(value = "/{viewKey}/personal/reset", consumes = "application/json")
  View resetPersonal(@PathVariable String viewKey, @RequestBody ResetPersonal input) {
    return preferences.resetPersonal(viewKey, input);
  }

  @PutMapping(value = "/{viewKey}/roles/{roleId}", consumes = "application/json")
  View saveRoleDefault(
      @PathVariable String viewKey, @PathVariable UUID roleId, @RequestBody SaveRoleDefault input) {
    return preferences.saveRoleDefault(viewKey, roleId, input);
  }
}
