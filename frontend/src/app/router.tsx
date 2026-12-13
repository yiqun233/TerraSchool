import { lazy } from "react";
import {
  createBrowserRouter,
  Navigate,
  useNavigate,
  useRouteError,
} from "react-router-dom";
import { Button } from "antd";
import { AppShell } from "./AppShell";
import { PendingAccessPage } from "./PendingAccessPage";
import { startPath } from "./navigation";
import { useSession } from "./session";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StateBlock,
} from "../shared/ui/Page";

/**
 * 业务页按路由加载：首屏只带壳层、登录态与当前页，避免一次加载全部工作台。
 * 页面仍是命名导出，用 lazy 工厂包装成路由组件。
 */
function withUnauthorized<T extends object>(
  Component: React.ComponentType<T & { onUnauthorized: () => void }>,
) {
  return function AuthorizedPage(props: T) {
    const { onUnauthorized } = useSession();
    return <Component {...props} onUnauthorized={onUnauthorized} />;
  };
}

const OrganizationPage = lazy(async () => {
  const { OrganizationDirectory } =
    await import("../features/organization/OrganizationDirectory");
  return { default: OrganizationDirectory };
});

const PortalTimetablePage = lazy(async () => {
  const { PortalTimetable } =
    await import("../features/portal/PortalTimetable");
  return { default: withUnauthorized(PortalTimetable) };
});

const PortalNotificationsPage = lazy(async () => {
  const { PortalNotifications } =
    await import("../features/portal/PortalNotifications");
  return { default: withUnauthorized(PortalNotifications) };
});

const StudentsPage = lazy(async () => {
  const { StudentDirectory } =
    await import("../features/archive/StudentDirectory");
  return { default: withUnauthorized(StudentDirectory) };
});

const ServiceRecordsPage = lazy(async () => {
  const { ServiceRecordsWorkspace } =
    await import("../features/service-records/ServiceRecordsWorkspace");
  return { default: withUnauthorized(ServiceRecordsWorkspace) };
});

const ProductsPage = lazy(async () => {
  const { ProductCatalogWorkspace } =
    await import("../features/product/ProductCatalog");
  return { default: withUnauthorized(ProductCatalogWorkspace) };
});

const EnrollmentPage = lazy(async () => {
  const { EnrollmentWorkspace } =
    await import("../features/enrollment/EnrollmentWorkspace");
  return { default: withUnauthorized(EnrollmentWorkspace) };
});

const WorkbenchPage = lazy(async () => {
  const { WorkbenchPage } = await import("../features/workbench/WorkbenchPage");
  return { default: withUnauthorized(WorkbenchPage) };
});

const AdvisorWorkbenchPage = lazy(async () => {
  const { AdvisorWorkbenchPage } =
    await import("../features/workbench/AdvisorWorkbenchPage");
  return { default: withUnauthorized(AdvisorWorkbenchPage) };
});

const ClassBatchPage = lazy(async () => {
  const { ClassBatchWorkspace } =
    await import("../features/enrollment/ClassBatchWorkspace");
  return { default: withUnauthorized(ClassBatchWorkspace) };
});

const EnrollmentInsightsRoute = lazy(async () => {
  const { EnrollmentInsightsPage } =
    await import("../features/enrollment/EnrollmentInsightsPage");
  return { default: withUnauthorized(EnrollmentInsightsPage) };
});

const ContractArchiveRoute = lazy(async () => {
  const { ContractArchive } =
    await import("../features/enrollment/ContractArchive");
  return { default: withUnauthorized(ContractArchive) };
});

const EnrollmentChangesRoute = lazy(async () => {
  const { EnrollmentChangeWorkspace } =
    await import("../features/enrollment/EnrollmentChangeWorkspace");
  return { default: withUnauthorized(EnrollmentChangeWorkspace) };
});

const MergeRecordsRoute = lazy(async () => {
  const { MergeRecordsPage } =
    await import("../features/archive/MergeRecordsPage");
  return { default: withUnauthorized(MergeRecordsPage) };
});

const TeachingPage = lazy(async () => {
  const { TeachingWorkspace } =
    await import("../features/teaching/TeachingWorkspace");
  return { default: withUnauthorized(TeachingWorkspace) };
});

const TimetablePage = lazy(async () => {
  const { TimetablePage } = await import("../features/teaching/TimetablePage");
  return { default: withUnauthorized(TimetablePage) };
});

const FreeSlotPage = lazy(async () => {
  const { FreeSlotPage } = await import("../features/teaching/FreeSlotPage");
  return { default: withUnauthorized(FreeSlotPage) };
});

const StudentProgressPage = lazy(async () => {
  const { StudentProgressPage } =
    await import("../features/teaching/StudentProgressPage");
  return { default: withUnauthorized(StudentProgressPage) };
});

const UnassignedPage = lazy(async () => {
  const { UnassignedEnrollmentsPage } =
    await import("../features/teaching/UnassignedEnrollmentsPage");
  return { default: withUnauthorized(UnassignedEnrollmentsPage) };
});

const ConflictsPage = lazy(async () => {
  const { ConflictsPage } = await import("../features/teaching/ConflictsPage");
  return { default: withUnauthorized(ConflictsPage) };
});
const RoomBookingPage = lazy(async () => {
  const { RoomBookingWorkspace } =
    await import("../features/teaching/RoomBookingWorkspace");
  return { default: withUnauthorized(RoomBookingWorkspace) };
});

const RevenuePage = lazy(async () => {
  const { RevenuePage } = await import("../features/teaching/RevenuePage");
  return { default: withUnauthorized(RevenuePage) };
});

const TeacherReportsPage = lazy(async () => {
  const { TeacherReportWorkspace } =
    await import("../features/teaching/TeacherReportWorkspace");
  return { default: withUnauthorized(TeacherReportWorkspace) };
});

const LessonRemindersPage = lazy(async () => {
  const { LessonRemindersPage } =
    await import("../features/teaching/LessonRemindersPage");
  return { default: withUnauthorized(LessonRemindersPage) };
});

const PayrollPage = lazy(async () => {
  const { PayrollWorkspace } =
    await import("../features/payroll/PayrollWorkspace");
  return { default: withUnauthorized(PayrollWorkspace) };
});

const MyPayrollPage = lazy(async () => {
  const { MyPayrollPage } = await import("../features/payroll/MyPayrollPage");
  return { default: withUnauthorized(MyPayrollPage) };
});

const PortalPage = lazy(async () => {
  const { PortalPlaceholder } =
    await import("../features/portal/PortalPlaceholder");
  return { default: withUnauthorized(PortalPlaceholder) };
});

const PerformancePage = lazy(async () => {
  const { PerformancePage } =
    await import("../features/enrollment/PerformancePage");
  return { default: withUnauthorized(PerformancePage) };
});

const ApprovalPage = lazy(async () => {
  const { ApprovalInbox } = await import("../features/approval/ApprovalInbox");
  return { default: withUnauthorized(ApprovalInbox) };
});

const FinancePage = lazy(async () => {
  const { PeriodManager } = await import("../features/finance/PeriodManager");
  return { default: withUnauthorized(PeriodManager) };
});

const InvoicesPage = lazy(async () => {
  const { InvoiceWorkspace } =
    await import("../features/funds/InvoiceWorkspace");
  return { default: withUnauthorized(InvoiceWorkspace) };
});

const ReceiptReviewsPage = lazy(async () => {
  const { ReceiptReviewWorkspace } =
    await import("../features/funds/ReceiptReviewWorkspace");
  return { default: withUnauthorized(ReceiptReviewWorkspace) };
});

const CollectionPage = lazy(async () => {
  const { CollectionSummaryPage } =
    await import("../features/finance/CollectionSummaryPage");
  return { default: withUnauthorized(CollectionSummaryPage) };
});

const LoginEventsPage = lazy(async () => {
  const { LoginEventsPage } = await import("../features/audit/LoginEventsPage");
  return { default: withUnauthorized(LoginEventsPage) };
});

const ExternalWritebacksPage = lazy(async () => {
  const { ExternalWritebacksPage } =
    await import("../features/audit/ExternalWritebacksPage");
  return { default: withUnauthorized(ExternalWritebacksPage) };
});

const AuditPage = lazy(async () => {
  const { AuditCenter } = await import("../features/audit/AuditCenter");
  return { default: withUnauthorized(AuditCenter) };
});

const ClassRevenuePage = lazy(async () => {
  const { ClassRevenuePage } =
    await import("../features/finance/ClassRevenuePage");
  return { default: withUnauthorized(ClassRevenuePage) };
});

const SchoolRevenuePage = lazy(async () => {
  const { SchoolRevenuePage } =
    await import("../features/finance/SchoolRevenuePage");
  return { default: withUnauthorized(SchoolRevenuePage) };
});

const SettlementWorkspacePage = lazy(async () => {
  const { SettlementWorkspace } =
    await import("../features/finance/SettlementWorkspace");
  return { default: withUnauthorized(SettlementWorkspace) };
});

const SettlementPreviewPage = lazy(async () => {
  const { SettlementPage } = await import("../features/finance/SettlementPage");
  return { default: withUnauthorized(SettlementPage) };
});

const ConsumptionReportPage = lazy(async () => {
  const { ConsumptionReportPage } =
    await import("../features/finance/ConsumptionReportPage");
  return { default: withUnauthorized(ConsumptionReportPage) };
});

const BalanceCheckPage = lazy(async () => {
  const { BalanceCheckPage } =
    await import("../features/finance/BalanceCheckPage");
  return { default: withUnauthorized(BalanceCheckPage) };
});

const MonthSettlementPage = lazy(async () => {
  const { MonthSettlementPage } =
    await import("../features/finance/MonthSettlementPage");
  return { default: withUnauthorized(MonthSettlementPage) };
});

const ExpensePage = lazy(async () => {
  const { ExpensePage } = await import("../features/finance/ExpensePage");
  return { default: withUnauthorized(ExpensePage) };
});

const ReportsPage = lazy(async () => {
  const { ReportsPage } = await import("../features/reports/ReportsPage");
  return { default: withUnauthorized(ReportsPage) };
});

const MonthlyReportPage = lazy(async () => {
  const { MonthlyReportPage } =
    await import("../features/reports/MonthlyReportPage");
  return { default: withUnauthorized(MonthlyReportPage) };
});

const SalesReportPage = lazy(async () => {
  const { SalesReportPage } =
    await import("../features/reports/SalesReportPage");
  return { default: withUnauthorized(SalesReportPage) };
});

const AdvisorPerformancePage = lazy(async () => {
  const { AdvisorPerformancePage } =
    await import("../features/reports/AdvisorPerformancePage");
  return { default: withUnauthorized(AdvisorPerformancePage) };
});

const MigrationPage = lazy(async () => {
  const { MigrationConsole } =
    await import("../features/migration/MigrationConsole");
  return { default: withUnauthorized(MigrationConsole) };
});

const ChannelsPage = lazy(async () => {
  const { ChannelWorkspace } =
    await import("../features/admissions/ChannelWorkspace");
  return {
    default: function ChannelsPage() {
      const { session, onUnauthorized } = useSession();
      return (
        <ChannelWorkspace
          accountKey={`${session.tenantId}:${session.accountId}`}
          onUnauthorized={onUnauthorized}
        />
      );
    },
  };
});

const AdmissionSourcesPage = lazy(async () => {
  const { AdmissionSourcesWorkspace } =
    await import("../features/admissions/AdmissionSourcesWorkspace");
  return {
    default: function AdmissionSourcesPage() {
      const { session, onUnauthorized } = useSession();
      return (
        <AdmissionSourcesWorkspace
          accountKey={`${session.tenantId}:${session.accountId}`}
          onUnauthorized={onUnauthorized}
        />
      );
    },
  };
});

const CustomersPage = lazy(async () => {
  const { CustomerWorkspace } =
    await import("../features/admissions/CustomerWorkspace");
  return {
    default: function CustomersPage() {
      const { session, permissions, onUnauthorized } = useSession();
      return (
        <CustomerWorkspace
          accountKey={`${session.tenantId}:${session.accountId}`}
          accountId={session.accountId}
          grantedActions={permissions?.grantedActions}
          onUnauthorized={onUnauthorized}
        />
      );
    },
  };
});

const CustomerImportPage = lazy(async () => {
  const { CustomerImportWorkspace } =
    await import("../features/admissions/CustomerImportWorkspace");
  return {
    default: function CustomerImportPage() {
      const { onUnauthorized } = useSession();
      return <CustomerImportWorkspace onUnauthorized={onUnauthorized} />;
    },
  };
});

const CustomerRequestsPage = lazy(async () => {
  const { CustomerAccessRequestsWorkspace } =
    await import("../features/admissions/CustomerAccessRequestsWorkspace");
  return {
    default: function CustomerRequestsPage() {
      const { onUnauthorized } = useSession();
      return (
        <CustomerAccessRequestsWorkspace onUnauthorized={onUnauthorized} />
      );
    },
  };
});

const CustomerStatisticsPage = lazy(async () => {
  const { CustomerStatisticsWorkspace } =
    await import("../features/admissions/CustomerStatisticsWorkspace");
  return {
    default: function CustomerStatisticsPage() {
      const { onUnauthorized } = useSession();
      return <CustomerStatisticsWorkspace onUnauthorized={onUnauthorized} />;
    },
  };
});

const TrialPage = lazy(async () => {
  const { TrialWorkspace } =
    await import("../features/admissions/TrialWorkspace");
  return {
    default: function TrialsPage() {
      const { onUnauthorized } = useSession();
      return <TrialWorkspace onUnauthorized={onUnauthorized} />;
    },
  };
});

const TrialRequestsPage = lazy(async () => {
  const { TrialRequestWorkspace } =
    await import("../features/admissions/TrialRequestWorkspace");
  return {
    default: function TrialRequestsPage() {
      const { onUnauthorized } = useSession();
      return <TrialRequestWorkspace onUnauthorized={onUnauthorized} />;
    },
  };
});

const DepositsPage = lazy(async () => {
  const { DepositWorkspace } =
    await import("../features/enrollment/DepositWorkspace");
  return {
    default: function DepositsPage() {
      const { onUnauthorized } = useSession();
      return <DepositWorkspace onUnauthorized={onUnauthorized} />;
    },
  };
});

const FollowupPlansPage = lazy(async () => {
  const { FollowupPlanWorkspace } =
    await import("../features/admissions/FollowupPlanWorkspace");
  return {
    default: function FollowupPlansPage() {
      const { onUnauthorized } = useSession();
      return <FollowupPlanWorkspace onUnauthorized={onUnauthorized} />;
    },
  };
});

const CampaignsPage = lazy(async () => {
  const { CampaignWorkspace } =
    await import("../features/admissions/CampaignWorkspace");
  return {
    default: function CampaignsPage() {
      const { permissions, onUnauthorized } = useSession();
      return (
        <CampaignWorkspace
          grantedActions={permissions?.grantedActions}
          onUnauthorized={onUnauthorized}
        />
      );
    },
  };
});

const PromotionsPage = lazy(async () => {
  const { PromotionWorkspace } =
    await import("../features/enrollment/PromotionWorkspace");
  return {
    default: function PromotionsPage() {
      const { permissions, onUnauthorized } = useSession();
      return (
        <PromotionWorkspace
          grantedActions={permissions?.grantedActions}
          onUnauthorized={onUnauthorized}
        />
      );
    },
  };
});

const TeamSummaryPage = lazy(async () => {
  const { TeamSummaryWorkspace } =
    await import("../features/admissions/TeamSummaryWorkspace");
  return {
    default: function TeamSummaryPage() {
      const { onUnauthorized } = useSession();
      return <TeamSummaryWorkspace onUnauthorized={onUnauthorized} />;
    },
  };
});

const DuplicateExceptionsPage = lazy(async () => {
  const { DuplicateExceptionWorkspace } =
    await import("../features/admissions/DuplicateExceptionWorkspace");
  return {
    default: function DuplicateExceptionsPage() {
      const { onUnauthorized } = useSession();
      return <DuplicateExceptionWorkspace onUnauthorized={onUnauthorized} />;
    },
  };
});

const DictionariesPage = lazy(async () => {
  const { DictionaryWorkspace } =
    await import("../features/organization/DictionaryWorkspace");
  return {
    default: function DictionariesPage() {
      const { session } = useSession();
      return (
        <DictionaryWorkspace
          identityKey={`${session.tenantId}:${session.accountId}`}
        />
      );
    },
  };
});

const BusinessNumbersPage = lazy(async () => {
  const { BusinessNumberSettings } =
    await import("../features/organization/BusinessNumberSettings");
  return {
    default: function BusinessNumbersPage() {
      const { session } = useSession();
      return (
        <BusinessNumberSettings
          identityKey={`${session.tenantId}:${session.accountId}`}
          tenantAdmin={session.tenantAdmin}
        />
      );
    },
  };
});

const DocumentsPage = lazy(async () => {
  const { SharedDocumentLibrary } =
    await import("../features/organization/SharedDocumentLibrary");
  return { default: withUnauthorized(SharedDocumentLibrary) };
});

function resourcePage(kind: "EMPLOYEE" | "TEACHER" | "ROOM") {
  return lazy(async () => {
    const { ResourceWorkspace } =
      await import("../features/organization/ResourceWorkspace");
    return {
      default: function ResourcePage() {
        return <ResourceWorkspace kind={kind} />;
      },
    };
  });
}

const EmployeesPage = resourcePage("EMPLOYEE");
const TeachersPage = resourcePage("TEACHER");
const RoomsPage = resourcePage("ROOM");

const BrandingPage = lazy(async () => {
  const { BrandingSettings } =
    await import("../features/settings/BrandingSettings");
  return { default: BrandingSettings };
});

const BankAccountsPage = lazy(async () => {
  const { BankAccountsSettings } =
    await import("../features/settings/BankAccountsSettings");
  return { default: withUnauthorized(BankAccountsSettings) };
});

const NotificationTemplatesPage = lazy(async () => {
  const { NotificationTemplatesSettings } =
    await import("../features/settings/NotificationTemplatesSettings");
  return { default: withUnauthorized(NotificationTemplatesSettings) };
});

const ApprovalConfigPage = lazy(async () => {
  const { ApprovalConfigSettings } =
    await import("../features/settings/ApprovalConfigSettings");
  return { default: withUnauthorized(ApprovalConfigSettings) };
});

const SurveysPage = lazy(async () => {
  const { SurveyTemplatesPage } =
    await import("../features/surveys/SurveyTemplatesPage");
  return { default: withUnauthorized(SurveyTemplatesPage) };
});

const DisplayOptionsPage = lazy(async () => {
  const { DisplayOptionsSettings } =
    await import("../features/settings/DisplayOptionsSettings");
  return { default: withUnauthorized(DisplayOptionsSettings) };
});

const ExportColumnRulesPage = lazy(async () => {
  const { ExportColumnRulesSettings } =
    await import("../features/settings/ExportColumnRulesSettings");
  return { default: withUnauthorized(ExportColumnRulesSettings) };
});
const SurveyFillPage = lazy(async () => {
  const { SurveyFillPage } = await import("../features/surveys/SurveyFillPage");
  return { default: withUnauthorized(SurveyFillPage) };
});

const PermissionsPage = lazy(async () => {
  const { PermissionConsole } =
    await import("../features/identity/PermissionConsole");
  return { default: PermissionConsole };
});

/**
 * 默认落点：按“这个账号真能打开哪个页面”决定，不拿可读学校当业务能力的替身。
 * 有学校范围只代表能看组织目录，不代表能看学员档案；什么都没有时去 /start 说明，
 * 而不是落进一个必然 403 的业务页。
 */
function StartPage() {
  const { session, permissions, permissionsLoading } = useSession();
  if (permissionsLoading) return <LoadingBlock>正在确认可用范围…</LoadingBlock>;
  return <Navigate to={startPath(permissions, session.accountKind)} replace />;
}

function NotFound() {
  const navigate = useNavigate();
  return (
    <Page>
      <PageHeader
        title="页面不存在"
        description="地址可能已变更，或该功能尚未开放。"
      />
      <Panel>
        <StateBlock
          title="没有找到这个页面"
          hint="请从左侧导航进入已有功能；未实现的功能会标记“即将开放”。"
          action={
            // 站内跳转走路由，不整页重载：重载会丢掉当前会话缓存和懒加载已取到的分包。
            <Button type="primary" onClick={() => navigate("/organization")}>
              回到组织目录
            </Button>
          }
        />
      </Panel>
    </Page>
  );
}

function RouteError() {
  const error = useRouteError();
  return (
    <Page>
      <PageHeader title="页面加载失败" />
      <Panel>
        <StateBlock
          title="页面没有正常显示"
          hint={
            error instanceof Error
              ? error.message
              : "请刷新页面；如果仍然失败，请联系机构管理员。"
          }
          action={
            <Button type="primary" onClick={() => window.location.reload()}>
              刷新页面
            </Button>
          }
        />
      </Panel>
    </Page>
  );
}

/**
 * 租户端路由表：路径只负责组合页面，授权仍由接口逐次校验。
 *
 * `/login` 与 `/change-password` 在已登录时回到首页，避免身份状态变化后停在
 * 一个不属于当前壳层的地址上。
 */
export const router = createBrowserRouter([
  {
    path: "/",
    element: <AppShell />,
    errorElement: <RouteError />,
    children: [
      { index: true, element: <StartPage /> },
      { path: "workbench", element: <WorkbenchPage /> },
      { path: "advisor-workbench", element: <AdvisorWorkbenchPage /> },
      { path: "start", element: <PendingAccessPage /> },
      { path: "organization", element: <OrganizationPage /> },
      { path: "employees", element: <EmployeesPage /> },
      { path: "teachers", element: <TeachersPage /> },
      { path: "rooms", element: <RoomsPage /> },
      { path: "channels", element: <ChannelsPage /> },
      { path: "admission-sources", element: <AdmissionSourcesPage /> },
      { path: "customers", element: <CustomersPage /> },
      { path: "customers/import", element: <CustomerImportPage /> },
      { path: "customers/requests", element: <CustomerRequestsPage /> },
      { path: "customers/statistics", element: <CustomerStatisticsPage /> },
      {
        path: "customers/duplicate-exceptions",
        element: <DuplicateExceptionsPage />,
      },
      { path: "admissions/trials", element: <TrialPage /> },
      { path: "admissions/trial-requests", element: <TrialRequestsPage /> },
      { path: "customers/followup-plans", element: <FollowupPlansPage /> },
      { path: "deposits", element: <DepositsPage /> },
      { path: "campaigns", element: <CampaignsPage /> },
      { path: "customers/team-summary", element: <TeamSummaryPage /> },
      { path: "portal", element: <Navigate to="/portal/timetable" replace /> },
      { path: "portal/timetable", element: <PortalTimetablePage /> },
      { path: "portal/notifications", element: <PortalNotificationsPage /> },
      { path: "students", element: <StudentsPage /> },
      { path: "students/merge-records", element: <MergeRecordsRoute /> },
      {
        path: "service-records",
        element: <Navigate to="/service-records/interviews" replace />,
      },
      {
        path: "service-records/interviews",
        element: <ServiceRecordsPage />,
      },
      { path: "service-records/exams", element: <ServiceRecordsPage /> },
      { path: "service-records/renewals", element: <ServiceRecordsPage /> },
      { path: "products", element: <ProductsPage /> },
      { path: "enrollment", element: <EnrollmentPage /> },
      { path: "enrollment/class-batches", element: <ClassBatchPage /> },
      { path: "enrollment/insights", element: <EnrollmentInsightsRoute /> },
      { path: "enrollment/contracts", element: <ContractArchiveRoute /> },
      { path: "enrollment/changes", element: <EnrollmentChangesRoute /> },
      { path: "promotions", element: <PromotionsPage /> },
      { path: "teaching", element: <TeachingPage /> },
      { path: "portal", element: <PortalPage /> },
      {
        path: "teaching/unassigned",
        element: <UnassignedPage />,
      },
      { path: "timetable", element: <TimetablePage /> },
      { path: "free-slots", element: <FreeSlotPage /> },
      { path: "progress", element: <StudentProgressPage /> },
      { path: "teaching/reports", element: <TeacherReportsPage /> },
      {
        path: "teaching/lesson-reminders",
        element: <LessonRemindersPage />,
      },
      { path: "teaching/payroll", element: <PayrollPage /> },
      { path: "teaching/my-payroll", element: <MyPayrollPage /> },
      { path: "conflicts", element: <ConflictsPage /> },
      {
        path: "teaching/room-bookings",
        element: <RoomBookingPage />,
      },
      { path: "revenue", element: <RevenuePage /> },
      { path: "performance", element: <PerformancePage /> },
      { path: "approval", element: <ApprovalPage /> },
      { path: "finance", element: <FinancePage /> },
      { path: "finance/invoices", element: <InvoicesPage /> },
      { path: "finance/receipt-reviews", element: <ReceiptReviewsPage /> },
      {
        path: "finance/collection-summary",
        element: <CollectionPage />,
      },
      { path: "finance/class-revenue", element: <ClassRevenuePage /> },
      { path: "finance/school-revenue", element: <SchoolRevenuePage /> },
      {
        path: "finance/consumption",
        element: <ConsumptionReportPage />,
      },
      {
        path: "finance/balance-check",
        element: <BalanceCheckPage />,
      },
      { path: "finance/settlement", element: <SettlementWorkspacePage /> },
      {
        path: "finance/settlement-preview",
        element: <SettlementPreviewPage />,
      },
      {
        path: "finance/month-settlements",
        element: <MonthSettlementPage />,
      },
      { path: "finance/expenses", element: <ExpensePage /> },
      { path: "reports", element: <ReportsPage /> },
      { path: "reports/monthly", element: <MonthlyReportPage /> },
      { path: "reports/sales", element: <SalesReportPage /> },
      {
        path: "reports/advisor-performance",
        element: <AdvisorPerformancePage />,
      },
      { path: "audit", element: <AuditPage /> },
      { path: "audit/login-events", element: <LoginEventsPage /> },
      {
        path: "audit/external-writebacks",
        element: <ExternalWritebacksPage />,
      },
      { path: "migration", element: <MigrationPage /> },
      { path: "dictionaries", element: <DictionariesPage /> },
      { path: "business-numbers", element: <BusinessNumbersPage /> },
      { path: "documents", element: <DocumentsPage /> },
      { path: "permissions", element: <PermissionsPage /> },
      { path: "settings/branding", element: <BrandingPage /> },
      { path: "settings/bank-accounts", element: <BankAccountsPage /> },
      { path: "settings/display-options", element: <DisplayOptionsPage /> },
      { path: "settings/export-columns", element: <ExportColumnRulesPage /> },
      {
        path: "settings/notification-templates",
        element: <NotificationTemplatesPage />,
      },
      {
        path: "settings/approval-config",
        element: <ApprovalConfigPage />,
      },
      { path: "surveys", element: <SurveysPage /> },
      { path: "surveys/:publishId", element: <SurveyFillPage /> },
      { path: "login", element: <Navigate to="/" replace /> },
      { path: "change-password", element: <Navigate to="/" replace /> },
      { path: "*", element: <NotFound /> },
    ],
  },
]);
