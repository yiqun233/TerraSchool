import { SessionExpired } from "../../shared/http";

const problems: Record<string, string> = {
  PAYMENT_PURPOSE_REQUIRED: "请选定金或学费，再确认收款。",
  SIGNED_CONTRACT_REQUIRED: "这所学校要求先归档本报名的已签合同。",
  PAYMENT_REQUIRED_HOLD: "当前实付或可用定金未达到留位门槛。",
  PAYMENT_REQUIRED_JOIN: "当前实付未达到入班或正式约课门槛。",
  PAYMENT_REQUIRED_START: "有到课学员未达到上课付款门槛，且无可用放行。",
  RECEIPT_REVIEW_REQUIRED: "该校要求财务先审核这笔实收。",
  RECEIPT_VOID_REASON_REQUIRED: "收款已开正式收据，请填写作废原因。",
  RECEIPT_HAS_REFUNDS: "原收款已有退款记录，请核对退款流水。",
  RECEIPT_NOT_BANK: "只有银行转账收款才能清账。",
  RECEIPT_NOT_CONFIRMED: "只有已确认的收款才能清账或分配。",
  RECEIPT_ALREADY_CLEARED: "这笔收款已经清账，不能重复清账。",
  BANK_ACCOUNT_REQUIRED: "银行转账收款必须选择本校启用中的银行账号。",
  BANK_ACCOUNT_NUMBER_EXISTS: "同一学校已有相同账号，请核对后重试。",
  BANK_ACCOUNT_INACTIVE: "该银行账号已停用，请选择启用中的账号。",
  BANK_ACCOUNT_INACTIVE_CANNOT_DEFAULT: "停用的账号不能设为默认。",
  BANK_ACCOUNT_SCHOOL_MISMATCH: "银行账号不属于这所学校。",
  BANK_ACCOUNT_NOT_FOUND: "找不到该银行账号，请刷新后重试。",
  REFUND_SOURCE_REQUIRED: "有多张关联收据，请先选择本笔退款对应的原收款。",
  REFUND_SOURCE_INSUFFICIENT: "这笔收款可退金额不足，请选正确来源或分笔退款。",
  SERVICE_FEE_ITEM_REFUND_EXCEEDS_REMAINING:
    "退费金额超过该服务费项目的可退余额。",
  SERVICE_FEE_REFUND_EXCEEDS_REMAINING:
    "退费金额超过该报名剩余的服务费可退额。",
  SERVICE_FEE_ITEM_ALREADY_CONSUMED:
    "该项目已有消费记录，本校规则禁止继续退款。",
  SERVICE_FEE_ITEM_REQUIRED: "请先明确要退的服务费项目。",
  TEACHER_NOT_QUALIFIED_FOR_COURSE:
    "教师没有本课程的可授资质，请核对教师资料。",
  PRICE_COURSE_SNAPSHOT_REQUIRED:
    "此旧价格版本缺少课程快照，请重新发布价格版本。",
  PRICE_COURSE_HOURS_MISMATCH: "产品课程课时与价格版本总课时不一致。",
  BUSINESS_DOCUMENT_UNAVAILABLE: "PDF 渲染或原件存储暂不可用，请稍后重试。",
  VERSION_CONFLICT: "数据已更新，请刷新后重新操作。",
  SCHOOL_CLOSED: "该日期为学校停课日，请选择其他日期。",
  CLASS_REST_DAY_CONFLICT: "该日期是这个班级的休息日，请选择其他日期。",
  CLASS_REST_DAY_EXISTS: "该日期已经是这个班级的休息日。",
  CLASS_REST_DAY_NOT_FOUND: "这条班级休息日已不存在，请刷新后重试。",
  CLASS_NOT_ACTIVE: "班级当前状态不允许该操作，请核对班级状态后重试。",
  TEACHER_AVAILABILITY: "该时段不在教师可授时段内。",
  TEACHER_AVAILABILITY_EXISTS: "这名教师已有完全相同的可授时段模板。",
  TEACHER_AVAILABILITY_NOT_FOUND: "这条可授时段已不存在，请刷新后重试。",
  TEACHER_AVAILABILITY_SOURCE_EMPTY: "来源教师还没有可复制的可授时段模板。",
  TEACHER_INACTIVE: "该教师已停用，不能维护可授时段。",
  TEACHER_NOT_FOUND: "找不到该教师，请刷新后重试。",
  CAMPUS_NOT_FOUND: "找不到该校区，请刷新后重试。",
  FREE_SLOT_DATE_RANGE_INVALID: "开始日期不能晚于结束日期。",
  FREE_SLOT_DATE_RANGE_TOO_LONG: "空闲查询一次最多 62 天，请缩小日期范围。",
  FREE_SLOT_RESULT_TOO_LARGE:
    "空闲查询结果过多，请缩小日期范围或指定教师/教室。",
  LESSON_OUTSIDE_CLASS_PLAN: "该日期超出班级的计划开课范围。",
  LESSON_OUTSIDE_MINUTE_SPACE: "课次时间不在学校上课时段模板内。",
  TIME_OUTSIDE_MINUTE_SPACE: "该时段不在学校上课时段模板内。",
  CLASS_PLAN_EXCLUDES_PENDING_LESSON:
    "新计划日期未覆盖现有待上课的课次，请先调整课次。",
  STUDENT_DISTANCE_CLASH: "学员两节课之间的跨校区通勤时间不足。",
  TEACHER_DISTANCE_CLASH: "教师两节课之间的跨校区通勤时间不足。",
  CAMPUS_DISTANCE_UNSET: "校区之间的通勤时间尚未维护。",
  ROOM_SEAT_NOT_ENOUGH: "教室容纳不下当前在班学员。",
  SWAP_SEARCH_TIMEOUT: "搜索超过时间上限，请缩短日期范围后再试。",
  SWAP_SEARCH_BUSY: "当前搜索较多，请稍后再试。",
  PUBLISHED_LESSON_RESOURCES_REQUIRED: "已发布课次必须保留课程和教师。",
  CONTRACT_ALREADY_SIGNED:
    "已签合同已归档，请为新的签署内容生成或登记另一份合同。",
  SEAT_ALREADY_HELD: "该报名已经留位。调整期限前请先释放原留位。",
  CLASS_CAPACITY_REACHED: "当前在班及有效留位已占满名额。",
  CANCELLATION_PREVIEW_CHANGED: "名单或取消情形已经变化，请重新预览。",
  LESSON_ALREADY_STARTED: "课次已到开始时间，请通过考勤处理缺勤或请假。",
  LESSON_ALREADY_HAS_ATTENDANCE: "课次已有考勤记录，请先核对考勤。",
  LESSON_NOT_PUBLISHED: "课次当前不处于已发布状态，请刷新后操作。",
  GROUP_LEARNER_USE_ATTENDANCE: "班课单个学员请假请通过考勤处理。",
  MAKEUP_REQUIRES_ABSENCE:
    "原课次已无可安排的补课名额，请核对已排补课和换课记录。",
  MAKEUP_DATE_MUST_FOLLOW_SOURCE: "补课日期必须晚于原课日期。",
  TEACHER_CLASH: "教师在该时段已有课次，请调整时间。",
  SWAP_SCHEME_INVALID: "调课方案无效，请重新搜索后再执行。",
  ROOM_BOOKED: "该教室在此时段已预订，请调整时间或先撤销预订。",
  TEACHER_UNAVAILABLE: "教师在该时段不可用，请核对休假和活动安排。",
  ROOM_UNAVAILABLE: "该教室在此时段不可用。",
  TEACHER_MIN_GAP: "教师相邻课次间隔不足。",
  LESSON_NOT_RESCHEDULABLE: "课次已登记考勤或当前状态不允许调整。",
  ROOM_CLASH: "教室在该时段已有课次，请调整时间。",
  MAKEUP_USE_ORIGINAL_LESSON: "请从原课次重新安排补课。",
  LESSON_HOURS_EXCEED_REMAINING:
    "学员剩余课时不足，请核对课时对账后再确认扣课。",
  CORRECTION_ALREADY_PENDING: "本课次已有待复核的更正申请。",
  CORRECTION_REVIEW_MAKEUP_FIRST:
    "这名学员已经参加关联补课，请先核对补课记录。",
  CORRECTION_PREVIEW_CHANGED:
    "课次或报名已变化，请重新预览。已提交的更正申请可由财务退回后重提。",
  CORRECTION_ALREADY_REVIEWED: "该更正已处理，请刷新记录。",
  CORRECTION_NO_CHANGE: "没有可更正的考勤或可冲回的取消扣课。",
  LESSON_PRICING_UNAVAILABLE: "缺少适用的计价依据，请核对报名课程与课时。",
  PERIOD_LOCKED: "原课次所属月份已锁定，请先通过财务期间流程办理解锁。",
  MAKEUP_TARGET_NOT_AVAILABLE:
    "目标须是同课程、未开始且尚未录考勤的已发布班课。",
  MAKEUP_TARGET_ALREADY_MEMBER: "该学员已在目标课次的考勤名单内。",
  MAKEUP_TARGET_CAPACITY_REACHED: "目标课次的班级或教室已满。",
  MAKEUP_ATTENDANCE_NOT_ELIGIBLE:
    "该学员的原课补课资格已变化，请刷新后重新核对。",
  STUDENT_CLASH: "学员在目标时段已有其他课次。",
  TRIAL_CAPACITY_FULL: "该课程这一时段的名额已满，请约其他时段。",
  TRIAL_COURSE_INACTIVE: "该试听课程已停用，请选择启用的课程。",
  TRIAL_BOOKING_DUPLICATE: "这名客户已经约过同一课程同一时段。",
  TRIAL_BOOKING_STATE_INVALID: "预约当前状态不允许这样操作，请刷新后重试。",
  TRIAL_CAPACITY_BELOW_BOOKED:
    "新容量低于该课程已占用的预约数，请先处理现有预约。",
  TRIAL_ALREADY_CONVERTED: "这条预约已经转成报名，不能重复转。",
  TRIAL_CUSTOMER_ALREADY_STUDENT:
    "该客户已有学员档案，请直接为其登记报名，避免重复建档。",
  TRIAL_ENROLLMENT_SCHOOL_MISMATCH:
    "生成了其他校区的报名，请核对试听课程校区。",
  IDEMPOTENCY_MISMATCH: "同一请求号提交了不同内容，请刷新后重新提交。",
  PREASSIGNMENT_ALREADY_PENDING:
    "该报名已有待审核的预进班，请先撤销再重新登记。",
  PREASSIGNMENT_ALREADY_ENROLLED: "该报名已在目标班，无需再登记预进班。",
  PREASSIGNMENT_NOT_PENDING: "该预进班已确认或已撤销，请刷新后再操作。",
  PREASSIGNMENT_NOT_FOUND: "预进班记录不存在，请刷新列表。",
  CLASS_MERGE_SAME_CLASS: "源班与目标班不能是同一个班。",
  CLASS_MERGE_SCHOOL_MISMATCH: "源班与目标班须属于同一所学校。",
  CLASS_MERGE_SOURCE_STATUS: "源班已结班或已取消，不能作为合并来源。",
  CLASS_MERGE_TARGET_STATUS:
    "目标班须处于进行中或已开课状态，已结班/已取消的班不能接收合并。",
  CLASS_MERGE_STUDENT_DUPLICATE:
    "源班有学员已在目标班，请先处理重复学员再合并。",
  CLASS_MERGE_CAPACITY: "目标班剩余容量不足以接收源班全部学员。",
  ENROLLMENT_NOT_ACTIVE: "报名尚未生效，不能入班或登记预进班。",
  ENROLLMENT_HAS_NO_COURSE: "该报名没有课程明细，请先补全报名课程。",
  ENROLLMENT_COURSE_MISMATCH: "报名课程与目标班级的课程不一致。",
  CAMPUS_MISMATCH: "报名与班级不在同一校区。",
  ACCESS_DENIED: "当前账号缺少该动作权限或学校范围，请联系机构管理员。",
  ENROLLMENT_HAS_FACTS:
    "该报名已有资金或课次事实，只能更正备注、顾问与校区；日期与课时请走更正申请链。",
  ENROLLMENT_NO_CHANGE: "没有检测到任何变更，请修改后再提交。",
  ENROLLMENT_COURSE_NOT_FOUND: "该课程不在报名明细中，请刷新后重选。",
  CLASS_BATCH_CURRICULUM_MISMATCH:
    "所选产品的主课程与班级不一致，请重新选择产品。",
  CLASS_BATCH_SCHOOL_MISMATCH: "班级和学员必须属于当前学校。",
  CLASS_BATCH_ITEM_MISMATCH: "收款明细重复或不属于当前批次，请刷新批次后重试。",
  CLASS_BATCH_DUPLICATE_CLASS: "同一班级不能重复报名。",
  CLASS_NOT_FOUND: "找不到该班级，请刷新班级列表后重选。",
  CLASS_MEMBERSHIP_NOT_ACTIVE: "该学员不在这个班，或成员关系已结束。",
  WITHDRAWAL_ALREADY_OPEN: "该报名已有待处理的退班申请，请先处理。",
  WITHDRAWAL_NOT_PENDING: "该退班申请已执行或已取消，请刷新后再操作。",
  ENROLLMENT_WITHDRAWAL_APPROVAL_REQUIRED:
    "该报名已有已收资金，请先取得已通过的退班审批单再执行。",
  ENROLLMENT_TERM_NOT_CONFIGURED: "该报名还没有有效期，请先补齐报名期限。",
  DEFERRAL_DATE_MUST_EXTEND_TERM: "延期后的到期日必须晚于当前有效期。",
  DEFERRAL_LIMIT_EXCEEDED:
    "该报名已达到延期次数上限（3 次），请走更正或重新报名。",
  DEFERRAL_ALREADY_OPEN: "该报名已有在途延期申请，请先处理。",
  DEFERRAL_APPROVAL_REQUIRED: "应用延期需要先填写已通过的延期审批单。",
  DEFERRAL_NOT_PENDING: "该延期申请已应用或已取消，请刷新后再操作。",
  DEFERRAL_ENROLLMENT_CHANGED:
    "报名有效期在申请后已变化，请刷新并重新提交延期。",
  APPROVAL_ALREADY_USED: "该审批单已被使用，不能重复消耗。",
  CUSTOM_QUOTE_NOT_DRAFT: "只有草稿状态的报价可以确认。",
  CUSTOM_QUOTE_NOT_CONFIRMED: "只有已确认的报价可以报名。",
  CUSTOM_QUOTE_ALREADY_ENROLLED: "该报价已经生成过报名，不能重复使用。",
  CUSTOM_QUOTE_PRODUCT_MISSING:
    "同校同课程没有可用的产品快照，请先启用该课程的产品。",
  STUDENT_SCHOOL_MISMATCH: "学员不属于这所学校，请核对学员档案。",
  CURRICULUM_INACTIVE: "该课程已停用，不能报价或报名。",
  ENROLLMENT_SUSPENDED:
    "该报名处于停课区间，课次出勤与课消已冻结，复课后恢复。",
  ENROLLMENT_TERM_EXPIRED: "该报名已超过有效期，请先办理延期或更正。",
  SUSPENSION_ALREADY_OPEN: "该报名已有待审批的停课申请，请先处理。",
  SUSPENSION_ALREADY_ACTIVE: "该报名已在停课中，不能重复登记。",
  SUSPENSION_APPROVAL_REQUIRED:
    "停课生效需要填写已通过的 ENROLLMENT_SUSPEND 审批单。",
  SUSPENSION_NOT_PENDING: "该停课申请已生效或已取消，请刷新后操作。",
  SUSPENSION_NOT_ACTIVE: "只有停课中的报名才能登记复课。",
  SUSPENSION_ENROLLMENT_CHANGED:
    "报名有效期在停课申请后已变化，请刷新并重新提交。",
  SUSPENSION_RESUME_MUST_FOLLOW_START: "复课日期必须晚于停课开始日。",
  SUSPENSION_RESUME_AFTER_PLAN:
    "复课日期不能晚于计划复课日；到期未复课按计划日顺延。",
  SUSPENSION_REASON_REQUIRED: "请填写停课原因。",
  LESSON_REMINDER_SETTING_EXISTS:
    "该学员或家长已有提醒配置，请直接修改提前量或开关。",
};

export function businessError(problem: unknown, fallback: string) {
  const code = (problem as { code?: string } | undefined)?.code;
  return (code && problems[code]) || fallback;
}

interface Outcome<T> {
  response: Response;
  data?: T;
  error?: unknown;
}

export function checked<T>(result: Outcome<T>, fallback: string): T {
  if (result.response.status === 401) throw new SessionExpired();
  if (!result.response.ok || result.data == null)
    throw new Error(businessError(result.error, fallback));
  return result.data;
}

export function errorMessage(failure: unknown, onUnauthorized: () => void) {
  if (failure instanceof SessionExpired) onUnauthorized();
  return failure instanceof Error ? failure.message : "操作未完成，请重试。";
}
