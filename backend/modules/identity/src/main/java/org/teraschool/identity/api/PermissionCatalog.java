package org.teraschool.identity.api;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 租户内动作目录的唯一权威定义。
 *
 * <p>界面选项、授权校验与文案都从这里派生，不在前端或各模块重复维护字符串数组：
 * 过去一处漏登记（REFUND_*、ENROLLMENT_DISCOUNT、PERIOD_UNLOCK）会让权限永远授不出去， 而业务代码照常校验，表现为“功能对所有人不可用”。
 *
 * <p>列表顺序即界面分组顺序，新增动作只追加到所属分组末尾，不打乱既有顺序。
 */
public final class PermissionCatalog {
  private PermissionCatalog() {}

  /** 范围类型：SCHOOL 按学校生效；TENANT 为租户级，不随学校。 */
  public enum Scope {
    SCHOOL,
    TENANT
  }

  /** 风险级别：SENSITIVE 在界面上额外提示，用于资金、退款、授权与导出等动作。 */
  public enum Risk {
    NORMAL,
    SENSITIVE
  }

  /**
   * 一个功能动作。
   *
   * @param code 稳定动作码，存储与接口使用，不随文案变化
   * @param group 业务域分组，同时决定界面顺序
   * @param label 中文名
   * @param description 一句话说明这个动作管什么
   * @param pages 对应页面，帮助业务人员把权限和菜单对上
   * @param scope 是否需要按学校授权
   * @param risk 风险级别
   */
  public record Action(
      String code,
      String group,
      String label,
      String description,
      List<String> pages,
      Scope scope,
      Risk risk) {
    public Action {
      pages = List.copyOf(pages);
    }
  }

  public static final List<Action> ACTIONS =
      List.of(
          // 组织与身份
          new Action(
              "ORGANIZATION_READ",
              "组织与身份",
              "组织查看",
              "查看本机构的学校、校区与部门目录",
              List.of("组织目录"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "ORGANIZATION_MAINTAIN",
              "组织与身份",
              "组织维护",
              "新增学校、校区、部门并改名",
              List.of("组织目录"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "AUTHORIZATION_MANAGE",
              "组织与身份",
              "授权管理",
              "管理账号授权、角色模板与账号生命周期",
              List.of("权限管理"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "TENANT_BRANDING_WRITE",
              "组织与身份",
              "品牌与外观设置",
              "修改机构名称、品牌色与 Logo",
              List.of("品牌与外观"),
              Scope.TENANT,
              Risk.SENSITIVE),
          // 员工与人事
          new Action(
              "EMPLOYEE_READ",
              "员工与人事",
              "员工查看",
              "查看员工档案与在职状态",
              List.of("员工管理"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "EMPLOYEE_MAINTAIN",
              "员工与人事",
              "员工维护",
              "新增、修改与停用员工档案",
              List.of("员工管理"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "TEACHER_READ",
              "员工与人事",
              "教师查看",
              "查看教师资料与可授课范围",
              List.of("教师管理"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "TEACHER_MAINTAIN",
              "员工与人事",
              "教师维护",
              "维护教师资料与授课资格",
              List.of("教师管理"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "ROOM_READ",
              "员工与人事",
              "教室查看",
              "查看教室与其容纳条件",
              List.of("教室管理"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "ROOM_MAINTAIN",
              "员工与人事",
              "教室维护",
              "新增与维护教室",
              List.of("教室管理"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "PERSONNEL_READ",
              "员工与人事",
              "人事档案查看",
              "查看合同、证件等人事档案",
              List.of("员工管理"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "PERSONNEL_MAINTAIN",
              "员工与人事",
              "人事档案维护",
              "维护人事档案与附件",
              List.of("员工管理"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          // 学员档案
          new Action(
              "STUDENT_READ",
              "学员档案",
              "学员查看",
              "查看学员档案，敏感字段按字段权限脱敏",
              List.of("学员档案"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "STUDENT_MAINTAIN",
              "学员档案",
              "学员维护",
              "新增与修改学员档案",
              List.of("学员档案"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "STUDENT_SENSITIVE_READ",
              "学员档案",
              "学员敏感字段查看",
              "查看证件号、电话、邮箱等敏感字段明文",
              List.of("学员档案"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "STUDENT_ASSIGN",
              "学员档案",
              "学员负责人分派",
              "变更学员负责人",
              List.of("学员档案"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "STUDENT_EXPORT",
              "学员档案",
              "学员导出",
              "导出学员名单与联系方式",
              List.of("学员档案"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          // 课程与产品
          new Action(
              "PRODUCT_READ",
              "课程与产品",
              "课程产品查看",
              "查看课程与产品目录",
              List.of("课程与产品"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "PRODUCT_MAINTAIN",
              "课程与产品",
              "课程产品维护",
              "新增与修改课程、产品",
              List.of("课程与产品"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "PRICE_PUBLISH",
              "课程与产品",
              "定价发布",
              "发布与停用价格版本",
              List.of("课程与产品"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          // 招生
          new Action(
              "CHANNEL_READ",
              "招生",
              "招生渠道查看",
              "查看招生渠道与地址",
              List.of("招生渠道"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CHANNEL_MAINTAIN",
              "招生",
              "招生渠道维护",
              "新增与维护招生渠道",
              List.of("招生渠道"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CHANNEL_CONTACT_READ",
              "招生",
              "渠道完整联系方式查看",
              "查看本校招生渠道的完整联系人及联系方式",
              List.of("招生渠道"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CUSTOMER_READ",
              "招生",
              "本人客户查看",
              "查看本人负责的客户",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CUSTOMER_MAINTAIN",
              "招生",
              "本人客户录入",
              "录入与跟进本人客户",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CUSTOMER_PHONE_READ",
              "招生",
              "客户完整电话查看",
              "查看客户完整手机号",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CUSTOMER_POOL_READ",
              "招生",
              "客户公海查看",
              "查看客户公海",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CUSTOMER_POOL_MANAGE",
              "招生",
              "客户公海维护",
              "回收与维护公海客户",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CUSTOMER_RECYCLE_POLICY_MANAGE",
              "招生",
              "管理客户自动回收规则",
              "按学校启停或调整客户自动回收规则",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CUSTOMER_ASSIGN",
              "招生",
              "客户分派",
              "把客户分派给员工",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CUSTOMER_DUPLICATE_OVERRIDE",
              "招生",
              "客户重复录入例外",
              "允许在同校发现重复客户后填写原因继续录入",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CUSTOMER_TRANSFER_APPLY",
              "招生",
              "客户归属申请",
              "提交公转私或转派申请，经主管审批后变更客户负责人",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CUSTOMER_SHARE_APPLY",
              "招生",
              "客户共享申请",
              "把自己的客户共享给其他顾问查看，经主管审批后生效",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CUSTOMER_ACCESS_AUDIT",
              "招生",
              "客户申请审核",
              "审批归属与共享申请，撤销生效中的共享",
              List.of("本校客户"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CUSTOMER_IMPORT",
              "招生",
              "客户批量导入",
              "从文件批量导入客户资源并处理重复",
              List.of("本人客户"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "TRIAL_READ",
              "招生",
              "试听查看",
              "查看本校试听课程与预约签到记录",
              List.of("试听预约"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "TRIAL_MAINTAIN",
              "招生",
              "试听维护",
              "维护试听课程、代客户预约、登记到课缺席并转报名",
              List.of("试听预约"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CAMPAIGN_READ",
              "招生",
              "市场活动查看",
              "查看市场活动、预算与实际成本、活动转化摘要",
              List.of("市场活动"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CAMPAIGN_MAINTAIN",
              "招生",
              "市场活动维护",
              "新建与更新市场活动、登记预算与实际成本",
              List.of("市场活动"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "TEAM_SUMMARY_READ",
              "招生",
              "团队工作看板查看",
              "按顾问查看登记、咨询、转学员与跟进工作量（限本人与岗位范围）",
              List.of("团队工作看板"),
              Scope.SCHOOL,
              Risk.NORMAL),
          // 报名与收款
          new Action(
              "ENROLLMENT_READ",
              "报名与收款",
              "报名查看",
              "查看报名记录",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "ENROLLMENT_MAINTAIN",
              "报名与收款",
              "报名维护",
              "登记报名与修改报名信息",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "ENROLLMENT_APPROVE",
              "报名与收款",
              "报名审核",
              "审核报名记录",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "ENROLLMENT_DISCOUNT",
              "报名与收款",
              "报名优惠减免",
              "登记报名优惠与减款",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CONTRACT_TEMPLATE_EDIT",
              "报名与收款",
              "合同模板编辑",
              "编辑合同正文、变量和适用范围",
              List.of("合同模板"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CONTRACT_TEMPLATE_PREVIEW",
              "报名与收款",
              "合同真实数据预览",
              "使用真实报名数据生成仅供预览的合同样张",
              List.of("合同模板"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CONTRACT_TEMPLATE_PUBLISH",
              "报名与收款",
              "合同模板发布",
              "发布不可变合同模板版本",
              List.of("合同模板"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CONTRACT_USE",
              "报名与收款",
              "生成与签署合同",
              "按已发布模板生成、归档和查看合同原件",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "FUNDS_READ",
              "报名与收款",
              "收款查看",
              "查看收款记录与账户余额",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "FUNDS_RECEIPT",
              "报名与收款",
              "收款登记",
              "登记收款",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "FUNDS_ALLOCATE",
              "报名与收款",
              "收款分配",
              "把收款分配到报名",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "BANK_ACCOUNT_READ",
              "报名与收款",
              "银行账号查看",
              "查看学校收款银行账号",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "BANK_ACCOUNT_MAINTAIN",
              "报名与收款",
              "银行账号维护",
              "新增、修改、停用学校收款银行账号与默认账号",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "PROMOTION_READ",
              "报名与收款",
              "优惠活动查看",
              "查看优惠活动、优惠券与核销记录",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "PROMOTION_MAINTAIN",
              "报名与收款",
              "优惠活动维护",
              "配置优惠活动、生成优惠券并核销到报名",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "ENROLLMENT_UNAPPROVE",
              "报名与收款",
              "报名反审核",
              "把已审核且未产生资金占用、进班或课次消费的报名退回待审核",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "RECEIPT_REVERSE",
              "报名与收款",
              "收款冲正",
              "对已确认的现金收款做冲正并重新登记",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          // 退款
          new Action(
              "REFUND_READ",
              "退款",
              "退款查看",
              "查看退款申请与记录",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "REFUND_APPLY",
              "退款",
              "退款申请",
              "申请退课时与现金退款",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "REFUND_PAY",
              "退款",
              "退款付款",
              "确认现金退款已付款",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "ADMISSION_POLICY_MANAGE",
              "报名",
              "维护签约与付款规则",
              "设置学校和班型的付款规则，发布正式合同及收据模板",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "PAYMENT_EXCEPTION_GRANT",
              "报名",
              "付款例外授权",
              "对指定报名授权占位、进班或授课放行，记录原因和期限",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "RECEIPT_REVIEW",
              "资金",
              "正式收据审核",
              "审核已记账的实收并允许开具正式收据",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "INVOICE_READ",
              "资金",
              "发票查看",
              "查看发票登记、收款关联与作废/红冲状态",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "INVOICE_MAINTAIN",
              "资金",
              "发票维护",
              "登记、修改、作废与红冲发票，票面与作废原因写审计",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "RECEIPT_REVIEW_DATE_CORRECT",
              "资金",
              "审核日期更正",
              "更正实收审核日期并记录原因，默认不随建校或起始角色授予",
              List.of("报名与收款"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          // 教务
          new Action(
              "TEACHING_READ",
              "教务",
              "班级课次查看",
              "查看班级、课次与课表",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "TEACHING_SELF_READ",
              "教务",
              "本人课表查看",
              "按账号关联的教师查看本人课次及任课班级名册",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "TEACHING_MAINTAIN",
              "教务",
              "班级课次维护",
              "新建班级、排课与调整课次",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "ATTENDANCE_RECORD",
              "教务",
              "考勤登记",
              "登记上课考勤",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "LESSON_CLOSE",
              "教务",
              "课次关课",
              "关闭课次并结算课时消耗",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "CLASS_PREASSIGN",
              "教务",
              "预进班维护",
              "登记、撤销与确认待审核的预进班",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CLASS_MERGE",
              "教务",
              "整班合并",
              "把源班在班学员与未来课次整体并入目标班",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CLASS_REVIEW",
              "教务",
              "班级审核",
              "把待定班审核为新班",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CLASS_LIFECYCLE",
              "教务",
              "班级生命周期",
              "开班、解锁课表、结班与取消班级",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "CLASS_COPY",
              "教务",
              "班级复制",
              "复制班级设置生成新的待定班",
              List.of("教务与考勤"),
              Scope.SCHOOL,
              Risk.NORMAL),
          // 审批
          new Action(
              "APPROVAL_READ",
              "审批",
              "审批查看",
              "查看审批单与处理进度",
              List.of("审批"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "APPROVAL_MANAGE",
              "审批",
              "审批策略维护",
              "维护审批策略与免批额度",
              List.of("审批"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          new Action(
              "APPROVAL_DECIDE",
              "审批",
              "审批决定",
              "批准或驳回审批单",
              List.of("审批"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          // 财务期间
          new Action(
              "PERIOD_READ",
              "财务期间",
              "财务期间查看",
              "查看财务期间与锁定状态",
              List.of("财务期间"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "PERIOD_LOCK", "财务期间", "锁月", "锁定财务月份", List.of("财务期间"), Scope.SCHOOL, Risk.SENSITIVE),
          new Action(
              "PERIOD_UNLOCK",
              "财务期间",
              "解锁",
              "解锁已锁定的财务月份",
              List.of("财务期间"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          // 数据迁移
          new Action(
              "MIGRATION_MANAGE",
              "数据迁移",
              "数据迁移管理",
              "装载预检与确认旧库迁移数据",
              List.of("数据迁移"),
              Scope.SCHOOL,
              Risk.SENSITIVE),
          // 共享文档
          new Action(
              "DOCUMENT_READ",
              "共享文档",
              "共享文档查看",
              "查看并下载学校共享文档库中已发布的文档",
              List.of("共享文档库"),
              Scope.SCHOOL,
              Risk.NORMAL),
          new Action(
              "DOCUMENT_MAINTAIN",
              "共享文档",
              "共享文档维护",
              "维护共享文档分类、文档与文件版本，并发布或归档文档",
              List.of("共享文档库"),
              Scope.SCHOOL,
              Risk.SENSITIVE));

  /** 全部动作码；授权校验只接受这里的取值。 */
  public static final Set<String> CODES =
      ACTIONS.stream().map(Action::code).collect(Collectors.toUnmodifiableSet());

  /**
   * 新建学校时按该校范围铺给创建者的动作集合。
   *
   * <p>为什么不从 {@link #ACTIONS} 里按 {@code scope == SCHOOL} 自动派生：新增一个敏感动作
   * （退款付款、锁月解锁、数据迁移）是否随建校自动授出去，必须逐次评审；隐式派生等于悄悄扩权。 这里显式列举，并由 {@code PermissionCatalogTest}
   * 卡住“目录新增了按学校生效的动作， 但既没进本表、也没进 {@link #SCHOOL_PROVISION_EXCLUDED}”的情况。
   *
   * <p>为什么都放进来：建校人就是本机构管理员，且本就持有 {@code AUTHORIZATION_MANAGE}，
   * 这些动作他可以自己授给自己；自动铺开只是省掉一遍手工授权，不扩大他的有效权限。 只授“能看组织”会让建校后学员、报名、教务、财务全部 403（2026-11-10 本地反馈）。
   */
  public static final List<String> SCHOOL_PROVISION_ACTIONS =
      List.of(
          "ORGANIZATION_READ",
          "ORGANIZATION_MAINTAIN",
          "AUTHORIZATION_MANAGE",
          "EMPLOYEE_READ",
          "EMPLOYEE_MAINTAIN",
          "TEACHER_READ",
          "TEACHER_MAINTAIN",
          "ROOM_READ",
          "ROOM_MAINTAIN",
          "PERSONNEL_READ",
          "PERSONNEL_MAINTAIN",
          "STUDENT_READ",
          "STUDENT_MAINTAIN",
          "STUDENT_SENSITIVE_READ",
          "STUDENT_ASSIGN",
          "STUDENT_EXPORT",
          "PRODUCT_READ",
          "PRODUCT_MAINTAIN",
          "PRICE_PUBLISH",
          "CHANNEL_READ",
          "CHANNEL_MAINTAIN",
          "CHANNEL_CONTACT_READ",
          "CUSTOMER_READ",
          "CUSTOMER_MAINTAIN",
          "CUSTOMER_PHONE_READ",
          "CUSTOMER_POOL_READ",
          "CUSTOMER_POOL_MANAGE",
          "CUSTOMER_RECYCLE_POLICY_MANAGE",
          "CUSTOMER_ASSIGN",
          "CUSTOMER_ACCESS_AUDIT",
          "TRIAL_READ",
          "TRIAL_MAINTAIN",
          "CAMPAIGN_READ",
          "CAMPAIGN_MAINTAIN",
          "TEAM_SUMMARY_READ",
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "CONTRACT_TEMPLATE_EDIT",
          "CONTRACT_TEMPLATE_PREVIEW",
          "CONTRACT_TEMPLATE_PUBLISH",
          "CONTRACT_USE",
          "ENROLLMENT_APPROVE",
          "ENROLLMENT_DISCOUNT",
          "FUNDS_READ",
          "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE",
          "BANK_ACCOUNT_READ",
          "BANK_ACCOUNT_MAINTAIN",
          "PROMOTION_READ",
          "PROMOTION_MAINTAIN",
          "ENROLLMENT_UNAPPROVE",
          "RECEIPT_REVERSE",
          "REFUND_READ",
          "REFUND_APPLY",
          "REFUND_PAY",
          "ADMISSION_POLICY_MANAGE",
          "PAYMENT_EXCEPTION_GRANT",
          "RECEIPT_REVIEW",
          "INVOICE_READ",
          "INVOICE_MAINTAIN",
          "TEACHING_READ",
          "TEACHING_SELF_READ",
          "TEACHING_MAINTAIN",
          "ATTENDANCE_RECORD",
          "LESSON_CLOSE",
          "CLASS_PREASSIGN",
          "CLASS_MERGE",
          "CLASS_REVIEW",
          "CLASS_LIFECYCLE",
          "CLASS_COPY",
          "APPROVAL_READ",
          "APPROVAL_MANAGE",
          "APPROVAL_DECIDE",
          "PERIOD_READ",
          "PERIOD_LOCK",
          "PERIOD_UNLOCK",
          "MIGRATION_MANAGE",
          "DOCUMENT_READ",
          "DOCUMENT_MAINTAIN");

  /** 明确不随建校铺开的按学校动作；租户级动作不随学校生效，不在此列。 */
  public static final Set<String> SCHOOL_PROVISION_EXCLUDED =
      Set.of(
          "CUSTOMER_DUPLICATE_OVERRIDE",
          "CUSTOMER_TRANSFER_APPLY",
          "CUSTOMER_SHARE_APPLY",
          "CUSTOMER_IMPORT",
          "RECEIPT_REVIEW_DATE_CORRECT");
}
