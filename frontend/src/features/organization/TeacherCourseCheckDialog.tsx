import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Modal, Space, Switch } from "antd";
import { api, csrf } from "../../shared/http";

export function TeacherCourseCheckDialog({
  open,
  schoolId,
  onClose,
  onSaved,
}: {
  open: boolean;
  schoolId?: string;
  onClose: () => void;
  onSaved: () => void;
}) {
  const client = useQueryClient();
  const [target, setTarget] = useState<boolean>();
  const [busy, setBusy] = useState(false);
  const [locked, setLocked] = useState(false);
  const [error, setError] = useState("");
  const sending = useRef(false);
  const state = useQuery({
    queryKey: ["teacher-course-check", schoolId],
    enabled: open && !!schoolId,
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const result = await api.GET(
        "/api/organization/schools/{id}/teacher-course-check",
        { signal, params: { path: { id: schoolId! } } },
      );
      if (!result.response.ok || !result.data)
        throw new Error("无法读取学校资质校验设置，请核对教师维护权限。");
      return result.data;
    },
  });
  useEffect(() => {
    if (open && state.data) {
      setTarget(state.data.enabled);
      setLocked(false);
      setError("");
    }
  }, [open, state.data?.enabled, state.data?.version]);
  const preview = useQuery({
    queryKey: [
      "teacher-course-check-preview",
      schoolId,
      target,
      state.data?.version,
    ],
    enabled: open && !!schoolId && target !== undefined && !!state.data,
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const result = await api.GET(
        "/api/organization/schools/{id}/teacher-course-check/preview",
        {
          signal,
          params: { path: { id: schoolId! }, query: { enabled: target! } },
        },
      );
      if (!result.response.ok || !result.data)
        throw new Error("无法读取开启影响，请稍后重试。");
      return result.data;
    },
  });

  function close() {
    if (busy || locked) return;
    setTarget(undefined);
    setError("");
    onClose();
  }

  async function save() {
    if (
      sending.current ||
      locked ||
      !schoolId ||
      !state.data ||
      !preview.data ||
      target === undefined ||
      target === state.data.enabled
    )
      return;
    sending.current = true;
    setBusy(true);
    setError("");
    let sent = false;
    try {
      const token = await csrf();
      sent = true;
      const result = await api.POST(
        "/api/organization/schools/{id}/teacher-course-check",
        {
          params: { path: { id: schoolId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: preview.data.version,
            enabled: target,
            impactToken: preview.data.impactToken,
          },
        },
      );
      if (!result.response.ok || !result.data) {
        const code = (result.error as { code?: string } | undefined)?.code;
        if (result.response.status >= 500 || result.response.status === 408) {
          setLocked(true);
          setError("提交结果尚未确认。关闭后重新打开，核对学校当前开关状态。");
        } else if (code === "COURSE_CHECK_HAS_UNQUALIFIED_FUTURE_LESSONS") {
          setError(
            preview.data.detailsVisible
              ? "仍有未满足资质的未来课次，请先调整课次后重新预览。"
              : "仍有未满足资质的未来课次，请联系有教务读取权限的人员核查并调整。",
          );
          void preview.refetch();
        } else if (code === "COURSE_CHECK_IMPACT_CHANGED") {
          setError("学校设置或未来课次已变化，请核对更新后的影响预览。");
          void state.refetch();
        } else if (result.response.status === 409) {
          setError("学校资料已变化，请重新读取后再操作。");
          void state.refetch();
        } else if (result.response.status === 403) {
          setError("当前教师维护权限不足或学校已停用。");
        } else {
          setError("设置未保存，请稍后重试。");
        }
        return;
      }
      setTarget(undefined);
      onClose();
      await client.invalidateQueries({
        queryKey: ["teacher-course-check", schoolId],
      });
      onSaved();
    } catch {
      if (sent) {
        setLocked(true);
        setError("提交结果尚未确认。关闭后重新打开，核对学校当前开关状态。");
      } else {
        setError("无法获取安全令牌，请重试。");
      }
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  const impactCount = preview.data?.affectedLessonCount;
  const blockedByImpact =
    target === true && impactCount != null && impactCount > 0;
  return (
    <Modal
      title="学校教师资质校验"
      open={open}
      onCancel={close}
      closable={!busy && !locked}
      keyboard={!busy && !locked}
      mask={{ closable: !busy && !locked }}
      destroyOnHidden
      footer={
        <Space>
          <Button onClick={close} disabled={busy || locked}>
            关闭
          </Button>
          <Button
            type="primary"
            loading={busy}
            disabled={
              locked ||
              !state.data ||
              !preview.data ||
              target === undefined ||
              target === state.data.enabled ||
              blockedByImpact
            }
            onClick={() => void save()}
          >
            保存设置
          </Button>
        </Space>
      }
    >
      {state.isFetching ? <p>正在读取学校设置…</p> : null}
      {state.error ? (
        <Alert type="error" showIcon title={state.error.message} />
      ) : null}
      {state.data && target !== undefined ? (
        <>
          <p>
            资质校验影响该校后续排课和教师替换：只允许选取已维护可授课程的启用教师。
          </p>
          <Space align="center">
            <span>开启资质校验</span>
            <Switch
              checked={target}
              disabled={busy || locked}
              onChange={(value) => {
                setError("");
                setTarget(value);
              }}
              aria-label="开启教师资质校验"
            />
            <span>{target ? "已开启" : "已关闭"}</span>
          </Space>
          <div aria-live="polite" style={{ marginTop: 16 }}>
            {preview.isFetching ? <p>正在检查未来课次…</p> : null}
            {preview.error ? (
              <Alert type="error" showIcon title={preview.error.message} />
            ) : null}
            {preview.data ? (
              target && !preview.data.detailsVisible ? (
                <Alert
                  type="info"
                  showIcon
                  title="已生成服务端影响校验；当前账号没有教务读取范围，课次明细会隐藏。若仍有不合格课次，开启会被阻断。"
                />
              ) : target && impactCount != null && impactCount > 0 ? (
                <Alert
                  type="warning"
                  showIcon
                  title={`开启会影响 ${impactCount} 个未来课次；先调整这些课次，再重新预览。`}
                  description={
                    <ul>
                      {(preview.data.lessons ?? []).map((lesson) => (
                        <li key={lesson.lessonId}>
                          {lesson.lessonDate} {lesson.startsAt}–{lesson.endsAt}
                          ，{lesson.className} /{" "}
                          {lesson.teacherName ?? "未命名教师"} /{" "}
                          {lesson.curriculumName}
                        </li>
                      ))}
                      {preview.data.truncated ? (
                        <li>其余课次已省略，请按服务端总数处理。</li>
                      ) : null}
                    </ul>
                  }
                />
              ) : target ? (
                <Alert
                  type="success"
                  showIcon
                  title="未发现会因开启校验而失效的未来课次。"
                />
              ) : (
                <Alert
                  type="info"
                  showIcon
                  title="关闭校验只影响之后的排课校验，不修改现有教师课程关系。"
                />
              )
            ) : null}
          </div>
        </>
      ) : null}
      {error ? (
        <Alert type="error" showIcon title={error} style={{ marginTop: 12 }} />
      ) : null}
    </Modal>
  );
}
