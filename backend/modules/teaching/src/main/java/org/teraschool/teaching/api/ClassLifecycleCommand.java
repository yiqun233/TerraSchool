package org.teraschool.teaching.api;

import java.util.UUID;

/** 班级生命周期命令（审核/开班/解锁/结班）：需要幂等请求身份与读取时的班级版本。 */
public record ClassLifecycleCommand(UUID requestId, Long expectedVersion) {}
