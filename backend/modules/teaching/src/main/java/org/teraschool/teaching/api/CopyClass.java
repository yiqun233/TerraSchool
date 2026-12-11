package org.teraschool.teaching.api;

import java.util.UUID;

/** 复制班级设置：只需要幂等请求身份；新班名缺省为“原名-副本”。 */
public record CopyClass(UUID requestId, String name) {}
