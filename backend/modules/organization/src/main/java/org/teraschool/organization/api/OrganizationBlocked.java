package org.teraschool.organization.api;

import java.util.List;

/**
 * 停用/恢复被未结业务阻断时返回的稳定冲突。
 *
 * <p>不能只返回一个“有阻断”字符串：操作人需要按条目定位待付退款、待关闭课次或待处理审批。 阻断不产生副作用，处理完业务后可原样重试。
 */
public class OrganizationBlocked extends RuntimeException {
  private final String code;
  private final List<OrganizationStateCheck.Blocker> blockers;

  public OrganizationBlocked(String code, List<OrganizationStateCheck.Blocker> blockers) {
    super(code);
    this.code = code;
    this.blockers = List.copyOf(blockers == null ? List.of() : blockers);
  }

  public String code() {
    return code;
  }

  public List<OrganizationStateCheck.Blocker> blockers() {
    return blockers;
  }
}
