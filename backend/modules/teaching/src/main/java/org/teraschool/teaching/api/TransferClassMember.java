package org.teraschool.teaching.api;

import java.util.UUID;

/**
 * 把指定报名转到另一班。
 *
 * <p>同校同课程属于零差价转班，审批单按报名、动作和 0 元金额校验；跨课程或跨校时必须给出目标价格版本，按目标价与报名 冻结价的差额生成补收或退差，审批单金额须等于差额绝对值。
 */
public record TransferClassMember(
    UUID requestId,
    UUID expectedFromClassId,
    UUID toClassId,
    UUID toPriceVersionId,
    UUID approvalId,
    String reason) {}
