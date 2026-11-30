package org.teraschool.platform.api;

public final class DocumentUnavailable extends RuntimeException {
  public DocumentUnavailable(Throwable cause) {
    super("合同或收据原件服务暂不可用", cause);
  }
}
