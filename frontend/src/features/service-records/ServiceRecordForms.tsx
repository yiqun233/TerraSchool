import { toLocalInput } from "../../shared/businessTime";
import { useQuery } from "@tanstack/react-query";
import { Alert, Select, Space, Typography } from "antd";
import { useEffect, useMemo, useState } from "react";
import { SessionExpired } from "../../shared/http";
import { useSession } from "../../app/session";
import {
  ServiceRecordProblem,
  listClasses,
  searchStudents,
  type ClassOption,
  type StudentOption,
} from "./serviceRecordsClient";

export interface PanelProps {
  grantedActions?: string[];
  onUnauthorized: () => void;
  /** 嵌入学员详情或班级页时固定学校；独立页为空。 */
  fixedSchoolId?: string;
  fixedStudentId?: string;
  fixedClassId?: string;
  compact?: boolean;
}

export function today() {
  return toLocalInput(new Date().toISOString()).slice(0, 10);
}

export function dateTimeText(value: string | null | undefined) {
  if (!value) return "—";
  return toLocalInput(value).replace("T", " ") || "—";
}

export function errorText(error: unknown) {
  if (error instanceof ServiceRecordProblem) return error.message;
  if (error instanceof Error) return error.message;
  return "操作没有完成，请稍后重试。";
}

export function useUnauthorizedEffect(
  error: unknown,
  onUnauthorized: () => void,
) {
  useEffect(() => {
    if (error instanceof SessionExpired) onUnauthorized();
  }, [error, onUnauthorized]);
}

export function useSchoolOptions() {
  const { permissions } = useSession();
  const readable = permissions?.readableSchoolIds ?? [];
  const query = useQuery({
    queryKey: ["service-record-school-options"],
    enabled: !!permissions?.canReadOrganizations,
    retry: false,
    queryFn: async ({ signal }) => {
      const response = await fetch("/api/organization/school-options?search=", {
        credentials: "same-origin",
        signal,
      });
      if (!response.ok) return [];
      return (await response.json()) as { id: string; name: string }[];
    },
  });
  return useMemo(() => {
    const named = new Map(
      (query.data ?? []).map((item) => [item.id, item.name]),
    );
    return readable.map((id) => ({
      id,
      name: named.get(id) ?? `学校 ${id.slice(0, 8)}`,
    }));
  }, [query.data, readable.join(",")]);
}

export function SchoolSelect({
  value,
  onChange,
  disabled,
}: {
  value?: string;
  onChange?: (value: string) => void;
  disabled?: boolean;
}) {
  const options = useSchoolOptions();
  return (
    <Select
      aria-label="学校"
      value={value}
      onChange={onChange}
      disabled={disabled}
      placeholder="选择学校"
      options={options.map((item) => ({ value: item.id, label: item.name }))}
      style={{ minWidth: 180 }}
    />
  );
}

export function StudentSelect({
  schoolId,
  value,
  onChange,
  disabled,
}: {
  schoolId?: string;
  value?: string;
  onChange?: (value: string | undefined) => void;
  disabled?: boolean;
}) {
  const [search, setSearch] = useState("");
  const students = useQuery({
    queryKey: ["service-record-students", schoolId, search],
    enabled: !!schoolId,
    retry: false,
    queryFn: () => searchStudents(schoolId ?? "", search),
  });
  const options: StudentOption[] = students.data ?? [];
  return (
    <Select
      aria-label="学员"
      showSearch
      allowClear
      value={value}
      onChange={onChange}
      disabled={disabled || !schoolId}
      placeholder={schoolId ? "搜索学员姓名或学号" : "先选择学校"}
      filterOption={false}
      onSearch={setSearch}
      options={options.map((item) => ({
        value: item.id,
        label: `${item.name}（${item.studentNo}）`,
      }))}
      notFoundContent={students.isPending ? "正在读取…" : "没有匹配学员"}
      style={{ minWidth: 240 }}
    />
  );
}

export function StudentMultiSelect({
  schoolId,
  value,
  onChange,
}: {
  schoolId?: string;
  value?: string[];
  onChange?: (value: string[]) => void;
}) {
  const [search, setSearch] = useState("");
  const students = useQuery({
    queryKey: ["service-record-students", schoolId, search],
    enabled: !!schoolId,
    retry: false,
    queryFn: () => searchStudents(schoolId ?? "", search),
  });
  return (
    <Select
      aria-label="指定学员"
      mode="multiple"
      showSearch
      allowClear
      value={value}
      onChange={(next) => onChange?.(next)}
      disabled={!schoolId}
      placeholder={schoolId ? "搜索并选择学员" : "先选择学校"}
      filterOption={false}
      onSearch={setSearch}
      options={(students.data ?? []).map((item) => ({
        value: item.id,
        label: `${item.name}（${item.studentNo}）`,
      }))}
      notFoundContent={students.isPending ? "正在读取…" : "没有匹配学员"}
      style={{ minWidth: 240 }}
    />
  );
}

export function useClassOptions(schoolId?: string) {
  return useQuery({
    queryKey: ["service-record-classes", schoolId],
    enabled: !!schoolId,
    retry: false,
    queryFn: () => listClasses(schoolId ?? ""),
  });
}

export function ClassSelect({
  schoolId,
  value,
  onChange,
  multiple,
  disabled,
}: {
  schoolId?: string;
  value?: string | string[];
  onChange?: (value: string | string[] | undefined) => void;
  multiple?: boolean;
  disabled?: boolean;
}) {
  const classes = useClassOptions(schoolId);
  const options = (classes.data ?? []).map((item: ClassOption) => ({
    value: item.id,
    label: `${item.name}${item.status === "ACTIVE" ? "" : "（非在读）"}`,
  }));
  return (
    <Select
      aria-label="班级"
      mode={multiple ? "multiple" : undefined}
      allowClear
      value={value}
      onChange={onChange}
      disabled={disabled || !schoolId}
      placeholder={schoolId ? "选择班级" : "先选择学校"}
      options={options}
      notFoundContent={classes.isPending ? "正在读取…" : "该学校暂无班级"}
      style={{ minWidth: 220 }}
    />
  );
}

export function PanelError({
  message,
  onClose,
}: {
  message: string;
  onClose: () => void;
}) {
  if (!message) return null;
  return (
    <Alert
      type="warning"
      showIcon
      closable
      onClose={onClose}
      message={message}
      style={{ marginBottom: 12 }}
    />
  );
}

export function ReadOnlyHint({ children }: { children: string }) {
  return (
    <Typography.Text type="secondary">
      <Space size={4}>{children}</Space>
    </Typography.Text>
  );
}
