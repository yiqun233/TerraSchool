import { useSession } from "../../app/session";
import { findNav, visibleNavigation } from "../../app/navigation";
import { Tabs } from "antd";
import { useLocation, useNavigate, useSearchParams } from "react-router-dom";
import { Page, PageHeader } from "../../shared/ui/Page";
import { ExamPanel } from "./ExamPanel";
import { InterviewPanel } from "./InterviewPanel";
import { RenewalPanel } from "./RenewalPanel";

type Section = "interviews" | "exams" | "renewals";

const SECTION_PATH: Record<Section, string> = {
  interviews: "/service-records/interviews",
  exams: "/service-records/exams",
  renewals: "/service-records/renewals",
};

function sectionOf(pathname: string): Section {
  if (pathname.includes("/service-records/exams")) return "exams";
  if (pathname.includes("/service-records/renewals")) return "renewals";
  return "interviews";
}

/** 学员服务记录工作台：访谈、考试、续费意愿三个页签共用壳层。 */
export function ServiceRecordsWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const tabs = visibleNavigation(permissions, false)
    .filter(
      (item) => item.enabled && Object.values(SECTION_PATH).includes(item.path),
    )
    .map((item) => ({ key: item.path, label: item.label }));
  const location = useLocation();
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const current = findNav(location.pathname);
  const section = sectionOf(current?.path ?? location.pathname);
  const schoolId = params.get("schoolId") ?? undefined;
  const studentId = params.get("studentId") ?? undefined;
  const classId = params.get("classId") ?? undefined;
  const embedded = !!(studentId || classId);

  return (
    <Page key={JSON.stringify([schoolId, studentId, classId])}>
      <PageHeader
        title={current?.title ?? "学员服务记录"}
        description="访谈登记、考试组织与成绩、续费意愿跟踪；按学校与数据范围隔离，提交与发布后留痕可查。"
      />
      {embedded || tabs.length < 2 ? null : (
        <Tabs
          activeKey={SECTION_PATH[section]}
          onChange={(path) =>
            navigate({ pathname: path, search: location.search })
          }
          items={tabs}
        />
      )}
      {section === "interviews" ? (
        <InterviewPanel
          onUnauthorized={onUnauthorized}
          fixedSchoolId={schoolId}
          fixedStudentId={studentId}
          fixedClassId={classId}
        />
      ) : null}
      {section === "exams" ? (
        <ExamPanel
          onUnauthorized={onUnauthorized}
          fixedSchoolId={schoolId}
          fixedStudentId={studentId}
          fixedClassId={classId}
        />
      ) : null}
      {section === "renewals" ? (
        <RenewalPanel
          onUnauthorized={onUnauthorized}
          fixedSchoolId={schoolId}
          fixedStudentId={studentId}
        />
      ) : null}
    </Page>
  );
}
