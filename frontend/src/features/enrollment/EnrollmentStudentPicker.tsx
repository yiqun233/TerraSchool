import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Input, Select, Alert, Button } from "antd";
import { api } from "../../shared/http";
export function EnrollmentStudentPicker({
  schoolId,
  value,
  onChange,
  disabled,
}: {
  schoolId: string;
  value?: string;
  onChange: (id?: string, campusId?: string) => void;
  disabled: boolean;
}) {
  const [text, setText] = useState("");
  const [search, setSearch] = useState("");
  const students = useQuery({
    queryKey: ["enrollment-student-options", schoolId, search],
    enabled: !!search && !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/archive/students", {
        params: { query: { schoolId, search, size: 10, page: 0 } },
        signal,
      });
      if (!response.ok || !data)
        throw new Error(
          response.status === 403
            ? "当前账号无权查看学员档案"
            : "无法检索学员档案",
        );
      return (data.items ?? []).filter((item) => item.schoolId === schoolId);
    },
  });
  return (
    <>
      <div style={{ marginBottom: 6 }}>报名学员（必选）</div>
      <Input.Search
        aria-label="检索本校学员"
        placeholder="按姓名或学员号检索学员"
        allowClear
        value={text}
        disabled={disabled}
        onChange={(e) => {
          setText(e.target.value);
          setSearch("");
          if (value) onChange(undefined);
        }}
        onSearch={(v) => {
          if (search && v.trim() === search) void students.refetch();
          else setSearch(v.trim());
        }}
      />
      {students.error && (
        <Alert
          type="error"
          title={students.error.message}
          action={<Button onClick={() => void students.refetch()}>重试</Button>}
        />
      )}
      <Select
        aria-label="选择学员"
        style={{ width: "100%", marginTop: 8 }}
        value={value}
        onChange={(id) =>
          onChange(
            id,
            students.data?.find((student) => student.id === id)?.campusId,
          )
        }
        loading={students.isFetching}
        disabled={disabled}
        options={
          students.isSuccess
            ? students.data.map((item) => ({
                value: item.id,
                label: `${item.studentNo} ${item.name}`,
              }))
            : []
        }
        placeholder="请先检索并选择学员"
        notFoundContent={
          !search
            ? "先输入姓名或学员号检索"
            : students.isFetching
              ? "正在检索…"
              : students.error
                ? "检索失败"
                : "本校没有符合条件的学员"
        }
      />
    </>
  );
}
