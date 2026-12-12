package org.teraschool.archive.api;

import java.util.UUID;

/**
 * 学习档案的调用契约。
 *
 * <p>页面、受控任务和未来的外部入口都调用这里；授权、校验、版本与审计在应用服务内完成，HTTP 只是适配层。
 */
public interface StudentCommands {
  StudentCreation create(CreateStudent command);

  /** 客户转化专用。已核实来源和校级开关后，可继承本校有效的当前客户负责人。 */
  StudentCreation createForOwnedCustomer(CreateStudent command);

  /**
   * 客户转化专用：客户资料已由员工核实，建档即为已审核通过，可直接报名。
   *
   * <p>普通新建档案仍为待审；只有经过客户记录核实并建立客户-学员关联的转化，才免去二次审核。
   */
  StudentCreation createApprovedForCustomerConversion(
      CreateStudent command, boolean inheritCustomerOwner);

  StudentProfile update(UUID id, UpdateStudent command);

  /** 只改状态，避免把脱敏值当成权威字段写回。 */
  StudentProfile changeStatus(UUID id, ChangeStudentStatus command);

  /** 审核档案：通过、标记无效或退回待审；REQUEST_ID 保证重放只落一次。 */
  StudentProfile reviewStudent(UUID id, StudentReview command);

  StudentProfile assignOwner(UUID id, AssignStudent command);

  StudentMergeResult merge(UUID sourceStudentId, MergeStudent command);

  StudentMergeResult reverseMerge(UUID sourceStudentId, ReverseStudentMerge command);
}
