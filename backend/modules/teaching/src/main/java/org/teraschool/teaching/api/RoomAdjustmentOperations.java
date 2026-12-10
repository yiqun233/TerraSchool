package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 教室相关“待调整”课次的查询与逐条处理。
 *
 * <p>待调整是课次之外的独立关联：查询和解除都不改课次状态、时间、教师/教室、课时或历史。解除只关闭关联并留下
 * 处理人、时间和说明，原关联仍可按历史状态查询。学校范围以教务读取/维护权限为准，未授权学校不返回数量或明细。
 */
public interface RoomAdjustmentOperations {
  record AdjustmentView(
      UUID id,
      UUID schoolId,
      UUID lessonId,
      UUID classId,
      String className,
      UUID roomId,
      String roomName,
      String lessonDate,
      String startsAt,
      String endsAt,
      String lessonStatus,
      String reason,
      String source,
      String status,
      String detail,
      String createdAt,
      UUID createdBy,
      String resolvedAt,
      UUID resolvedBy,
      String resolveNote,
      long version) {}

  record AdjustmentPage(List<AdjustmentView> items, int page, int size, long total) {
    public AdjustmentPage {
      items = List.copyOf(items);
    }
  }

  /** 处理/解除一条待调整关联；需要读取时的版本，可选填写处理说明。 */
  record ResolveAdjustment(Long expectedVersion, String note) {}

  AdjustmentPage adjustments(
      UUID schoolId, String status, UUID roomId, UUID lessonId, int page, int size);

  AdjustmentView resolve(UUID id, ResolveAdjustment command);
}
