// 员工类型=雇佣关系，教师类型=授课身份；两套枚举独立，取值来自旧系统字典。
export type ResourceKind = "EMPLOYEE" | "TEACHER" | "ROOM";

const EMPLOYEE_TYPES = [
  { value: "OFFICIAL", label: "正式员工" },
  { value: "TRIAL", label: "试用期员工" },
  { value: "TEMP", label: "临时员工" },
];

const TEACHER_TYPES = [
  { value: "FULL_TIME", label: "全职" },
  { value: "SPECIAL_TIME", label: "专职" },
  { value: "PART_TIME", label: "兼职" },
  { value: "INTERNSHIP", label: "实习" },
  { value: "NO_FULL_TIME", label: "非全日制" },
];

export const typeOptions = (kind: ResourceKind) =>
  kind === "EMPLOYEE"
    ? EMPLOYEE_TYPES
    : kind === "TEACHER"
      ? TEACHER_TYPES
      : [];

export const typeLabel = (kind: ResourceKind, value?: string | null) =>
  typeOptions(kind).find((item) => item.value === value)?.label ?? "—";
