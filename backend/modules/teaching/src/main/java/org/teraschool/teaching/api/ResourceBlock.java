package org.teraschool.teaching.api;

import java.util.UUID;

/**
 * 资源不可用时间登记：教师活动/休假或教室预订；teacherId 与 roomId 二选一。
 *
 * <p>新入口应携带 requestId：同一账号、同一请求号和同一事实原样重试返回同一条登记。旧 UI 不传时仍可登记，
 * 同教室/教师同时段只有一条未撤销记录时返回原记录，避免重复占位。教室预订与未来课次重叠时，还必须先调用预览， 携带同一影响令牌并显式 confirmed=true；不重叠时这些字段可为空。
 */
public record ResourceBlock(
    UUID schoolId,
    UUID teacherId,
    UUID roomId,
    String blockDate,
    String startsAt,
    String endsAt,
    String reason,
    UUID requestId,
    String impactToken,
    Boolean confirmed) {

  /** 兼容旧调用：没有请求号、影响令牌和显式继续确认。 */
  public ResourceBlock(
      UUID schoolId,
      UUID teacherId,
      UUID roomId,
      String blockDate,
      String startsAt,
      String endsAt,
      String reason) {
    this(schoolId, teacherId, roomId, blockDate, startsAt, endsAt, reason, null, null, null);
  }
}
