import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
  Modal,
  Select,
  Space,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";

type Teacher = Pick<
  components["schemas"]["ResourceView"],
  "id" | "schoolId" | "version" | "name" | "active"
>;
type Operation = "SHARE" | "REVOKE";
type ChangePayload = {
  requestId: string;
  teacherId: string;
  expectedVersion: number;
  targetSchoolId: string;
  operation: Operation;
};

async function readPreview(
  teacherId: string,
  targetSchoolId: string,
  operation: Operation,
  expectedVersion: number,
) {
  const { data, response } = await api.GET(
    "/api/organization/teachers/{id}/shares/preview",
    {
      params: {
        path: { id: teacherId },
        query: { targetSchoolId, operation, expectedVersion },
      },
    },
  );
  if (!response.ok || !data) throw new Error("共享影响检查失败，请刷新后重试");
  return data;
}
type Preview = Awaited<ReturnType<typeof readPreview>>;

/** 单教师跨校共享配置；教师归属与账号角色不变，撤销前检查目标校未来课次。 */
export function TeacherShareDialog({
  open,
  teacher,
  onClose,
  onSaved,
}: {
  open: boolean;
  teacher?: Teacher;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [targetSchoolId, setTargetSchoolId] = useState<string>();
  const [preview, setPreview] = useState<Preview>();
  const [selectedCourses, setSelectedCourses] = useState<string[]>([]);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const requestId = useRef(newRequestId());
  const savedPayload = useRef<ChangePayload | undefined>(undefined);

  const targets = useQuery({
    queryKey: ["teacher-share-targets", teacher?.schoolId],
    enabled: open && !!teacher?.schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/teachers/shares/targets",
        {
          signal,
          params: { query: { ownerSchoolId: teacher!.schoolId! } },
        },
      );
      if (!response.ok || !data) throw new Error("无法读取可共享的目标学校");
      return data;
    },
  });
  const shares = useQuery({
    queryKey: ["teacher-shares", teacher?.id],
    enabled: open && !!teacher?.id,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/teachers/{id}/shares",
        { signal, params: { path: { id: teacher!.id! } } },
      );
      if (!response.ok || !data) throw new Error("无法读取教师共享清单");
      return data;
    },
  });
  const shared = shares.data?.schools?.some(
    (school) => school.id === targetSchoolId,
  );
  const courses = useQuery({
    queryKey: ["shared-teacher-courses", teacher?.id, targetSchoolId],
    enabled: open && !!teacher?.id && !!targetSchoolId && !!shared,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/schools/{schoolId}/teachers/{teacherId}/share-courses",
        {
          signal,
          params: {
            path: { schoolId: targetSchoolId!, teacherId: teacher!.id! },
          },
        },
      );
      if (!response.ok || !data) throw new Error("无法读取目标校课程资格");
      return data;
    },
  });

  useEffect(() => {
    if (!open) return;
    setTargetSchoolId(undefined);
    setPreview(undefined);
    setSelectedCourses([]);
    setError("");
    setBusy(false);
    requestId.current = newRequestId();
    savedPayload.current = undefined;
  }, [open, teacher?.id]);

  useEffect(() => {
    setSelectedCourses(courses.data?.curriculumIds ?? []);
  }, [courses.data]);

  function chooseTarget(value?: string) {
    setTargetSchoolId(value);
    setPreview(undefined);
    setError("");
    requestId.current = newRequestId();
    savedPayload.current = undefined;
  }

  async function checkImpact(operation: Operation) {
    if (!teacher?.id || !targetSchoolId) return;
    setError("");
    try {
      setPreview(
        await readPreview(
          teacher.id,
          targetSchoolId,
          operation,
          teacher.version ?? 0,
        ),
      );
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "共享影响检查失败");
    }
  }

  async function change(operation: Operation) {
    if (!teacher?.id || !targetSchoolId || !preview) return;
    if (
      operation === "REVOKE" &&
      (preview.blockers ?? []).some((item) => (item.count ?? 0) > 0)
    )
      return;
    if (!savedPayload.current) {
      savedPayload.current = {
        requestId: requestId.current,
        teacherId: teacher.id,
        expectedVersion: teacher.version ?? 0,
        targetSchoolId,
        operation,
      };
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/organization/teachers/shares", {
        headers: { [token.headerName!]: token.token! },
        body: savedPayload.current,
      });
      if (!response.ok) {
        if (response.status === 409) {
          setError("教师或未来课次状态已变化；请重新检查影响后再操作。");
          setPreview(undefined);
          savedPayload.current = undefined;
          requestId.current = newRequestId();
        } else if (response.status >= 500 || response.status === 408) {
          setError("提交结果尚未确认，可用相同请求重试并核对共享状态。");
        } else {
          setError("共享配置未完成，请核对权限后重试。");
        }
        return;
      }
      savedPayload.current = undefined;
      setPreview(undefined);
      requestId.current = newRequestId();
      await shares.refetch();
      onSaved();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "共享配置未完成");
    } finally {
      setBusy(false);
    }
  }

  async function saveCourses() {
    if (!teacher?.id || !targetSchoolId || !courses.data) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/organization/schools/{schoolId}/teachers/{teacherId}/share-courses",
        {
          headers: { [token.headerName!]: token.token! },
          params: { path: { schoolId: targetSchoolId, teacherId: teacher.id } },
          body: {
            requestId: newRequestId(),
            expectedShareVersion: courses.data.shareVersion,
            curriculumIds: selectedCourses,
          },
        },
      );
      if (!response.ok) {
        setError(
          response.status === 409
            ? "目标校资质或未来课次已变化；请刷新课程并先调整受影响课次。"
            : "目标校课程资格保存失败。",
        );
        return;
      }
      await courses.refetch();
      onSaved();
    } catch (reason) {
      setError(
        reason instanceof Error ? reason.message : "目标校课程资格保存失败",
      );
    } finally {
      setBusy(false);
    }
  }

  const selectedTarget = targets.data?.find(
    (item) => item.id === targetSchoolId,
  );
  const operation: Operation = shared ? "REVOKE" : "SHARE";
  const blockers = (preview?.blockers ?? []).filter(
    (item) => (item.count ?? 0) > 0,
  );

  return (
    <Modal
      title="跨校共享教师"
      open={open}
      onCancel={busy ? undefined : onClose}
      footer={null}
      destroyOnHidden
      width={720}
    >
      <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
        <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
          {teacher?.name ?? "当前教师"}
          仍归属原学校。共享关系只开放目标校业务选用；账号角色和人事资料权限不会随之改变。
        </Typography.Paragraph>
        {shares.data?.schools?.length ? (
          <div>
            <Typography.Text strong>已共享学校</Typography.Text>
            <ul>
              {shares.data.schools.map((school) => (
                <li key={school.id}>{school.name}</li>
              ))}
            </ul>
          </div>
        ) : null}
        {targets.isError ? (
          <Alert type="error" showIcon title="无法读取可共享的目标学校" />
        ) : null}
        <Space wrap>
          <Select
            aria-label="目标学校"
            placeholder="选择目标学校"
            style={{ minWidth: 240 }}
            loading={targets.isLoading}
            value={targetSchoolId}
            options={(targets.data ?? []).map((school) => ({
              value: school.id,
              label: school.active ? school.name : `${school.name}（停用）`,
              disabled:
                !school.active &&
                !shares.data?.schools?.some((item) => item.id === school.id),
            }))}
            onChange={chooseTarget}
          />
          <Button
            disabled={
              !targetSchoolId ||
              !teacher?.active ||
              (operation === "REVOKE" && !shared)
            }
            loading={busy}
            onClick={() => void checkImpact(operation)}
          >
            检查影响
          </Button>
        </Space>
        {error ? <Alert type="error" showIcon title={error} /> : null}
        {preview ? (
          <>
            {operation === "SHARE" ? (
              <Alert
                type="info"
                showIcon
                title={`将教师共享到${selectedTarget?.name ?? "目标学校"}。`}
              />
            ) : blockers.length ? (
              <Alert
                type="warning"
                showIcon
                title={blockers
                  .map((item) => `${item.summary}（${item.count ?? 0}）`)
                  .join("；")}
              />
            ) : (
              <Alert
                type="success"
                showIcon
                title="目标学校没有未来草稿或已发布课次，可以撤销共享。"
              />
            )}
            <Button
              type="primary"
              disabled={operation === "REVOKE" && blockers.length > 0}
              loading={busy}
              onClick={() => void change(operation)}
            >
              {operation === "SHARE" ? "确认共享" : "确认撤销共享"}
            </Button>
          </>
        ) : null}
        {shared ? (
          <div>
            <Typography.Title level={5}>目标校可授课程</Typography.Title>
            {courses.isError ? (
              <Alert type="error" showIcon title="无法读取目标校课程资格" />
            ) : null}
            {courses.data?.courseCheck ? (
              <Alert
                type="info"
                showIcon
                title="目标校已开启教师资质校验；移除课程前会检查未来课次，有受影响课次时须先调整。"
              />
            ) : null}
            <Checkbox.Group
              value={selectedCourses}
              options={(courses.data?.options ?? []).map((course) => ({
                value: course.id ?? "",
                label: course.active
                  ? (course.name ?? "未命名课程")
                  : `${course.name ?? "未命名课程"}（停用）`,
                disabled:
                  !course.active &&
                  (!course.id || !selectedCourses.includes(course.id)),
              }))}
              onChange={(values) => setSelectedCourses(values as string[])}
            />
            <div style={{ marginTop: 12 }}>
              <Button
                type="primary"
                disabled={
                  !courses.data ||
                  (selectedCourses.length ===
                    (courses.data.curriculumIds ?? []).length &&
                    selectedCourses.every((id) =>
                      (courses.data!.curriculumIds ?? []).includes(id),
                    ))
                }
                loading={busy}
                onClick={() => void saveCourses()}
              >
                保存目标校课程
              </Button>
            </div>
          </div>
        ) : null}
      </Space>
    </Modal>
  );
}
