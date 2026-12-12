package org.teraschool.identity.api;

import java.util.UUID;

/**
 * 登录事件写入端口；实现必须自行吞掉失败（只记日志），不能把登录主流程一起打回。
 *
 * <p>调用方只提供账号与网络信息，密码在任何环节都不进入本接口，也不落库。
 */
public interface LoginEventRecorder {
  /** 认证成功：账号 id 已确定，租户与登录名由实现按账号回读。 */
  void succeeded(UUID accountId, String ip, String userAgent);

  /** 认证失败：登录名取自表单；未知账号无法确定租户，实现只记日志并跳过持久化。 */
  void failed(String login, String failureCode, String ip, String userAgent);
}
