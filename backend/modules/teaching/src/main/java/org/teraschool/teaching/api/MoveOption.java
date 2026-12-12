package org.teraschool.teaching.api;

/**
 * 调课可行性候选：某个日期与起始时间能否放下该课次。
 *
 * <p>severity 取值：OK 可放、WARN 可放但有提示（通勤不足、校区通勤未维护等）、ERROR 不可放。
 *
 * @param date 目标日期（yyyy-MM-dd）
 * @param startsAt 目标开始时间（HH:mm）
 * @param endsAt 目标结束时间（HH:mm）
 * @param available 是否可放（WARN 也算可放）
 * @param reason 原因码，可放且无提示时为空
 * @param severity OK/WARN/ERROR
 * @param message 中文说明
 */
public record MoveOption(
    String date,
    String startsAt,
    String endsAt,
    boolean available,
    String reason,
    String severity,
    String message) {}
