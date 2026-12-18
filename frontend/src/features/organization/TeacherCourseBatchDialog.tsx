import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Modal, Radio, Select, Space, Table, Tag } from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";

type Teacher = Pick<
  components["schemas"]["ResourceView"],
  "id" | "schoolId" | "version" | "name"
>;
type CourseOption = components["schemas"]["CourseOption"];
type BatchRequest = components["schemas"]["CourseBatchRequest"];
type BatchResult = components["schemas"]["CourseBatchResult"];
type BatchItem = components["schemas"]["CourseBatchItem"];

/** 对同校明确勾选教师批量增减课程；部分成功与未知结果都保留原请求身份以便安全续办。 */
export function TeacherCourseBatchDialog({
  open,
  schoolId,
  teachers,
  onClose,
  onSaved,
}: {
  open: boolean;
  schoolId?: string;
  teachers: Teacher[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [operation, setOperation] = useState<"ADD" | "REMOVE">("ADD");
  const [curriculumIds, setCurriculumIds] = useState<string[]>([]);
  const [saving, setSaving] = useState(false);
  const [locked, setLocked] = useState(false);
  const [error, setError] = useState("");
  const [result, setResult] = useState<BatchResult | null>(null);
  const requestId = useRef(newRequestId());
  const payload = useRef<BatchRequest | null>(null);
  const session = useRef(0);
  const sameSchool =
    !!schoolId &&
    teachers.length > 0 &&
    teachers.every((row) => row.schoolId === schoolId);
  const courses = useQuery({
    queryKey: ["teacher-course-batch-options", schoolId],
    enabled: open && !!schoolId,
    queryFn: async ({ signal }): Promise<CourseOption[]> => {
      const { data, response } = await api.GET(
        "/api/organization/schools/{id}/teacher-courses",
        { signal, params: { path: { id: schoolId! } } },
      );
      if (!response.ok || !data) throw new Error("无法读取本校可授课程");
      return data;
    },
  });

  useEffect(() => {
    session.current += 1;
    if (!open) return;
    setOperation("ADD");
    setCurriculumIds([]);
    setSaving(false);
    setLocked(false);
    setError("");
    setResult(null);
    requestId.current = newRequestId();
    payload.current = null;
    return () => {
      session.current += 1;
    };
  }, [open]);

  function close() {
    if (saving || locked) return;
    onClose();
  }

  function buildPayload(): BatchRequest | null {
    if (!sameSchool || !schoolId) {
      setError("批量增减课程只能选择同一所学校的教师。");
      return null;
    }
    if (teachers.length > 100) {
      setError("一次最多选择 100 名教师，请缩小选择范围。");
      return null;
    }
    if (!curriculumIds.length) {
      setError("请至少选择一门课程。");
      return null;
    }
    return {
      requestId: requestId.current,
      teachers: teachers.map((teacher) => ({
        teacherId: teacher.id!,
        expectedVersion: teacher.version ?? 0,
      })),
      operation,
      curriculumIds,
      expectedCount: teachers.length,
    };
  }

  async function submit(frozen: BatchRequest) {
    if (saving || !schoolId) return;
    const sessionAtStart = session.current;
    setSaving(true);
    setError("");
    try {
      const token = await csrf();
      if (sessionAtStart !== session.current) return;
      const {
        data,
        error: apiError,
        response,
      } = await api.POST(
        "/api/organization/schools/{id}/teacher-courses/batch",
        {
          headers: { [token.headerName!]: token.token! },
          params: { path: { id: schoolId } },
          body: frozen,
        },
      );
      if (sessionAtStart !== session.current) return;
      if (!response.ok || !data) {
        const status = response.status;
        const code = (apiError as { code?: string } | undefined)?.code;
        if (status >= 500 || status === 408) {
          setLocked(true);
          setError("提交结果尚未确认，可用相同请求重试并核对逐项结果。");
        } else {
          payload.current = null;
          requestId.current = newRequestId();
          setLocked(false);
          setError(
            status === 403 || code === "ACCESS_DENIED"
              ? "学校或教师范围权限已变化，请刷新列表后重新选择。"
              : code === "IDEMPOTENCY_MISMATCH"
                ? "请求身份与已提交内容不一致，请关闭后重新确认。"
                : "批量请求被拒绝，请刷新后重新选择教师和课程。",
          );
        }
        return;
      }
      setResult(data);
      setLocked(false);
      onSaved();
    } catch {
      if (sessionAtStart !== session.current) return;
      setLocked(true);
      setError("提交结果尚未确认，可用相同请求重试并核对逐项结果。");
    } finally {
      if (sessionAtStart === session.current) setSaving(false);
    }
  }

  function confirm() {
    if (saving) return;
    if (locked || result) {
      if (payload.current) void submit(payload.current);
      return;
    }
    const frozen = buildPayload();
    if (!frozen) return;
    payload.current = frozen;
    void submit(frozen);
  }

  const failed = result?.items?.filter((item) => !item.ok) ?? [];
  const retryableFailures = failed.filter(
    (item) =>
      !["ACCESS_DENIED", "INVALID_INPUT", "VERSION_CONFLICT"].includes(
        item.code ?? "",
      ),
  );
  const courseNames = (courses.data ?? [])
    .filter((course) => curriculumIds.includes(course.id ?? ""))
    .map((course) => course.name)
    .filter(Boolean);
  const selectedInactiveCourse = (courses.data ?? []).some(
    (course) => curriculumIds.includes(course.id ?? "") && !course.active,
  );

  return (
    <Modal
      title={`批量${operation === "ADD" ? "增加" : "移除"}可授课程 ${teachers.length} 名教师`}
      open={open}
      onCancel={close}
      closable={!saving && !locked}
      keyboard={!saving && !locked}
      mask={{ closable: !saving && !locked }}
      width={820}
      destroyOnHidden
      footer={
        result ? (
          <>
            {(retryableFailures.length > 0 || locked) && payload.current ? (
              <Button type="primary" loading={saving} onClick={confirm}>
                重试相同请求（只续办失败项）
              </Button>
            ) : null}
            <Button onClick={close} disabled={saving || locked}>
              关闭
            </Button>
          </>
        ) : (
          <>
            <Button onClick={close} disabled={saving || locked}>
              取消
            </Button>
            <Button
              type="primary"
              loading={saving}
              onClick={confirm}
              disabled={
                saving ||
                !sameSchool ||
                teachers.length > 100 ||
                !curriculumIds.length ||
                (operation === "ADD" && selectedInactiveCourse)
              }
            >
              {locked
                ? "重试相同请求"
                : `确认${operation === "ADD" ? "增加" : "移除"}`}
            </Button>
          </>
        )
      }
    >
      {!sameSchool ? (
        <Alert
          type="error"
          showIcon
          title="批量增减课程只能选择同一所学校的教师。"
        />
      ) : teachers.length > 100 ? (
        <Alert
          type="error"
          showIcon
          title="一次最多选择 100 名教师，请缩小选择范围。"
        />
      ) : null}
      {error ? (
        <Alert type={locked ? "warning" : "error"} showIcon title={error} />
      ) : null}
      {result ? (
        <>
          <Alert
            type={failed.length ? "warning" : "success"}
            showIcon
            title={`共 ${result.scopeCount} 名，成功 ${result.succeeded} 名，失败 ${result.failed} 名。`}
            description={
              failed.length
                ? "已成功教师不会因重试再次变更；失败项会重新检查版本和未来课次。版本冲突请刷新后新建一次批量操作。"
                : "课程资质已更新，教师目录已刷新。"
            }
          />
          <Table<BatchItem>
            rowKey="teacherId"
            dataSource={result.items ?? []}
            pagination={false}
            size="small"
            columns={[
              {
                title: "结果",
                dataIndex: "ok",
                render: (ok: boolean) => (
                  <Tag color={ok ? "green" : "red"}>{ok ? "成功" : "失败"}</Tag>
                ),
              },
              {
                title: "教师",
                dataIndex: "teacherId",
                render: (id: string) =>
                  teachers.find((teacher) => teacher.id === id)?.name ?? id,
              },
              {
                title: "说明",
                dataIndex: "code",
                render: (code?: string) =>
                  code === "TEACHER_COURSE_HAS_FUTURE_LESSONS"
                    ? "仍有未来课次使用该课程，先调整课次再重试"
                    : code === "VERSION_CONFLICT"
                      ? "教师资料已被其他操作修改，请刷新后重试"
                      : (code ?? "—"),
              },
            ]}
          />
        </>
      ) : (
        <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
          <Alert
            type="info"
            showIcon
            title={`已选择 ${teachers.length} 名教师。每位教师逐项保存；部分失败可原样续办。`}
          />
          <Radio.Group
            value={operation}
            onChange={(event) =>
              setOperation(event.target.value as "ADD" | "REMOVE")
            }
            options={[
              { label: "增加可授课程", value: "ADD" },
              { label: "移除可授课程", value: "REMOVE" },
            ]}
          />
          <Select
            mode="multiple"
            showSearch
            optionFilterProp="label"
            loading={courses.isPending}
            status={courses.error ? "error" : undefined}
            placeholder="选择一门或多门课程"
            value={curriculumIds}
            onChange={setCurriculumIds}
            options={(courses.data ?? []).map((course) => ({
              value: course.id!,
              label: course.name,
              disabled: operation === "ADD" && !course.active,
            }))}
          />
          {courses.error ? (
            <Alert
              type="error"
              showIcon
              title="无法读取本校课程，请刷新后重试。"
            />
          ) : null}
          {operation === "ADD" && selectedInactiveCourse ? (
            <Alert
              type="warning"
              showIcon
              title="新增可授课程只能选择启用课程，请移除已停用课程后再新增。"
            />
          ) : null}
          <div>
            即将对 <strong>{teachers.length}</strong> 名教师
            {operation === "ADD" ? "增加" : "移除"}：
            {courseNames.length
              ? courseNames.join("、")
              : `${curriculumIds.length} 门课程`}
          </div>
        </Space>
      )}
    </Modal>
  );
}
