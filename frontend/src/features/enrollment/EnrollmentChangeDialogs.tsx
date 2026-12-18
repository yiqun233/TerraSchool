import { QueryContent } from "../../shared/ui/Page";
import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Form, Input, Modal, Select, Table } from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { checked, errorMessage } from "../shared/commercial";
import { StatusTag } from "../../shared/ui/Page";
import type { components } from "../../shared/generated/api";
import type { EnrollmentView } from "./enrollmentShared";

// 报名变更对话框：更正、退班、延期与自选课一次性报价共用同一套幂等与错误呈现方式。

type Campus = components["schemas"]["Campus"];
type ConsultantOption = components["schemas"]["ConsultantOption"];
type ClassView = components["schemas"]["ClassView"];
type WithdrawalView = components["schemas"]["WithdrawalView"];
type DeferralView = components["schemas"]["DeferralView"];
type CustomQuoteView = components["schemas"]["CustomQuoteView"];

export const WITHDRAWAL_LABEL: Record<string, string> = {
  PENDING: "待审批",
  APPROVED: "已审批，可执行",
  EXECUTED: "已退班",
};

export const DEFERRAL_LABEL: Record<string, string> = {
  PENDING: "待审批",
  APPLIED: "已延期",
};

export const QUOTE_LABEL: Record<string, string> = {
  DRAFT: "草稿",
  CONFIRMED: "已确认",
  ENROLLED: "已报名",
};

/** 业务日期统一按本地日历取当天，避免跨时区把报名落在前一天。 */
export function businessToday() {
  const now = new Date();
  const month = String(now.getMonth() + 1).padStart(2, "0");
  const day = String(now.getDate()).padStart(2, "0");
  return `${now.getFullYear()}-${month}-${day}`;
}

function useCampuses(schoolId?: string) {
  return useQuery({
    queryKey: ["enrollment-change-campuses", schoolId],
    enabled: !!schoolId,
    queryFn: async ({ signal }): Promise<Campus[]> => {
      const { data, response } = await api.GET(
        "/api/enrollment/schools/{schoolId}/campuses",
        { params: { path: { schoolId: schoolId! } }, signal },
      );
      return response.ok && data ? data : [];
    },
  });
}

function useConsultants(schoolId?: string) {
  return useQuery({
    queryKey: ["enrollment-change-consultants", schoolId],
    enabled: !!schoolId,
    queryFn: async ({ signal }): Promise<ConsultantOption[]> => {
      const { data, response } = await api.GET(
        "/api/enrollment/schools/{schoolId}/consultants",
        { params: { path: { schoolId: schoolId! } }, signal },
      );
      return response.ok && data ? data : [];
    },
  });
}

function useClasses(schoolId?: string) {
  return useQuery({
    queryKey: ["enrollment-change-classes", schoolId],
    enabled: !!schoolId,
    queryFn: async ({ signal }): Promise<ClassView[]> => {
      const { data, response } = await api.GET("/api/teaching/classes", {
        params: { query: { schoolId: schoolId! } },
        signal,
      });
      return response.ok && data ? data : [];
    },
  });
}

type CorrectionValues = {
  reason: string;
  enrolledOn?: string;
  consultantId?: string;
  campusId?: string;
  remark?: string;
};

/** 报名更正：日期、顾问、校区、备注与尚未产生事实时的课程课时。 */
export function EnrollmentCorrectionDialog({
  enrollment,
  onCancel,
  onSaved,
  onUnauthorized,
}: {
  enrollment: EnrollmentView;
  onCancel: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<CorrectionValues>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef<{ key: string; id: string } | null>(null);
  const campuses = useCampuses(enrollment.schoolId);
  const consultants = useConsultants(enrollment.schoolId);
  const courses = enrollment.courses ?? [];
  const [hours, setHours] = useState<Record<string, string>>(() => {
    const initial: Record<string, string> = {};
    for (const course of courses)
      if (course.curriculumId)
        initial[course.curriculumId] = course.hours ?? "";
    return initial;
  });

  async function submit(values: CorrectionValues) {
    if (!enrollment.id || busy) return;
    setBusy(true);
    setError("");
    // 同一份表单内容重试复用同一 requestId；改动任一项才换新的请求号。
    const key = JSON.stringify(values);
    let requestId = pending.current?.key === key ? pending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      pending.current = { key, id: requestId };
    }
    const changedCourses = courses
      .filter(
        (course) =>
          course.curriculumId &&
          hours[course.curriculumId] !== (course.hours ?? ""),
      )
      .map((course) => ({
        curriculumId: course.curriculumId!,
        hours: hours[course.curriculumId!].trim(),
      }));
    try {
      const token = await csrf();
      checked(
        await api.PUT("/api/enrollment/enrollments/{id}/corrections", {
          params: { path: { id: enrollment.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            expectedVersion: Number(enrollment.version ?? 0),
            reason: values.reason.trim(),
            enrolledOn: values.enrolledOn?.trim() || undefined,
            consultantId: values.consultantId || undefined,
            campusId: values.campusId || undefined,
            remark: values.remark?.trim() || undefined,
            courseHours: changedCourses.length ? changedCourses : undefined,
          },
        }),
        "报名更正失败，请核对原因、报名版本与是否已有资金或课次事实。",
      );
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`更正报名 ${enrollment.enrollmentNo ?? ""}`}
      open
      onCancel={onCancel}
      onOk={() => form.submit()}
      okText="提交更正"
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
      width={620}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Alert
        type="info"
        title="已有资金或课次事实时，只能更正顾问、校区与备注；金额与优惠不在本流程修改。"
      />
      <Form
        form={form}
        layout="vertical"
        disabled={busy}
        onFinish={submit}
        initialValues={{
          consultantId: enrollment.consultantId,
          campusId: enrollment.campusId,
        }}
      >
        <Form.Item
          label="更正原因"
          name="reason"
          rules={[{ required: true, message: "请填写更正原因" }]}
        >
          <Input maxLength={200} />
        </Form.Item>
        <Form.Item
          label="报名日期（留空不改）"
          name="enrolledOn"
          rules={[
            { pattern: /^\d{4}-\d{2}-\d{2}$/, message: "请按 YYYY-MM-DD 填写" },
          ]}
        >
          <Input placeholder="YYYY-MM-DD" />
        </Form.Item>
        <Form.Item label="课程顾问" name="consultantId">
          <Select
            allowClear
            showSearch
            optionFilterProp="label"
            options={(consultants.data ?? []).map((item) => ({
              value: item.id!,
              label: item.name ?? item.id!,
            }))}
          />
        </Form.Item>
        <Form.Item label="校区" name="campusId">
          <Select
            allowClear
            options={(campuses.data ?? []).map((item) => ({
              value: item.id!,
              label: item.name ?? item.id!,
            }))}
          />
        </Form.Item>
        <Form.Item label="报名备注" name="remark">
          <Input maxLength={500} />
        </Form.Item>
        {courses.length ? (
          <Form.Item label="课程课时（只提交改动过的课程）">
            {courses.map((course) => (
              <div
                key={course.curriculumId}
                style={{ display: "flex", gap: 8, alignItems: "center" }}
              >
                <span style={{ flex: 1 }}>
                  {course.curriculumName ?? course.curriculumId}
                </span>
                <Input
                  aria-label={`${course.curriculumName ?? "课程"}课时`}
                  style={{ width: 120 }}
                  value={hours[course.curriculumId!] ?? ""}
                  onChange={(event) =>
                    setHours({
                      ...hours,
                      [course.curriculumId!]: event.target.value,
                    })
                  }
                />
              </div>
            ))}
          </Form.Item>
        ) : null}
      </Form>
    </Modal>
  );
}

type WithdrawalValues = {
  classId: string;
  reason: string;
  effectiveOn?: string;
  approvalId?: string;
};

function useWithdrawals(enrollmentId?: string) {
  return useQuery({
    queryKey: ["enrollment-withdrawals", enrollmentId],
    enabled: !!enrollmentId,
    queryFn: async ({ signal }): Promise<WithdrawalView[]> => {
      const { data, response } = await api.GET(
        "/api/enrollment/enrollments/{id}/class-withdrawals",
        { params: { path: { id: enrollmentId! } }, signal },
      );
      return response.ok && data ? data : [];
    },
  });
}

function useDeferrals(enrollmentId?: string) {
  return useQuery({
    queryKey: ["enrollment-deferrals", enrollmentId],
    enabled: !!enrollmentId,
    queryFn: async ({ signal }): Promise<DeferralView[]> => {
      const { data, response } = await api.GET(
        "/api/enrollment/enrollments/{id}/deferrals",
        { params: { path: { id: enrollmentId! } }, signal },
      );
      return response.ok && data ? data : [];
    },
  });
}

const CLASS_WITHDRAWAL_COLUMNS = [
  {
    title: "班级",
    dataIndex: "className",
    render: (value: string | undefined) => value ?? "—",
  },
  { title: "生效日", dataIndex: "effectiveOn" },
  {
    title: "剩余课时",
    dataIndex: "remainingHours",
    align: "right" as const,
    className: "ts-numeric",
  },
  {
    title: "建议退费",
    dataIndex: "suggestedRefund",
    align: "right" as const,
    className: "ts-numeric",
  },
  {
    title: "状态",
    dataIndex: "status",
    render: (value: string) => (
      <StatusTag
        tone={
          value === "EXECUTED"
            ? "ok"
            : value === "APPROVED"
              ? "info"
              : "neutral"
        }
      >
        {WITHDRAWAL_LABEL[value] ?? value}
      </StatusTag>
    ),
  },
];

/** 退班：按班结束成员关系，执行前给出剩余课时与建议退费；退款仍走既有退费申请链。 */
export function EnrollmentWithdrawalDialog({
  schoolId,
  enrollment,
  onCancel,
  onSaved,
  onUnauthorized,
}: {
  schoolId: string;
  enrollment: EnrollmentView;
  onCancel: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<WithdrawalValues>();
  const [busy, setBusy] = useState(false);
  const [executing, setExecuting] = useState<string>();
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const pending = useRef<{ key: string; id: string } | null>(null);
  const pendingExecute = useRef<{ key: string; id: string } | null>(null);
  const classes = useClasses(schoolId);
  const withdrawals = useWithdrawals(enrollment.id);
  const rows = withdrawals.data ?? [];

  async function submit(values: WithdrawalValues) {
    if (!enrollment.id || busy) return;
    setBusy(true);
    setError("");
    setNotice("");
    const key = JSON.stringify(values);
    let requestId = pending.current?.key === key ? pending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      pending.current = { key, id: requestId };
    }
    try {
      const token = await csrf();
      const view = checked(
        await api.POST("/api/enrollment/enrollments/{id}/class-withdrawals", {
          params: { path: { id: enrollment.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            classId: values.classId,
            reason: values.reason.trim(),
            effectiveOn: values.effectiveOn?.trim() || undefined,
            approvalId: values.approvalId?.trim() || undefined,
          },
        }),
        "退班申请失败，请核对班级成员关系、审批与退班权限。",
      );
      setNotice(
        `已登记退班申请：剩余课时 ${view.remainingHours ?? "—"}，建议退费 ${view.suggestedRefund ?? "—"} 元（不自动退款）。`,
      );
      form.resetFields(["classId", "reason", "approvalId"]);
      await withdrawals.refetch();
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function execute(row: WithdrawalView) {
    if (!row.id || executing) return;
    setExecuting(row.id);
    setError("");
    setNotice("");
    const key = row.id;
    let requestId =
      pendingExecute.current?.key === key ? pendingExecute.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      pendingExecute.current = { key, id: requestId };
    }
    try {
      const token = await csrf();
      const view = checked(
        await api.POST("/api/enrollment/class-withdrawals/{id}/execute", {
          params: { path: { id: row.id } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId },
        }),
        "执行退班失败，请核对审批状态与班级成员关系。",
      );
      setNotice(
        `已退班：${view.className ?? "所选班级"}，生效日 ${view.effectiveOn ?? "—"}。`,
      );
      await withdrawals.refetch();
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setExecuting(undefined);
    }
  }

  return (
    <Modal
      title={`退班 ${enrollment.enrollmentNo ?? ""}`}
      open
      onCancel={onCancel}
      onOk={() => form.submit()}
      okText="提交退班申请"
      confirmLoading={busy}
      okButtonProps={{ disabled: !!executing }}
      closable={!busy && !executing}
      keyboard={!busy && !executing}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy || !!executing }}
      width={760}
    >
      {error ? <Alert type="error" title={error} /> : null}
      {notice ? <Alert type="success" title={notice} /> : null}
      <Form
        form={form}
        layout="vertical"
        disabled={busy}
        onFinish={submit}
        initialValues={{ effectiveOn: businessToday() }}
      >
        <Form.Item
          label="退出的班级"
          name="classId"
          rules={[{ required: true, message: "请选择或填写班级" }]}
        >
          {(classes.data ?? []).length ? (
            <Select
              showSearch
              optionFilterProp="label"
              options={(classes.data ?? []).map((item) => ({
                value: item.id!,
                label: `${item.name ?? item.id}${item.status ? `（${item.status}）` : ""}`,
              }))}
            />
          ) : (
            <Input placeholder="需要教务读取权限列出班级；也可直接填写班级编号" />
          )}
        </Form.Item>
        <Form.Item
          label="退班原因"
          name="reason"
          rules={[{ required: true, message: "请填写退班原因" }]}
        >
          <Input maxLength={200} />
        </Form.Item>
        <Form.Item label="生效日期" name="effectiveOn">
          <Input placeholder="YYYY-MM-DD（默认今天）" />
        </Form.Item>
        <Form.Item
          label="审批单编号（有已收资金时必须先审批）"
          name="approvalId"
        >
          <Input />
        </Form.Item>
      </Form>
      <QueryContent
        embedded
        loading={withdrawals.isPending}
        error={withdrawals.error}
        onRetry={() => void withdrawals.refetch()}
      >
        {" "}
        <Table
          scroll={{ x: 640 }}
          rowKey={(row) => row.id ?? ""}
          size="small"
          dataSource={rows}
          pagination={false}
          locale={{ emptyText: "该报名还没有退班记录" }}
          columns={[
            ...CLASS_WITHDRAWAL_COLUMNS,
            {
              title: "操作",
              key: "actions",
              render: (_: unknown, row: WithdrawalView) =>
                row.status === "PENDING" || row.status === "APPROVED" ? (
                  <Button
                    size="small"
                    loading={executing === row.id}
                    disabled={!!executing}
                    onClick={() => void execute(row)}
                  >
                    执行退班
                  </Button>
                ) : null,
            },
          ]}
        />
      </QueryContent>
    </Modal>
  );
}

type DeferralValues = { requestedUntil: string; reason: string };

const DEFERRAL_COLUMNS = [
  { title: "当前有效期", dataIndex: "currentValidUntil" },
  { title: "申请延期至", dataIndex: "requestedValidUntil" },
  { title: "原因", dataIndex: "reason", ellipsis: true },
  {
    title: "状态",
    dataIndex: "status",
    render: (value: string) => (
      <StatusTag tone={value === "APPLIED" ? "ok" : "neutral"}>
        {DEFERRAL_LABEL[value] ?? value}
      </StatusTag>
    ),
  },
];

function ApplyDeferralModal({
  deferral,
  onCancel,
  onApplied,
  onUnauthorized,
}: {
  deferral: DeferralView;
  onCancel: () => void;
  onApplied: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<{ approvalId: string }>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef<{ key: string; id: string } | null>(null);

  async function submit(values: { approvalId: string }) {
    if (!deferral.id || busy) return;
    setBusy(true);
    setError("");
    const key = values.approvalId.trim();
    let requestId = pending.current?.key === key ? pending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      pending.current = { key, id: requestId };
    }
    try {
      const token = await csrf();
      const view = checked(
        await api.POST("/api/enrollment/deferrals/{id}/apply", {
          params: { path: { id: deferral.id } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId, approvalId: values.approvalId.trim() },
        }),
        "应用延期失败，请核对审批单、有效期与报名当前状态。",
      );
      form.resetFields();
      onApplied();
      onCancel();
      return view;
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
      return undefined;
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="应用延期"
      open
      onCancel={onCancel}
      onOk={() => form.submit()}
      okText="应用延期"
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Alert
        type="info"
        title={`申请延期至 ${deferral.requestedValidUntil ?? "—"}，需填写已通过审批的 ENROLLMENT_DEFER 审批单编号。`}
      />
      <Form form={form} layout="vertical" disabled={busy} onFinish={submit}>
        <Form.Item
          label="延期审批单编号"
          name="approvalId"
          rules={[{ required: true, message: "请填写延期审批单编号" }]}
        >
          <Input />
        </Form.Item>
      </Form>
    </Modal>
  );
}

/** 延期：从当前有效期顺延，应用时消耗已审批的延期申请。 */
export function EnrollmentDeferralDialog({
  enrollment,
  onCancel,
  onSaved,
  onUnauthorized,
}: {
  enrollment: EnrollmentView;
  onCancel: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<DeferralValues>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [applying, setApplying] = useState<DeferralView>();
  const pending = useRef<{ key: string; id: string } | null>(null);
  const deferrals = useDeferrals(enrollment.id);
  const rows = deferrals.data ?? [];

  async function submit(values: DeferralValues) {
    if (!enrollment.id || busy) return;
    setBusy(true);
    setError("");
    setNotice("");
    const key = JSON.stringify(values);
    let requestId = pending.current?.key === key ? pending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      pending.current = { key, id: requestId };
    }
    try {
      const token = await csrf();
      const view = checked(
        await api.POST("/api/enrollment/enrollments/{id}/deferrals", {
          params: { path: { id: enrollment.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            requestedUntil: values.requestedUntil.trim(),
            reason: values.reason.trim(),
          },
        }),
        "延期申请失败，请核对有效期、延期次数与报名状态。",
      );
      setNotice(
        `已登记延期申请：${view.currentValidUntil ?? "—"} → ${view.requestedValidUntil ?? "—"}；审批通过后再应用延期。`,
      );
      form.resetFields(["requestedUntil", "reason"]);
      await deferrals.refetch();
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`延期 ${enrollment.enrollmentNo ?? ""}`}
      open
      onCancel={onCancel}
      onOk={() => form.submit()}
      okText="提交延期申请"
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
      width={720}
    >
      {error ? <Alert type="error" title={error} /> : null}
      {notice ? <Alert type="success" title={notice} /> : null}
      <Form form={form} layout="vertical" disabled={busy} onFinish={submit}>
        <Form.Item
          label="延期至（须晚于当前有效期）"
          name="requestedUntil"
          rules={[
            { required: true, message: "请填写延期到期日" },
            { pattern: /^\d{4}-\d{2}-\d{2}$/, message: "请按 YYYY-MM-DD 填写" },
          ]}
        >
          <Input placeholder="YYYY-MM-DD" />
        </Form.Item>
        <Form.Item
          label="延期原因"
          name="reason"
          rules={[{ required: true, message: "请填写延期原因" }]}
        >
          <Input maxLength={200} />
        </Form.Item>
      </Form>
      <QueryContent
        embedded
        loading={deferrals.isPending}
        error={deferrals.error}
        onRetry={() => void deferrals.refetch()}
      >
        {" "}
        <Table
          scroll={{ x: 640 }}
          rowKey={(row) => row.id ?? ""}
          size="small"
          dataSource={rows}
          pagination={false}
          locale={{ emptyText: "该报名还没有延期记录" }}
          columns={[
            ...DEFERRAL_COLUMNS,
            {
              title: "操作",
              key: "actions",
              render: (_: unknown, row: DeferralView) =>
                row.status === "PENDING" ? (
                  <Button size="small" onClick={() => setApplying(row)}>
                    应用延期
                  </Button>
                ) : null,
            },
          ]}
        />
      </QueryContent>
      {applying ? (
        <ApplyDeferralModal
          deferral={applying}
          onCancel={() => setApplying(undefined)}
          onApplied={() => {
            void deferrals.refetch();
            onSaved();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Modal>
  );
}

type QuoteValues = {
  studentId: string;
  curriculumId: string;
  hours: string;
  unitPrice: string;
  reason: string;
};

function quoteAmount(hours: string | undefined, unitPrice: string | undefined) {
  const h = Number(hours);
  const p = Number(unitPrice);
  if (!Number.isFinite(h) || !Number.isFinite(p) || h <= 0 || p <= 0)
    return null;
  return (Math.round(h * p * 100) / 100).toFixed(2);
}

/** 自选课报价：一次性报价单，确认后可直接按报价报名（不走价格版本）。 */
export function CustomQuoteDialog({
  schoolId,
  onCancel,
  onCreated,
  onUnauthorized,
}: {
  schoolId: string;
  onCancel: () => void;
  onCreated: (quote: CustomQuoteView) => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<QuoteValues>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [keyword, setKeyword] = useState("");
  const pending = useRef<{ key: string; id: string } | null>(null);
  const hours = Form.useWatch("hours", form);
  const unitPrice = Form.useWatch("unitPrice", form);
  const amount = quoteAmount(hours, unitPrice);
  const students = useQuery({
    queryKey: ["quote-students", schoolId, keyword],
    enabled: keyword.trim().length >= 2,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/archive/students", {
        params: {
          query: { schoolId, search: keyword.trim(), page: 0, size: 20 },
        },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法检索本校学员");
      return (data.items ?? []).filter((item) => item.schoolId === schoolId);
    },
  });
  const catalog = useQuery({
    queryKey: ["quote-curricula", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/product/catalog", {
        params: { query: { schoolId } },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取课程目录");
      return data.curricula ?? [];
    },
  });

  async function submit(values: QuoteValues) {
    if (busy) return;
    setBusy(true);
    setError("");
    const key = JSON.stringify(values);
    let requestId = pending.current?.key === key ? pending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      pending.current = { key, id: requestId };
    }
    try {
      const token = await csrf();
      const view = checked(
        await api.POST("/api/enrollment/custom-quotes", {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            schoolId,
            studentId: values.studentId,
            curriculumId: values.curriculumId,
            hours: values.hours.trim(),
            unitPrice: values.unitPrice.trim(),
            reason: values.reason.trim(),
          },
        }),
        "创建自选课报价失败，请核对学员校区、课程状态与金额上限。",
      );
      onCreated(view);
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="自选课报价"
      open
      onCancel={onCancel}
      onOk={() => form.submit()}
      okText="创建报价"
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
      width={640}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Alert
        type="info"
        title="一次性报价：金额 = 课时 × 单价，确认报价后按该金额直接报名，不占用价格版本。"
      />
      <Form form={form} layout="vertical" disabled={busy} onFinish={submit}>
        {students.error && (
          <Alert
            type="error"
            title={students.error.message}
            action={
              <Button onClick={() => void students.refetch()}>重试</Button>
            }
          />
        )}
        {catalog.error && (
          <Alert
            type="error"
            title={catalog.error.message}
            action={
              <Button onClick={() => void catalog.refetch()}>重试</Button>
            }
          />
        )}
        <Form.Item label="检索学员（姓名或学号，至少 2 个字）">
          <Input.Search
            allowClear
            loading={students.isFetching}
            placeholder="输入姓名或学号后回车"
            onChange={() => {
              setKeyword("");
              form.setFieldValue("studentId", undefined);
            }}
            onSearch={(value) => setKeyword(value.trim())}
          />
        </Form.Item>
        <Form.Item
          label="学员"
          name="studentId"
          rules={[{ required: true, message: "请选择学员" }]}
        >
          <Select
            showSearch
            optionFilterProp="label"
            notFoundContent={
              students.error
                ? "检索失败"
                : students.isFetching
                  ? "正在检索…"
                  : keyword.trim().length >= 2
                    ? "没有匹配的在校学员"
                    : "请先检索学员"
            }
            options={(students.isSuccess ? students.data : []).map((item) => ({
              value: item.id!,
              label: `${item.name ?? item.id}（${item.studentNo ?? "—"}）`,
            }))}
          />
        </Form.Item>
        <Form.Item
          label="课程"
          name="curriculumId"
          rules={[{ required: true, message: "请选择课程" }]}
        >
          <Select
            showSearch
            optionFilterProp="label"
            options={(catalog.data ?? [])
              .filter((item) => item.active !== false)
              .map((item) => ({
                value: item.id!,
                label: item.name ?? item.id!,
              }))}
          />
        </Form.Item>
        <Form.Item
          label="课时"
          name="hours"
          rules={[
            { required: true, message: "请填写课时" },
            { pattern: /^\d{1,4}$/, message: "课时须为 1–2000 的整数" },
          ]}
        >
          <Input inputMode="numeric" />
        </Form.Item>
        <Form.Item
          label="课时单价（元）"
          name="unitPrice"
          rules={[
            { required: true, message: "请填写课时单价" },
            {
              pattern: /^\d+(\.\d{1,2})?$/,
              message: "单价须为最多两位小数的十进制数",
            },
          ]}
        >
          <Input inputMode="decimal" />
        </Form.Item>
        <Form.Item label="报价金额">
          <Input
            readOnly
            value={amount ? `${amount} 元` : "填写课时与单价后自动计算"}
          />
        </Form.Item>
        <Form.Item
          label="报价原因"
          name="reason"
          rules={[{ required: true, message: "请填写报价原因" }]}
        >
          <Input maxLength={200} />
        </Form.Item>
      </Form>
    </Modal>
  );
}
