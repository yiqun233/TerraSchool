package org.teraschool.teaching.api;

import java.util.UUID;

/**
 * 某个课次时段的可选教室；容量不足或不在有效期内的教室仍返回并给出原因，由前端提示。
 *
 * <p>停用教室从候选中过滤；{@code reason} 与写入校验共用同一业务事实，对已知停用或不在有效期内的实体教室，实际写入仍由后端硬阻断，不把期间外教室静默过滤掉。
 */
public record RoomOption(
    UUID id,
    String name,
    String code,
    String campusName,
    Integer capacity,
    int lessonsInWindow,
    boolean available,
    String reason) {}
