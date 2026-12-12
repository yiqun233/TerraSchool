package org.teraschool.finance.api;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * 差额台账写入契约：课次更正与服务费结算在各自事务内登记待审差额。
 *
 * <p>台账只记录“应回记原财务月的金额与课时差额”，批准后由财务独立复核确认；更正本身对课时的写入仍由教务 更正的落地动作完成，避免同一差额被计两次。来源单据被驳回时调用 {@link
 * #cancelPending} 清掉待审行。
 */
public interface DifferenceLedger {
  String LESSON_CORRECTION = "LESSON_CORRECTION";
  String SERVICE_FEE = "SERVICE_FEE";
  String PRICE_CORRECTION = "PRICE_CORRECTION";

  /** 换课差价：换入与换出课次的时长差 × 单价，换课登记时写入待审。 */
  String LESSON_SWAP = "LESSON_SWAP";

  /** 跨课程/跨校转班差价：目标价与原冻价之差，转班登记时写入待审。 */
  String CLASS_TRANSFER = "CLASS_TRANSFER";

  /** 登记待审差额；同一来源只保留一条，重复登记返回已有记录。 */
  UUID record(RecordDifference command);

  /** 来源单据被驳回时删除尚未审核的差额，避免脏台账。 */
  void cancelPending(String sourceType, UUID sourceId);

  /** 差额入参：金额与课时差为正表示应追加、为负表示应冲减；period 为原财务月（YYYY-MM）。 */
  record RecordDifference(
      UUID schoolId,
      String sourceType,
      UUID sourceId,
      UUID enrollmentId,
      UUID classId,
      String period,
      BigDecimal amountDelta,
      BigDecimal hoursDelta,
      String reason) {}
}
