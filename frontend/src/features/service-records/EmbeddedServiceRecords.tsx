import { usePageActions } from "../../app/session";
import { InterviewPanel } from "./InterviewPanel";
import { RenewalPanel } from "./RenewalPanel";
import { ExamPanel } from "./ExamPanel";

type Context = { schoolId?: string; onUnauthorized: () => void } & (
  | { studentId: string; classId?: never }
  | { classId: string; studentId?: never }
);

export function EmbeddedServiceRecords({
  schoolId,
  studentId,
  classId,
  onUnauthorized,
}: Context) {
  const actions = usePageActions();
  if (!schoolId || (!studentId && !classId)) return null;
  const props = { compact: true, fixedSchoolId: schoolId, onUnauthorized };
  return (
    <div key={JSON.stringify([schoolId, studentId, classId])}>
      {actions?.includes("SERVICE_INTERVIEW_READ") && (
        <InterviewPanel
          {...props}
          fixedStudentId={studentId}
          fixedClassId={classId}
        />
      )}
      {studentId && actions?.includes("RENEWAL_INTENT_READ") && (
        <RenewalPanel {...props} fixedStudentId={studentId} />
      )}
      {classId && actions?.includes("EXAM_READ") && (
        <ExamPanel {...props} fixedClassId={classId} />
      )}
    </div>
  );
}
