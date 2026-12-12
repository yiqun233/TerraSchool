package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.TeachingDigestOperations;
import org.teraschool.teaching.api.TeachingDigestOperations.*;

/** 日课表定时推送的配置与手工触发端点（F18-01）。 */
@RestController
@RequestMapping(value = "/api/teaching", produces = "application/json")
class TeachingDigestHttp {
  private final TeachingDigestOperations operations;

  TeachingDigestHttp(TeachingDigestOperations operations) {
    this.operations = operations;
  }

  /** 读取本校推送配置；未配置过时返回默认（开启、20:00、只推教师）。 */
  @GetMapping("/daily-digest-setting")
  DailyDigestSettingView setting(@RequestParam UUID schoolId) {
    return operations.setting(schoolId);
  }

  /** 保存推送配置：开关、推送时间与接收对象。 */
  @PutMapping(value = "/daily-digest-setting", consumes = "application/json")
  DailyDigestSettingView saveSetting(@RequestBody SaveDailyDigestSetting command) {
    return operations.save(command);
  }

  /** 手工触发一次推送：同一天同一学校重复触发幂等，不会重复发通知。 */
  @PostMapping("/daily-digest/run")
  @ResponseStatus(HttpStatus.CREATED)
  DigestRunResult run(@RequestParam UUID schoolId, @RequestParam(required = false) UUID requestId) {
    return operations.run(schoolId, requestId);
  }
}
