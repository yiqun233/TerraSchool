package org.teraschool.server;

import java.util.UUID;

/**
 * 试听转报名命令：预约版本 + 客户转学员所需资料 + 报名所需的价格版本与报名日期。
 *
 * <p>requestId 是本次转化命令的幂等标识；内部派生客户转学员与报名登记各自的请求号，保证重复提交只产生一份学员与一份报名。
 */
public record ConvertTrialBooking(
    UUID requestId,
    Long expectedVersion,
    Long expectedCustomerVersion,
    UUID priceVersionId,
    String enrolledOn,
    UUID campusId,
    String studentName,
    String studentNameEnglish,
    String sex,
    String birthday,
    String certType,
    String certCode,
    String studentPhone,
    String email,
    String customerContactRelation,
    boolean confirmDuplicate) {}
