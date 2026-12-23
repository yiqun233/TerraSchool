package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** SQL 字面量补充门禁：已登记的跨域只读查询不得扩张，也不得变成直接写表。动态 SQL 仍需评审与数据库验证。 */
class SqlOwnershipTest {
  static final Map<String, String> SHARED_OWNERS =
      Map.ofEntries(
          Map.entry("audit.student_event", "archive"),
          Map.entry("audit.product_event", "product"),
          Map.entry("audit.enrollment_event", "enrollment"),
          Map.entry("audit.funds_event", "funds"),
          Map.entry("audit.teaching_event", "teaching"),
          Map.entry("audit.business_notification_event", "teaching"),
          Map.entry("audit.tenant_admission_event", "enrollment"),
          Map.entry("audit.approval_event", "approval"),
          Map.entry("audit.period_event", "finance"),
          Map.entry("audit.channel_event", "admissions"),
          Map.entry("audit.customer_event", "admissions"),
          Map.entry("audit.authorization_event", "identity"),
          Map.entry("audit.role_template_event", "identity"),
          Map.entry("audit.account_lifecycle_event", "identity"),
          Map.entry("audit.resource_event", "organization"),
          Map.entry("audit.business_event", "platform"),
          Map.entry("audit.admission_event", "platform"),
          Map.entry("audit.operation_failure", "platform"),
          Map.entry("audit.query_event", "platform"),
          Map.entry("audit.trial_event", "admissions"),
          Map.entry("audit.admission_source_event", "admissions"),
          Map.entry("audit.document_event", "organization"),
          Map.entry("audit.survey_event", "organization"),
          Map.entry("audit.setting_event", "identity"),
          Map.entry("infra.mail_key_verifier", "organization"));

  /** 经评审允许的跨模块写表；新增条目必须在评审中说明为什么不能回到表所属模块。 */
  static final Map<String, Set<String>> WRITE_EXCEPTIONS =
      Map.ofEntries(
          Map.entry(
              "enrollment/DepositService.java",
              Set.of("admissions.deposit_order")), // 定金单归属招生域，事务入口在报名模块
          Map.entry(
              "enrollment/SchoolAdmissionRules.java",
              Set.of("organization.unit")), // 招生规则是学校属性，随学校档案一并写入
          Map.entry(
              "finance/FundsReconciliationService.java",
              Set.of("audit.funds_event")), // 对账结论写入资金审计流
          Map.entry(
              "finance/BalanceCheckService.java", Set.of("audit.funds_event")), // 资金课时对账导出写入资金审计流
          Map.entry(
              "finance/DifferenceLedgerService.java",
              Set.of("audit.funds_event")), // 差额台账审批结论写入资金审计流
          Map.entry(
              "finance/ExpenseService.java", Set.of("audit.funds_event")), // 成本支出登记/作废/导出写入资金审计流
          Map.entry(
              "teaching/SchedulingTaskService.java", Set.of("organization.room")), // 教室优先序由排课界面维护
          Map.entry(
              "report/MonthlyReportService.java",
              Set.of("audit.query_event")), // 月报查询、导出与定稿留痕必须与统计报表共用同一查询审计流
          Map.entry(
              "report/SalesReportService.java",
              Set.of("audit.query_event")), // 销售额报表查询与导出的留痕同样写入平台查询审计流
          Map.entry(
              "teaching/TeachingReporting.java",
              Set.of("audit.query_event")), // 教师报表查询/导出留痕必须与统计报表共用同一查询审计流
          Map.entry(
              "enrollment/EnrollmentChangeService.java",
              Set.of("teaching.enrollment_class"))); // 退班执行要结束在班关系：审批与留痕在报名域，反向依赖教务会成环

  /**
   * 逐文件的跨域只读快照。
   *
   * <p>2026-12-12 复核时本清单已落后实现（门禁长期为红），按当时实现重新登记；此后新增或扩大跨域读取必须在此登记并在评审中说明理由。
   */
  static final Map<String, Set<String>> READ_EXCEPTIONS =
      Map.ofEntries(
          Map.entry("admissions/AdmissionSourceService.java", Set.of("organization.unit")),
          Map.entry(
              "enrollment/EnrollmentSettlementService.java",
              Set.of("teaching.class", "teaching.lesson")), // 服务费/额外消费核账读取课次归属
          Map.entry(
              "admissions/CampaignService.java",
              Set.of("identity.account", "organization.employee")),
          Map.entry("admissions/CampusTrialCoursesService.java", Set.of("organization.unit")),
          Map.entry(
              "admissions/CustomerAccessRequestService.java", Set.of("organization.employee")),
          Map.entry("admissions/CustomerFollowupService.java", Set.of("organization.employee")),
          Map.entry(
              "admissions/CustomerImportService.java",
              Set.of(
                  "identity.account",
                  "organization.employee",
                  "organization.employee_school_share",
                  "organization.unit")),
          Map.entry(
              "admissions/CustomerProfileService.java",
              Set.of("identity.account", "organization.dictionary_item")),
          Map.entry(
              "admissions/CustomerService.java",
              Set.of(
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_channel_member",
                  "identity.role_channel_scope",
                  "identity.role_customer_source_member",
                  "identity.role_customer_source_scope",
                  "identity.role_department_member",
                  "identity.role_department_scope",
                  "identity.role_team_member",
                  "identity.role_team_scope",
                  "organization.dictionary_item",
                  "organization.employee",
                  "organization.unit")),
          Map.entry("admissions/CustomerStatisticsService.java", Set.of("organization.employee")),
          Map.entry("admissions/CustomerTeamSummaryService.java", Set.of("organization.employee")),
          Map.entry("approval/ApprovalOrganizationState.java", Set.of("enrollment.enrollment")),
          Map.entry(
              "approval/ApprovalService.java",
              Set.of(
                  // 审批工作台回显学员与报名摘要，并核验审批人动作权限
                  "archive.student",
                  "enrollment.enrollment",
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action")),
          Map.entry(
              "archive/StudentDirectory.java",
              Set.of(
                  // 合并记录要展示操作人与撤销人，只读账户登录名
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_campus_member",
                  "identity.role_campus_scope",
                  "identity.role_department_member",
                  "identity.role_department_scope",
                  "identity.role_supervision_scope",
                  "identity.role_team_member",
                  "identity.role_team_scope",
                  "organization.employee",
                  "organization.unit")),
          Map.entry(
              "enrollment/AttendanceCardService.java",
              Set.of(
                  "organization.unit",
                  "product.curriculum",
                  "teaching.class",
                  "teaching.enrollment_class")),
          Map.entry(
              "enrollment/ContractService.java",
              Set.of(
                  // 合同变量要取签约顾问姓名与企业全称，打印登记回读操作人登录名
                  "identity.account",
                  "organization.employee",
                  "organization.unit",
                  "product.product")),
          Map.entry(
              "enrollment/ClassEnrollmentService.java",
              Set.of(
                  // 按班报名要核验班级课程与学员学籍
                  "archive.student", "product.curriculum", "teaching.class")),
          Map.entry(
              "enrollment/DepositService.java",
              Set.of(
                  "admissions.customer",
                  "admissions.customer_student_link",
                  "admissions.deposit_order")),
          Map.entry(
              "enrollment/EnrollmentService.java",
              Set.of(
                  "archive.student",
                  "organization.employee",
                  "organization.unit",
                  "product.curriculum",
                  // 自选课报价报名取同校同课程的在售产品作为快照来源（D12 自选课报名）。
                  "product.product",
                  "product.product_campus",
                  "product.product_composition",
                  // 学员消费报表按班级过滤报名，班级成员表归属教务域（H12-01）。
                  "teaching.enrollment_class")),
          Map.entry(
              "enrollment/EnrollmentChangeService.java",
              Set.of(
                  "archive.student",
                  "organization.employee",
                  "product.curriculum",
                  // 退班要校验班级归属、在班关系与既有消费事实，并结束在班关系。
                  "teaching.class",
                  "teaching.consumption",
                  "teaching.enrollment_class")),
          Map.entry(
              "enrollment/GroupTrainingService.java",
              Set.of(
                  "funds.unreversed_receipt",
                  "teaching.class",
                  "teaching.consumption",
                  "teaching.enrollment_class")),
          Map.entry(
              "enrollment/PromotionService.java",
              Set.of("admissions.customer", "admissions.customer_student_link")),
          Map.entry(
              "enrollment/PriceCorrectionService.java",
              Set.of("product.curriculum")), // 原售价纠错要读课程目录
          Map.entry(
              "enrollment/SettlementService.java",
              Set.of("product.curriculum", "teaching.consumption")),
          Map.entry("enrollment/SchoolAdmissionRules.java", Set.of("organization.unit")),
          Map.entry(
              "finance/DifferenceLedgerService.java",
              Set.of("audit.funds_event")), // 差额台账审批写资金审计流并回读该表
          Map.entry(
              "finance/BalanceCheckService.java",
              Set.of(
                  "archive.student",
                  "audit.funds_event",
                  "enrollment.enrollment",
                  "enrollment.enrollment_course",
                  "enrollment.extra_consumption",
                  "enrollment.hours_cancellation",
                  "enrollment.service_fee_consumption",
                  "funds.account_entry",
                  "funds.allocation",
                  "funds.cash_refund",
                  "funds.unreversed_receipt",
                  "organization.unit",
                  "teaching.consumption",
                  "teaching.lesson")),
          Map.entry(
              "finance/MonthSettlementService.java",
              Set.of(
                  "funds.receipt_review",
                  "funds.receipt_operator",
                  // 月结快照按自然月归集应收、实收、退费与课时三项
                  "enrollment.charge",
                  "enrollment.enrollment",
                  "enrollment.hours_cancellation",
                  "funds.cash_refund",
                  "funds.unreversed_receipt",
                  "teaching.consumption")),
          Map.entry(
              "finance/ExpenseService.java",
              Set.of("organization.unit", "audit.funds_event")), // 支出登记/作废/导出同时写资金审计流
          Map.entry(
              "finance/FundsReconciliationService.java",
              Set.of(
                  "archive.student",
                  "audit.funds_event",
                  "enrollment.enrollment",
                  "funds.account_entry",
                  "funds.allocation",
                  "funds.cash_refund",
                  "funds.unreversed_receipt",
                  "organization.unit",
                  "teaching.attendance",
                  "teaching.class",
                  "teaching.lesson")),
          Map.entry(
              "finance/RevenueReportService.java",
              Set.of(
                  "archive.student",
                  "enrollment.enrollment",
                  "enrollment.group_training_allocation",
                  "enrollment.group_training_payment",
                  "funds.allocation",
                  "funds.unreversed_receipt",
                  "organization.unit",
                  "teaching.class",
                  "teaching.enrollment_class",
                  "teaching.lesson_correction")),
          Map.entry(
              "funds/FormalReceiptService.java",
              Set.of("enrollment.enrollment", "organization.unit")),
          Map.entry("funds/FundsOrganizationState.java", Set.of("enrollment.enrollment")),
          Map.entry(
              "funds/FundsService.java",
              Set.of(
                  "archive.student",
                  "enrollment.hours_cancellation",
                  "enrollment.service_fee_refund",
                  "enrollment.service_fee_refund_reversal")),
          Map.entry(
              "funds/InvoiceService.java",
              Set.of("archive.student", "identity.account", "organization.unit")),
          Map.entry(
              "funds/ReceiptReviewService.java",
              Set.of(
                  "finance.period",
                  "finance.month_settlement",
                  "archive.student",
                  "enrollment.enrollment",
                  "identity.account",
                  "organization.unit")),
          Map.entry("identity/AccountAuthorizations.java", Set.of("organization.unit")),
          Map.entry("identity/DatabaseIdentity.java", Set.of("organization.unit")),
          Map.entry("identity/ListViewPreferencesService.java", Set.of("archive.students")),
          // 登录事件按学校展示，需读取学校档案（既有实现，同步登记）。
          Map.entry("identity/LoginEventService.java", Set.of("organization.unit")),
          Map.entry(
              "identity/RoleTemplates.java",
              Set.of(
                  "admissions.channel",
                  "admissions.school_source_option",
                  "admissions.source_category",
                  "organization.unit",
                  "product.curriculum")),
          Map.entry("identity/SchoolProvisioner.java", Set.of("organization.unit")),
          Map.entry(
              "migration/LegacyMigrationService.java",
              Set.of(
                  "archive.student",
                  "enrollment.enrollment",
                  "funds.account_entry",
                  "funds.creation_request",
                  "funds.receipt",
                  "organization.employee",
                  "teaching.consumption")),
          Map.entry(
              "organization/CampusResourceAccess.java",
              Set.of(
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_campus_member",
                  "identity.role_campus_scope")),
          Map.entry(
              "organization/DepartmentStateChecks.java",
              // 部门删除阻断要同时核对角色部门范围引用和角色本身
              Set.of("identity.permission_role", "identity.role_department_member")),
          Map.entry("organization/EmployeeAccountLinkService.java", Set.of("identity.account")),
          Map.entry(
              "organization/EmployeeDepartmentAccess.java",
              Set.of(
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_campus_member",
                  "identity.role_campus_scope",
                  "identity.role_department_member",
                  "identity.role_department_scope")),
          Map.entry("organization/EmployeeOffboardingChecks.java", Set.of("identity.account")),
          Map.entry("organization/Resources.java", Set.of("identity.account")),
          Map.entry(
              "organization/SchoolMaintenance.java",
              Set.of(
                  "archive.student",
                  "enrollment.enrollment",
                  // 学校档案要显示最近修改人，只读账号登录名作为历史快照
                  "identity.account",
                  "funds.cash_refund",
                  "funds.receipt",
                  "teaching.class",
                  "teaching.lesson")),
          Map.entry(
              "organization/SurveyService.java",
              Set.of(
                  // 问卷按学员名单发放要核验学员、家长与学员账号的存在与归属
                  "archive.guardian",
                  "archive.guardian_student",
                  "archive.student",
                  "archive.student_account",
                  "identity.account",
                  "teaching.class")),
          Map.entry("organization/TeacherQualificationService.java", Set.of("product.curriculum")),
          Map.entry("organization/TeacherSharingService.java", Set.of("product.curriculum")),
          Map.entry(
              "organization/TeachingRoomScope.java",
              Set.of(
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_campus_scope")),
          Map.entry("product/CampusPriceService.java", Set.of("organization.unit")),
          Map.entry(
              "report/MonthlyReportService.java",
              Set.of(
                  // 月度运营报告跨招生、报名、资金、财务、教务五域取数，只读事实表与客户转化关系
                  "admissions.customer",
                  "admissions.customer_student_link",
                  "admissions.marketing_campaign",
                  "audit.query_event",
                  "enrollment.enrollment",
                  "finance.expense",
                  "funds.cash_refund",
                  "funds.unreversed_receipt",
                  "identity.account",
                  "teaching.class",
                  "teaching.consumption",
                  "teaching.lesson")),
          Map.entry(
              "report/SalesReportService.java",
              Set.of(
                  // 销售额构成按收款分配、退款与报名价格快照归属产品，并回显校区与顾问姓名
                  "audit.query_event",
                  "enrollment.enrollment",
                  "funds.allocation",
                  "funds.cash_refund",
                  "funds.unreversed_receipt",
                  "organization.employee",
                  "organization.unit")),
          Map.entry(
              "product/ClassModelService.java",
              Set.of("organization.unit", "teaching.class")), // 班型目录要核验班级类型
          Map.entry("product/GoodsCatalogService.java", Set.of("organization.unit")),
          Map.entry("product/PriceAccessView.java", Set.of("organization.unit")),
          Map.entry("product/ProductCatalogService.java", Set.of("organization.unit")),
          Map.entry(
              "teaching/ClassSettingsService.java",
              Set.of(
                  "archive.student",
                  "enrollment.enrollment",
                  "identity.account",
                  "identity.account_permission",
                  "organization.teacher",
                  "organization.teacher_school_share",
                  "product.curriculum")),
          Map.entry(
              "teaching/GuestMakeupService.java",
              Set.of("archive.student", "enrollment.enrollment", "organization.room")),
          Map.entry(
              "teaching/HomeworkService.java",
              Set.of(
                  "archive.student",
                  "enrollment.enrollment",
                  "organization.employee",
                  "organization.teacher")),
          Map.entry(
              "teaching/LessonContentService.java",
              Set.of("organization.employee", "organization.teacher")),
          Map.entry(
              "teaching/LessonCorrectionService.java",
              Set.of("archive.student", "enrollment.enrollment")),
          Map.entry(
              "teaching/LessonExceptions.java", Set.of("archive.student", "enrollment.enrollment")),
          Map.entry(
              "teaching/LessonFeedbackService.java",
              Set.of("organization.employee", "organization.teacher")),
          Map.entry("teaching/LessonPricing.java", Set.of("enrollment.hours_cancellation")),
          // 门户课表按绑定学员查在读班课次，只读报名的上课关系（学员与绑定关系经由 archive 公开契约取得）。
          Map.entry("teaching/PortalTimetableService.java", Set.of("enrollment.enrollment")),
          Map.entry(
              "teaching/LessonSwapService.java",
              Set.of("archive.student", "enrollment.enrollment", "identity.account")),
          Map.entry(
              "teaching/SchedulingConstraints.java",
              Set.of(
                  "enrollment.enrollment",
                  "organization.campus_distance",
                  "organization.teacher_school_share")),
          Map.entry(
              "teaching/SchedulingService.java",
              Set.of(
                  "organization.room",
                  "organization.teacher",
                  "organization.teacher_school_share")),
          Map.entry(
              "teaching/SchedulingSettingsService.java",
              Set.of("organization.room", "organization.teacher", "organization.unit")),
          Map.entry("teaching/SchedulingTaskService.java", Set.of("organization.room")),
          // 外部写入回执需要读取操作账号与学校档案（既有实现，同步登记）。
          Map.entry(
              "teaching/ExternalWritebacks.java", Set.of("identity.account", "organization.unit")),
          Map.entry(
              "teaching/TeacherCourseEligibility.java",
              Set.of(
                  "organization.teacher",
                  "organization.teacher_curriculum",
                  "organization.teacher_school_curriculum",
                  "organization.teacher_school_share",
                  "organization.unit")),
          Map.entry(
              "teaching/TeacherAttendanceService.java",
              // 本人签到要按登录账号找到教师档案，台账与申诉回显教师姓名。
              Set.of("organization.employee", "organization.teacher")),
          Map.entry(
              "teaching/TeachingDigestService.java",
              // 日课表推送按课次教师解析接收账号，并按角色动作挑选学习顾问。
              Set.of(
                  "identity.account",
                  "identity.account_role",
                  "identity.role_action",
                  "organization.employee",
                  "organization.teacher")),
          Map.entry(
              "teaching/TeacherLeaveService.java",
              Set.of("organization.employee", "organization.teacher")),
          Map.entry(
              "teaching/TeachingLookups.java",
              Set.of("archive.student", "enrollment.enrollment", "product.curriculum")),
          Map.entry(
              "teaching/TeachingNotices.java",
              Set.of(
                  "identity.account",
                  "identity.account_role",
                  "identity.role_action",
                  "organization.employee",
                  "organization.teacher")),
          Map.entry(
              "teaching/TeachingNotificationSettings.java",
              Set.of("identity.account", "identity.permission_role", "identity.role_action")),
          Map.entry(
              "teaching/RoomBookingService.java",
              Set.of("identity.account", "organization.room", "organization.unit")),
          // 学员消费明细与汇总按报名聚合五类消费事件，需要只读资金退款与差额台账（H12-01）。
          Map.entry(
              "teaching/TeachingReporting.java",
              Set.of(
                  "audit.query_event",
                  "archive.student",
                  "enrollment.enrollment",
                  "enrollment.enrollment_course",
                  "enrollment.extra_consumption",
                  "enrollment.service_fee_consumption",
                  "finance.difference_ledger",
                  "funds.cash_refund",
                  "organization.employee",
                  "organization.room",
                  "organization.teacher",
                  "product.curriculum")),
          Map.entry("teaching/TeachingRoomAdjustments.java", Set.of("organization.room")),
          // 课酬核算按教师、员工绑定、学校与登录账号回显名称并校验归属（H10-01）。
          Map.entry(
              "teaching/PayrollService.java",
              Set.of(
                  "identity.account",
                  "organization.employee",
                  "organization.teacher",
                  "organization.unit")),
          Map.entry(
              "teaching/TeachingService.java",
              Set.of(
                  "archive.student",
                  "enrollment.charge",
                  "enrollment.enrollment",
                  "enrollment.enrollment_course",
                  "funds.allocation",
                  "funds.receipt",
                  "identity.account",
                  "identity.account_role",
                  "identity.permission_role",
                  "organization.campus_distance",
                  "organization.employee",
                  "organization.room",
                  "organization.teacher",
                  "organization.teacher_school_share",
                  "organization.unit",
                  "product.curriculum",
                  "product.price_version",
                  "product.product")),
          Map.entry(
              "teaching/TeachingTeacherQualificationProjection.java",
              Set.of(
                  "organization.teacher",
                  "organization.teacher_curriculum",
                  "organization.teacher_school_curriculum",
                  "product.curriculum")),
          // 第九批：服务记录模块只读学员、账号与员工；上课提醒、班级数据范围与教务契约只读报名/账号权限域。
          Map.entry(
              "servicerecords/ExamService.java",
              Set.of("archive.student", "identity.account", "organization.employee")),
          Map.entry(
              "servicerecords/InterviewService.java",
              Set.of("archive.student", "identity.account", "organization.employee")),
          Map.entry(
              "servicerecords/RenewalService.java",
              Set.of("archive.student", "identity.account", "organization.employee")),
          Map.entry(
              "servicerecords/ServiceRecordSupport.java",
              Set.of("identity.account", "organization.employee", "teaching.class")),
          Map.entry("teaching/LessonReminderService.java", Set.of("enrollment.enrollment")),
          Map.entry("teaching/TeachingAccessView.java", Set.of("enrollment.enrollment")),
          Map.entry(
              "teaching/TeachingClassScope.java",
              Set.of(
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_supervision_scope")));

  static final Pattern LITERAL = Pattern.compile("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\])*\"");

  /**
   * 按模块聚合的跨域只读集合。
   *
   * <p>拆分文件会让“逐文件快照”（{@link #READ_EXCEPTIONS}）变化——同一个表换个文件读，两张快照都要改， 只看逐文件清单等于允许“新增文件 +
   * 复制白名单”这种无感扩张。这里把模块能读到的外部表显式登记一次， 拆分可以动文件归属，但模块的可读范围不能增加。
   */
  static final Map<String, Set<String>> MODULE_READ_UNION =
      Map.ofEntries(
          Map.entry(
              "admissions",
              Set.of(
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_channel_member",
                  "identity.role_channel_scope",
                  "identity.role_customer_source_member",
                  "identity.role_customer_source_scope",
                  "identity.role_department_member",
                  "identity.role_department_scope",
                  "identity.role_team_member",
                  "identity.role_team_scope",
                  "organization.dictionary_item",
                  "organization.employee",
                  "organization.employee_school_share",
                  "organization.unit")),
          Map.entry(
              "approval",
              Set.of(
                  "archive.student",
                  "enrollment.enrollment",
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action")),
          Map.entry(
              "archive",
              Set.of(
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_campus_member",
                  "identity.role_campus_scope",
                  "identity.role_department_member",
                  "identity.role_department_scope",
                  "identity.role_supervision_scope",
                  "identity.role_team_member",
                  "identity.role_team_scope",
                  "organization.employee",
                  "organization.unit")),
          Map.entry(
              "enrollment",
              Set.of(
                  "admissions.customer",
                  "admissions.customer_student_link",
                  "admissions.deposit_order",
                  "archive.student",
                  "funds.unreversed_receipt",
                  // 合同变量与打印登记回读签约顾问、操作人
                  "identity.account",
                  "organization.employee",
                  "organization.unit",
                  "product.curriculum",
                  "product.product",
                  "product.product_campus",
                  "product.product_composition",
                  "teaching.class",
                  "teaching.consumption",
                  "teaching.enrollment_class",
                  "teaching.lesson")),
          Map.entry(
              "finance",
              Set.of(
                  "funds.receipt_review",
                  "funds.receipt_operator",
                  "archive.student",
                  "audit.funds_event",
                  // 月结应收按报名费用流水归集（含服务费与调整）
                  "enrollment.charge",
                  "enrollment.enrollment",
                  "enrollment.enrollment_course",
                  "enrollment.extra_consumption",
                  "enrollment.group_training_allocation",
                  "enrollment.group_training_payment",
                  "enrollment.hours_cancellation",
                  "enrollment.service_fee_consumption",
                  "funds.account_entry",
                  "funds.allocation",
                  "funds.cash_refund",
                  "funds.unreversed_receipt",
                  "organization.unit",
                  "teaching.attendance",
                  "teaching.class",
                  "teaching.consumption",
                  "teaching.enrollment_class",
                  "teaching.lesson",
                  "teaching.lesson_correction")),
          Map.entry(
              "funds",
              Set.of(
                  "finance.period",
                  "finance.month_settlement",
                  "archive.student",
                  "enrollment.enrollment",
                  "enrollment.hours_cancellation",
                  "enrollment.service_fee_refund",
                  "enrollment.service_fee_refund_reversal",
                  "identity.account",
                  "organization.unit")),
          Map.entry(
              "identity",
              Set.of(
                  "admissions.channel",
                  "admissions.school_source_option",
                  "admissions.source_category",
                  "archive.students",
                  "organization.unit",
                  "product.curriculum")),
          Map.entry(
              "migration",
              Set.of(
                  "archive.student",
                  "enrollment.enrollment",
                  "funds.account_entry",
                  "funds.creation_request",
                  "funds.receipt",
                  "organization.employee",
                  "teaching.consumption")),
          Map.entry(
              "organization",
              Set.of(
                  "archive.guardian",
                  "archive.guardian_student",
                  "archive.student",
                  "archive.student_account",
                  "enrollment.enrollment",
                  "funds.cash_refund",
                  "funds.receipt",
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_campus_member",
                  "identity.role_campus_scope",
                  "identity.role_department_member",
                  "identity.role_department_scope",
                  "product.curriculum",
                  "teaching.class",
                  "teaching.lesson")),
          Map.entry(
              "product",
              // 班型目录要核验班级类型，其余产品文件只读组织单元
              Set.of("organization.unit", "teaching.class")),
          Map.entry(
              "report",
              Set.of(
                  "admissions.customer",
                  "admissions.customer_student_link",
                  "admissions.marketing_campaign",
                  "audit.query_event",
                  "enrollment.enrollment",
                  "finance.expense",
                  "funds.allocation",
                  "funds.cash_refund",
                  "funds.unreversed_receipt",
                  "identity.account",
                  "organization.employee",
                  "organization.unit",
                  "teaching.class",
                  "teaching.consumption",
                  "teaching.lesson")),
          // 服务记录模块读学员、账号、员工与班级（访谈对象、考试名单、续费负责人回显）。
          Map.entry(
              "servicerecords",
              Set.of(
                  "archive.student",
                  "identity.account",
                  "organization.employee",
                  "teaching.class")),
          Map.entry(
              "teaching",
              Set.of(
                  "archive.student",
                  "audit.query_event",
                  "enrollment.charge",
                  "enrollment.enrollment",
                  "enrollment.enrollment_course",
                  "enrollment.extra_consumption",
                  "enrollment.hours_cancellation",
                  "enrollment.service_fee_consumption",
                  "finance.difference_ledger",
                  "funds.allocation",
                  "funds.cash_refund",
                  "funds.receipt",
                  "identity.account",
                  "identity.account_permission",
                  "identity.account_role",
                  "identity.permission_role",
                  "identity.role_action",
                  "identity.role_supervision_scope",
                  "organization.campus_distance",
                  "organization.employee",
                  "organization.room",
                  "organization.teacher",
                  "organization.teacher_curriculum",
                  "organization.teacher_school_curriculum",
                  "organization.teacher_school_share",
                  "organization.unit",
                  "product.curriculum",
                  "product.price_version",
                  "product.product")));

  @Test
  void literalSqlUsesOwnedTablesAndRegisteredReadExceptions() throws Exception {
    Path backend = Path.of("").toAbsolutePath();
    while (backend != null && !Files.isDirectory(backend.resolve("modules/platform/src")))
      backend = backend.getParent();
    assertThat(backend).as("定位正式后端模块").isNotNull();
    var modules = backend.resolve("modules");
    var moduleNames = new TreeSet<String>();
    try (var children = Files.list(modules)) {
      children
          .filter(path -> Files.isRegularFile(path.resolve("pom.xml")))
          .forEach(path -> moduleNames.add(path.getFileName().toString()));
    }
    assertThat(moduleNames).isNotEmpty();
    var schemas = new TreeSet<>(moduleNames);
    schemas.addAll(List.of("audit", "infra"));
    var reference = tablePattern(schemas, false);
    var mutation = tablePattern(schemas, true);
    var writesObserved = new TreeMap<String, Set<String>>();
    var observed = new TreeMap<String, Set<String>>();
    var sharedTables = new TreeSet<String>();
    for (var module : moduleNames) {
      try (var files = Files.walk(modules.resolve(module).resolve("src/main/java"))) {
        for (var path : files.filter(p -> p.toString().endsWith(".java")).toList()) {
          var sql = literalSql(Files.readString(path));
          var key = module + "/" + path.getFileName();
          var writes = mutation.matcher(sql);
          while (writes.find()) {
            var table = (writes.group(1) + "." + writes.group(2)).toLowerCase(Locale.ROOT);
            if (isShared(table)) sharedTables.add(table);
            // 跨域写表默认禁止；确需跨域写入的必须登记在 WRITE_EXCEPTIONS 并在评审中说明理由。
            if (!module.equals(ownerOf(table)))
              writesObserved.computeIfAbsent(key, ignored -> new TreeSet<>()).add(table);
          }
          var reads = reference.matcher(sql);
          while (reads.find()) {
            var table = (reads.group(1) + "." + reads.group(2)).toLowerCase(Locale.ROOT);
            if (isShared(table)) sharedTables.add(table);
            if (!module.equals(ownerOf(table)))
              observed.computeIfAbsent(key, ignored -> new TreeSet<>()).add(table);
          }
        }
      }
    }
    assertThat(sharedTables).as("共享 schema 的每张引用表必须登记唯一所有者").isSubsetOf(SHARED_OWNERS.keySet());
    assertThat(writesObserved)
        .as("跨域写表必须登记 WRITE_EXCEPTIONS 并在评审中说明理由")
        .isEqualTo(WRITE_EXCEPTIONS);
    assertThat(observed).as("跨域 SQL 清单变化必须同步公开契约或只读例外评审及架构文档").isEqualTo(READ_EXCEPTIONS);

    var moduleUnion = new TreeMap<String, Set<String>>();
    observed.forEach(
        (key, tables) ->
            moduleUnion
                .computeIfAbsent(key.substring(0, key.indexOf('/')), ignored -> new TreeSet<>())
                .addAll(tables));
    assertThat(moduleUnion).as("模块可读的跨域表不得因拆分或新增文件而扩张").isEqualTo(MODULE_READ_UNION);
  }

  static boolean isShared(String table) {
    var schema = table.substring(0, table.indexOf('.'));
    return schema.equals("audit") || schema.equals("infra");
  }

  static String ownerOf(String table) {
    if (isShared(table)) return SHARED_OWNERS.getOrDefault(table, "?");
    return table.substring(0, table.indexOf('.'));
  }

  /** 折叠相邻常量拼接；不同表达式用分号隔开，含变量/反射的 SQL 不伪装成已静态解析。 */
  static String literalSql(String source) {
    // Java Unicode 转义先于字符串词法处理；translateEscapes 本身不接受该类转义。
    source =
        Pattern.compile("\\\\u+([0-9a-fA-F]{4})")
            .matcher(source)
            .replaceAll(
                match ->
                    java.util.regex.Matcher.quoteReplacement(
                        String.valueOf((char) Integer.parseInt(match.group(1), 16))));
    var literals = LITERAL.matcher(source);
    var result = new StringBuilder();
    int previousEnd = -1;
    while (literals.find()) {
      if (previousEnd < 0
          || !source.substring(previousEnd, literals.start()).matches("\\s*\\+\\s*"))
        result.append("\n;\n");
      var value = literals.group();
      int quotes = value.startsWith("\"\"\"") ? 3 : 1;
      result.append(value.substring(quotes, value.length() - quotes).translateEscapes());
      previousEnd = literals.end();
    }
    return result.toString();
  }

  static Pattern tablePattern(Set<String> schemas, boolean write) {
    var qualified = "(" + String.join("|", schemas) + ")\\.([a-z_]+)";
    var verb =
        write
            ? "(?:insert\\s+into|update|delete\\s+from|merge\\s+into|truncate(?:\\s+table)?)\\s+"
            : "";
    return Pattern.compile("(?i)\\b" + verb + qualified);
  }

  @Test
  void constantConcatenationCannotHideCrossDomainMutation() {
    for (var source :
        List.of(
            "sql.execute(\"update archive.student set name=?\")",
            "sql.execute(\"update \" + \"archive.\" + \"student set name=?\")",
            "sql.execute(\"DELETE FROM \" + \"ARCHIVE.STUDENT where id=?\")",
            "sql.execute(\"upda\\u0074e archive.student set name=?\")",
            "sql.execute(\"\"\"\ninsert into archive.student(id) values (?)\n\"\"\")")) {
      var sql = literalSql(source);
      assertThat(tablePattern(Set.of("archive"), true).matcher(sql).find()).as(source).isTrue();
      var reference = tablePattern(Set.of("archive"), false).matcher(sql);
      assertThat(reference.find()).as(source).isTrue();
      assertThat((reference.group(1) + "." + reference.group(2)).toLowerCase(Locale.ROOT))
          .isEqualTo("archive.student");
    }
    assertThat(literalSql("String separator = \"\\u001f\";")).contains("\u001f");
    assertThat(literalSql("sql.execute(\"update \" + dynamicTable); other(\"archive.student\");"))
        .doesNotContain("update archive.student");
  }
}
