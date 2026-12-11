package org.teraschool.admissions.api;

/**
 * 手机号判重范围。对外只给命中范围，绝不携带他校客户、校区、归属人等身份信息。
 *
 * <p>NONE 未命中；SAME_SCHOOL 本校已有同号客户（沿用原有重复确认与例外流程）；
 * OTHER_SCHOOL 同租户其他学校已有同号客户，仅作提示，不阻断建档。
 */
public enum DuplicateScope {
  NONE,
  SAME_SCHOOL,
  OTHER_SCHOOL
}
