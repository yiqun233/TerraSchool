import { toLocalInput } from "../../shared/businessTime";
import { priceLabel } from "../product/priceLabel";
import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { useSession } from "../../app/session";
import type { components } from "../../shared/generated/api";
import { RefundPanel } from "./RefundPanel";
import { PreassignmentPanel } from "../teaching/PreassignmentPanel";
import { EnrollmentAdmission } from "./EnrollmentAdmission";
import { FormalReceiptDialog } from "./FormalReceiptDialog";
import { businessError } from "../shared/commercial";
import type { EnrollmentView, Receipt, Allocation } from "./enrollmentShared";
import { DetailDrawer, QueryContent, AccessDenied } from "../../shared/ui/Page";
import { EnrollmentSnapshot } from "./EnrollmentSnapshot";
export { EnrollmentSnapshot } from "./EnrollmentSnapshot";
import { newRequestId } from "../../shared/ids";
import { PromotionApplyModal } from "./PromotionApplyModal";
import type { RedemptionView } from "./promotionShared";
import { BusinessAttachmentButton } from "../shared/BusinessAttachmentPanel";
import {
  AMOUNT_TYPES,
  PAYMENT_METHODS,
  useSchoolDictionaryLabels,
} from "../shared/schoolDictionaryLabels";

import { ReceiptCreator } from "./ReceiptForms";
export { ReceiptCreator, PrepaymentCreator } from "./ReceiptForms";
import { EnrollmentStudentPicker } from "./EnrollmentStudentPicker";
/** 审核：单独权限、单独动作，携带读取时的版本。 */
export function OneOnOneClassButton({
  enrollment,
  onDone,
  onError,
}: {
  enrollment: EnrollmentView;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);

  async function run() {
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/teaching/enrollments/{id}/one-on-one-class",
        {
          params: { path: { id: enrollment.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId: newRequestId() },
        },
      );
      if (!response.ok) {
        onError(
          response.status === 409
            ? "该报名不能自动建班：需已生效、有课程，且当前不在其他班级。"
            : "一对一建班失败，请稍后重试。",
        );
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Button size="small" onClick={() => void run()} loading={busy}>
      建一对一班
    </Button>
  );
}

export function ApproveButton({
  enrollment,
  onDone,
  onError,
}: {
  enrollment: EnrollmentView;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);

  async function approve() {
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/enrollment/enrollments/{id}/approve",
        {
          params: { path: { id: enrollment.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: enrollment.version },
        },
      );
      if (response.status === 409) {
        onError("报名已被他人处理，请刷新后再审核。");
        onDone();
        return;
      }
      if (!response.ok) {
        onError("审核失败，请核对报名审核权限。");
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Button size="small" disabled={busy} onClick={() => void approve()}>
      审核通过
    </Button>
  );
}

/** 课程明细合计校验：课时 0.001 与金额 0.005 的容差对应两位小数的显示精度。 */
export function validateCourseLines(
  lines: { curriculumId?: string; hours?: string; amount?: string }[],
  selected: { hours?: string; price?: string } | undefined,
): string | null {
  if (!selected || lines.length === 0) return null;
  const parse = (text: string | undefined) => {
    const value = (text ?? "").trim();
    return value === "" ? null : Number(value);
  };
  // 先逐行解析：留空或非法值不能当 0 参与合计，否则 "NaN" 会一路流进提交体。
  const numbers = lines.map((line) => ({
    hours: parse(line.hours),
    amount: parse(line.amount),
  }));
  if (
    numbers.some(
      (item) =>
        item.hours === null ||
        item.amount === null ||
        !Number.isFinite(item.hours) ||
        !Number.isFinite(item.amount) ||
        item.hours < 0 ||
        item.amount < 0,
    )
  )
    return "每行明细都要填写课时与费用";
  const hours = numbers.reduce((total, item) => total + item.hours!, 0);
  const amount = numbers.reduce((total, item) => total + item.amount!, 0);
  if (Math.abs(hours - Number(selected.hours ?? 0)) > 0.001)
    return `课程课时合计 ${hours} 与价格版本 ${selected.hours} 不一致`;
  if (Math.abs(amount - Number(selected.price ?? 0)) > 0.005)
    return `课程费用合计 ${amount} 与价格版本 ${selected.price} 不一致`;
  if (lines.some((line) => !line.curriculumId)) return "每行明细都要选择课程";
  const ids = lines.map((line) => line.curriculumId);
  if (new Set(ids).size !== ids.length) return "同一课程不能重复出现";
  return null;
}

/** 一名学员的一次多产品报名；每个产品独立冻结价格快照，服务端原子提交。 */
export function EnrollmentBatchCreator({
  schoolId,
  onCancel,
  onCreated,
  onUnauthorized,
}: {
  schoolId: string;
  onCancel: () => void;
  onCreated: () => void;
  onUnauthorized: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState("");

  const [studentId, setStudentId] = useState<string>();
  const [studentCampus, setStudentCampus] = useState<string>();
  const [saleDate, setSaleDate] = useState(() =>
    toLocalInput(new Date().toISOString()).slice(0, 10),
  );
  const [priceVersionIds, setPriceVersionIds] = useState<string[]>([]);
  const [form] = Form.useForm();
  const requestRef = useRef<{
    fingerprint: string;
    body: components["schemas"]["CreateEnrollmentBatch"];
  } | null>(null);

  const sellable = useQuery({
    queryKey: ["sellable", schoolId, studentCampus ?? "", saleDate],
    enabled: /^\d{4}-\d{2}-\d{2}$/.test(saleDate),
    queryFn: async ({ signal }) => {
      const on = saleDate;
      const { data, response } = await api.GET("/api/product/sellable", {
        params: { query: { schoolId, on, campusId: studentCampus } },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取可售价格");
      return data;
    },
  });

  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    if (!studentId || priceVersionIds.length < 2) {
      setError("请选择学员和至少两个不同产品。");
      return;
    }
    const fingerprint = JSON.stringify({
      studentId,
      priceVersionIds,
      enrolledOn: values.enrolledOn,
    });
    if (requestRef.current?.fingerprint !== fingerprint) {
      requestRef.current = {
        fingerprint,
        body: {
          items: priceVersionIds.map((priceVersionId) => ({
            requestId: newRequestId(),
            studentId,
            priceVersionId,
            enrolledOn: values.enrolledOn,
          })),
        },
      };
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/enrollment/enrollments/batch", {
        headers: { [token.headerName!]: token.token! },
        body: requestRef.current!.body,
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        if (response.status >= 500) {
          setUncertain(true);
          setError("服务器结果未确认；请保持表单不变并使用相同请求重试。");
        } else {
          requestRef.current = null;
          setUncertain(false);
          setError(
            response.status === 409
              ? "批量报名条件已变化，请检查价格和报名状态。"
              : "多产品报名失败，请核对权限与价格有效期。",
          );
        }
        return;
      }
      requestRef.current = null;
      onCreated();
    } catch {
      setUncertain(true);
      setError("网络中断，结果未确认；请使用相同内容重试以安全核对。");
    } finally {
      setBusy(false);
    }
  }

  function resetRequest() {
    if (!uncertain) requestRef.current = null;
  }

  return (
    <Modal
      title="多产品报名"
      open
      onCancel={uncertain ? undefined : onCancel}
      closable={!busy && !uncertain}
      keyboard={!busy && !uncertain}
      mask={{ closable: !busy && !uncertain }}
      footer={null}
    >
      {error ? (
        <Alert title={error} type={uncertain ? "warning" : "error"} showIcon />
      ) : null}
      {sellable.error && (
        <Alert
          type="error"
          title="无法读取可售价格"
          action={<Button onClick={() => void sellable.refetch()}>重试</Button>}
        />
      )}
      <EnrollmentStudentPicker
        schoolId={schoolId}
        value={studentId}
        onChange={(value, campus) => {
          if (studentCampus !== campus) {
            setPriceVersionIds([]);
            form.resetFields(["priceVersionIds"]);
          }
          setStudentCampus(campus);
          setStudentId(value);
          resetRequest();
        }}
        disabled={busy || uncertain}
      />
      <Form
        form={form}
        layout="vertical"
        style={{ marginTop: 12 }}
        initialValues={{ enrolledOn: saleDate }}
        onValuesChange={resetRequest}
      >
        <Form.Item
          label="报名日期"
          name="enrolledOn"
          rules={[{ required: true, message: "请输入报名日期" }]}
        >
          <Input
            placeholder="YYYY-MM-DD"
            disabled={busy || uncertain}
            onChange={(e) => {
              if (e.target.value !== saleDate) {
                setSaleDate(e.target.value);
                setPriceVersionIds([]);
                form.resetFields(["priceVersionIds"]);
              }
            }}
          />
        </Form.Item>
        <Form.Item
          label="可售产品（至少两个）"
          name="priceVersionIds"
          rules={[
            { required: true, message: "请选择至少两个产品" },
            {
              validator: async (_, value: string[]) => {
                if (!value || value.length >= 2) return;
                throw new Error("请选择至少两个产品");
              },
            },
          ]}
        >
          <Select
            mode="multiple"
            showSearch
            optionFilterProp="label"
            value={priceVersionIds}
            onChange={(values) => {
              setPriceVersionIds(values);
              resetRequest();
            }}
            options={(sellable.data ?? []).map((item) => ({
              value: item.priceVersionId,
              label: `${item.productName}：${priceLabel(item)}`,
            }))}
            placeholder="选择不同产品的已发布价格"
            disabled={busy || uncertain}
          />
        </Form.Item>
      </Form>
      <Typography.Text type="secondary">
        系统会为每个产品分别冻结价格与课时；任一产品校验失败时，本批报名整体回滚。
        {uncertain ? "请勿更改表单，使用同一请求重试。" : ""}
      </Typography.Text>
      <div style={{ marginTop: 12 }}>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          提交多产品报名
        </Button>
        <Button
          style={{ marginLeft: 8 }}
          onClick={onCancel}
          disabled={busy || uncertain}
        >
          取消
        </Button>
      </div>
    </Modal>
  );
}

/** 登记报名：学员来自档案检索，商品来自可售快照。 */
export function EnrollmentCreator({
  schoolId,
  onCancel,
  onCreated,
}: {
  schoolId: string;
  onCancel: () => void;
  onCreated: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const [studentId, setStudentId] = useState<string>();
  const [studentCampus, setStudentCampus] = useState<string>();
  const [saleDate, setSaleDate] = useState(() =>
    toLocalInput(new Date().toISOString()).slice(0, 10),
  );
  const [priceVersionId, setPriceVersionId] = useState<string>();
  const [campusId, setCampusId] = useState<string>();
  const [consultantId, setConsultantId] = useState<string>();
  const [lines, setLines] = useState<
    { curriculumId?: string; hours?: string; amount?: string }[]
  >([]);
  const [form] = Form.useForm();

  const sellable = useQuery({
    queryKey: ["sellable", schoolId, campusId ?? studentCampus ?? "", saleDate],
    enabled: /^\d{4}-\d{2}-\d{2}$/.test(saleDate),
    queryFn: async ({ signal }) => {
      const on = saleDate;
      const { data, response } = await api.GET("/api/product/sellable", {
        params: {
          query: { schoolId, on, campusId: campusId ?? studentCampus },
        },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取可售价格");
      return data;
    },
  });

  const catalog = useQuery({
    queryKey: ["enrollment-curricula", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/product/catalog", {
        params: { query: { schoolId } },
        signal,
      });
      if (!response.ok || !data) return [];
      return data.curricula ?? [];
    },
  });

  const campuses = useQuery({
    queryKey: ["enrollment-campuses", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/enrollment/schools/{schoolId}/campuses",
        { params: { path: { schoolId } }, signal },
      );
      if (!response.ok || !data) return [];
      return data;
    },
  });

  const consultants = useQuery({
    queryKey: ["enrollment-consultants", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/enrollment/schools/{schoolId}/consultants",
        { params: { path: { schoolId } }, signal },
      );
      if (!response.ok || !data) return [];
      return data;
    },
  });

  const selected = (sellable.data ?? []).find(
    (item) => item.priceVersionId === priceVersionId,
  );

  const frozenCourses = selected?.courses ?? [];

  /** 报名使用报价发布时的明细，避免读取已经改动的产品组合。 */
  function pickPrice(value: string) {
    setPriceVersionId(value);
    const item = (sellable.data ?? []).find(
      (entry) => entry.priceVersionId === value,
    );
    if (!item) {
      setLines([]);
      return;
    }
    if (item.courses?.length || Number(item.hours) === 0) {
      setLines(item.courses ?? []);
      return;
    }
    setLines([
      {
        curriculumId: item.curriculumId,
        hours: item.hours,
        amount: item.price,
      },
    ]);
  }

  const registration = useRef<{ signature: string; id: string } | null>(null);

  async function save() {
    if (busy) return;
    const values = await form.validateFields().catch(() => null);
    if (!values) return;
    if (!studentId) {
      setError("请先选择学员");
      return;
    }
    if (!sellable.isSuccess || !selected) {
      setError("请重新核对本校区的可售产品和价格。");
      return;
    }
    const problem = validateCourseLines(
      frozenCourses.length ? frozenCourses : lines,
      selected,
    );
    if (problem) {
      setError(problem);
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const split = frozenCourses.length === 0 && lines.length > 1;
      const body = {
        studentId,
        priceVersionId: values.priceVersionId,
        enrolledOn: values.enrolledOn,
        campusId: campusId ?? undefined,
        consultantId: consultantId ?? undefined,
        courses: split
          ? lines.map((line) => ({
              curriculumId: line.curriculumId!,
              // 直接透传十进制文本：再走一遍 Number/toFixed 会二次舍入（1.005 → "1.00"）。
              hours: line.hours!.trim(),
              amount: line.amount!.trim(),
            }))
          : undefined,
      };
      const signature = JSON.stringify(body);
      if (registration.current?.signature !== signature)
        registration.current = { signature, id: newRequestId() };
      const { response, error: problem } = await api.POST(
        "/api/enrollment/enrollments",
        {
          headers: { [token.headerName!]: token.token! },
          body: { ...body, requestId: registration.current.id },
        },
      );
      if (!response.ok) {
        setError(
          businessError(
            problem,
            response.status >= 500
              ? "报名结果尚未确认，请先核对报名记录，重试时保持内容不变。"
              : response.status === 409
                ? "该价格版本当前不可售，或请求重复。"
                : "报名登记失败，请核对权限与价格有效期。",
          ),
        );
        return;
      }
      onCreated();
    } catch {
      setError("报名结果尚未确认，请先核对报名记录，重试时保持内容不变。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="登记报名"
      open
      onCancel={onCancel}
      mask={{ closable: false }}
      keyboard={!busy}
      closable={!busy}
      footer={null}
    >
      {error ? <Alert title={error} type="error" /> : null}
      {sellable.error && (
        <Alert
          type="error"
          title="无法读取可售价格"
          action={<Button onClick={() => void sellable.refetch()}>重试</Button>}
        />
      )}
      <EnrollmentStudentPicker
        schoolId={schoolId}
        value={studentId}
        onChange={(value, campus) => {
          if (!campusId && campus !== studentCampus) {
            setPriceVersionId(undefined);
            form.resetFields(["priceVersionId"]);
            setLines([]);
          }
          setStudentId(value);
          setStudentCampus(campus);
        }}
        disabled={busy}
      />
      <Form
        form={form}
        scrollToFirstError
        disabled={busy}
        layout="vertical"
        style={{ marginTop: 12 }}
      >
        <Form.Item
          label="可售产品"
          name="priceVersionId"
          rules={[{ required: true, message: "请选择产品价格" }]}
        >
          <Select
            value={priceVersionId}
            onChange={pickPrice}
            options={(sellable.data ?? []).map((item) => ({
              value: item.priceVersionId,
              label: `${item.productName}：${priceLabel(item)}`,
            }))}
            disabled={busy}
            loading={sellable.isFetching}
            placeholder="选择产品及价格"
            notFoundContent={
              sellable.isFetching
                ? "正在读取价格…"
                : sellable.error
                  ? "价格加载失败"
                  : "该学校当前没有可售价格"
            }
          />
        </Form.Item>
        {frozenCourses.length ? (
          <Card
            size="small"
            title="价格版本课程明细"
            style={{ marginBottom: 12 }}
          >
            {frozenCourses.map((course) => (
              <div key={course.curriculumId}>
                {course.curriculumName} · {course.hours} 课时 · {course.amount}{" "}
                元
              </div>
            ))}
          </Card>
        ) : selected && Number(selected.hours) > 0 ? (
          <Card size="small" title="课程明细" style={{ marginBottom: 12 }}>
            {lines.map((line, index) => (
              <Space
                key={index}
                align="baseline"
                wrap
                style={{ marginBottom: 8 }}
              >
                <Select
                  aria-label={`第 ${index + 1} 行课程`}
                  style={{ width: 180 }}
                  value={line.curriculumId}
                  options={(catalog.data ?? []).map((item) => ({
                    value: item.id,
                    label: item.name,
                  }))}
                  onChange={(value) =>
                    setLines((current) =>
                      current.map((entry, position) =>
                        position === index
                          ? { ...entry, curriculumId: value }
                          : entry,
                      ),
                    )
                  }
                  disabled={busy}
                />
                <InputNumber
                  aria-label={`第 ${index + 1} 行课时`}
                  min={0.01}
                  precision={2}
                  value={line.hours ? Number(line.hours) : undefined}
                  onChange={(value) =>
                    setLines((current) =>
                      current.map((entry, position) =>
                        position === index
                          ? { ...entry, hours: String(value ?? "") }
                          : entry,
                      ),
                    )
                  }
                  disabled={busy}
                />
                <InputNumber
                  aria-label={`第 ${index + 1} 行费用`}
                  min={0}
                  precision={2}
                  value={line.amount ? Number(line.amount) : undefined}
                  onChange={(value) =>
                    setLines((current) =>
                      current.map((entry, position) =>
                        position === index
                          ? { ...entry, amount: String(value ?? "") }
                          : entry,
                      ),
                    )
                  }
                  disabled={busy}
                />
                <Button
                  size="small"
                  danger
                  disabled={busy || lines.length === 1}
                  onClick={() =>
                    setLines((current) => current.filter((_, i) => i !== index))
                  }
                >
                  删除
                </Button>
              </Space>
            ))}
            <Space wrap>
              <Button
                size="small"
                disabled={busy}
                onClick={() => setLines((current) => [...current, {}])}
              >
                添加课程
              </Button>
              <Typography.Text type="secondary">
                合计需等于 {selected.hours} 课时 / {selected.price} 元
              </Typography.Text>
            </Space>
          </Card>
        ) : null}
        <Form.Item
          label="报名校区"
          extra="留空时沿用学员档案校区。切换校区后请重新选择产品价格。"
        >
          <Select
            allowClear
            value={campusId}
            onChange={(value) => {
              setCampusId(value);
              setPriceVersionId(undefined);
              form.resetFields(["priceVersionId"]);
              setLines([]);
            }}
            placeholder="沿用学员档案校区"
            options={(campuses.data ?? []).map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item label="课程顾问" extra="用于销售业绩归集；留空表示未指定。">
          <Select
            allowClear
            showSearch
            optionFilterProp="label"
            value={consultantId}
            onChange={(value) => setConsultantId(value)}
            placeholder="未指定顾问"
            options={(consultants.data ?? []).map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item
          label="报名日期"
          name="enrolledOn"
          rules={[{ required: true, message: "请输入报名日期" }]}
          initialValue={saleDate}
        >
          <Input
            maxLength={10}
            disabled={busy}
            onChange={(e) => {
              if (e.target.value !== saleDate) {
                setSaleDate(e.target.value);
                setPriceVersionId(undefined);
                form.resetFields(["priceVersionId"]);
                setLines([]);
              }
            }}
          />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy || !sellable.isSuccess}
        >
          确认登记
        </Button>
      </Form>
    </Modal>
  );
}

/** 报名详情：商品快照、未收金额、收款与分配。 */
export function EnrollmentDetail({
  id,
  canDiscount,
  onClose,
  onUnauthorized,
}: {
  id: string;
  canDiscount: boolean;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [receipting, setReceipting] = useState(false);
  const [documentId, setDocumentId] = useState<string>();
  const [clearing, setClearing] = useState<Receipt>();
  const [discounting, setDiscounting] = useState(false);
  const [reducing, setReducing] = useState(false);
  const [applyingPromotion, setApplyingPromotion] = useState(false);
  const allowed = (action: string) =>
    !!permissions?.grantedActions?.includes(action);
  const canPromotion =
    permissions?.grantedActions?.includes("PROMOTION_MAINTAIN") ?? false;
  const detail = useQuery({
    queryKey: ["enrollment", id],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/enrollment/enrollments/{id}",
        {
          params: { path: { id } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new AccessDenied("当前账号无权查看报名详情");
      if (!response.ok || !data) throw new Error("无法读取报名详情");
      return data;
    },
  });
  const paymentMethods = useSchoolDictionaryLabels(
    detail.data?.schoolId ?? "",
    "PAYMENT_METHOD",
    PAYMENT_METHODS,
    false,
  );
  const amountTypes = useSchoolDictionaryLabels(
    detail.data?.schoolId ?? "",
    "AMOUNT_TYPE",
    AMOUNT_TYPES,
    false,
  );
  const readFunds = allowed("FUNDS_READ") && detail.isSuccess;
  const outstanding = useQuery({
    queryKey: ["outstanding", id],
    enabled: readFunds,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/outstanding", {
        params: { query: { enrollmentId: id } },
        signal,
      });
      if (response.status === 401) onUnauthorized();
      if (response.status === 403) throw new AccessDenied("无权查看未收金额");
      if (!response.ok || data == null) throw new Error("无法读取未收金额");
      return data;
    },
  });
  const allocations = useQuery({
    queryKey: ["allocations", id],
    enabled: readFunds,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/allocations", {
        params: { query: { enrollmentId: id } },
        signal,
      });
      if (response.status === 401) onUnauthorized();
      if (response.status === 403) throw new AccessDenied("无权查看分配记录");
      if (!response.ok || data == null) throw new Error("无法读取分配记录");
      return data;
    },
  });
  const readPromotions = allowed("PROMOTION_READ") && detail.isSuccess;
  const redemptions = useQuery({
    queryKey: ["promotion-redemptions", id],
    enabled: readPromotions,
    queryFn: async ({ signal }): Promise<RedemptionView[]> => {
      const { data, response } = await api.GET(
        "/api/enrollment/enrollments/{id}/promotions",
        {
          params: { path: { id } },
          signal,
        },
      );
      if (response.status === 401) onUnauthorized();
      if (response.status === 403) throw new AccessDenied("无权查看优惠记录");
      if (!response.ok || data == null) throw new Error("无法读取优惠记录");
      return data.items ?? [];
    },
  });
  const studentId = detail.data?.studentId;
  const receipts = useQuery({
    queryKey: ["receipts", studentId],
    enabled: readFunds && !!studentId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/receipts", {
        params: { query: { studentId: studentId! } },
        signal,
      });
      if (response.status === 401) onUnauthorized();
      if (response.status === 403) throw new AccessDenied("无权查看收款记录");
      if (!response.ok || data == null) throw new Error("无法读取收款记录");
      return data;
    },
  });
  const balance = useQuery({
    queryKey: ["balance", studentId],
    enabled: readFunds && !!studentId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/balance", {
        params: { query: { studentId: studentId! } },
        signal,
      });
      if (response.status === 401) onUnauthorized();
      if (response.status === 403) throw new AccessDenied("无权查看账户余额");
      if (!response.ok || data == null) throw new Error("无法读取账户余额");
      return data;
    },
  });

  const available = (receipts.isSuccess ? receipts.data : []).filter(
    (item) => item.status === "CONFIRMED" && Number(item.availableAmount) > 0,
  );
  const redemptionTotal = (redemptions.data ?? [])
    .reduce((sum, item) => sum + Number(item.discountAmount ?? 0), 0)
    .toFixed(2);

  return (
    <DetailDrawer
      title="报名详情"
      query={detail}
      loadingText="正在读取报名详情…"
      onClose={onClose}
    >
      {error ? <Alert title={error} type="error" /> : null}
      {notice ? <Alert title={notice} type="success" showIcon /> : null}

      {detail.data ? (
        <>
          <EnrollmentSnapshot
            record={detail.data}
            unpaid={
              readFunds && outstanding.isSuccess ? outstanding.data : null
            }
          />
          {readFunds && (
            <QueryContent
              embedded
              loading={outstanding.isPending}
              error={outstanding.error}
              onRetry={() => void outstanding.refetch()}
            >
              {null}
            </QueryContent>
          )}
          {allowed("FUNDS_RECEIPT") && (
            <Space wrap style={{ marginBlock: 12 }}>
              <Button type="primary" onClick={() => setReceipting(true)}>
                确认收款
              </Button>
              {readFunds &&
                outstanding.isSuccess &&
                Number(outstanding.data) === 0 && (
                  <Typography.Text type="secondary">
                    本笔报名未收金额为零，请核对收款用途。
                  </Typography.Text>
                )}
            </Space>
          )}
          <EnrollmentAdmission
            allowed={allowed}
            showCards={
              allowed("ATTENDANCE_CARD_READ") && !!detail.data.courses?.length
            }
            id={id}
            onUnauthorized={onUnauthorized}
          />
          <Card
            size="small"
            title={
              readFunds
                ? `账户余额：${balance.isSuccess ? balance.data.total : "—"}（已分配 ${balance.isSuccess ? balance.data.allocated : "—"}）`
                : "收款与调整（无资金查看权限）"
            }
            style={{ marginTop: 16 }}
          >
            <Space wrap>
              {readFunds && (
                <QueryContent
                  embedded
                  loading={balance.isPending}
                  error={balance.error}
                  onRetry={() => void balance.refetch()}
                >
                  {null}
                </QueryContent>
              )}
              {canPromotion ? (
                <Button onClick={() => setApplyingPromotion(true)}>
                  使用活动或券
                </Button>
              ) : null}
              {canDiscount ? (
                <>
                  <Button onClick={() => setDiscounting(true)}>登记减免</Button>
                  <Button onClick={() => setReducing(true)}>批准减款</Button>
                </>
              ) : null}
              {allowed("FUNDS_ALLOCATE") &&
                readFunds &&
                receipts.isSuccess &&
                outstanding.isSuccess && (
                  <AllocateAction
                    active={detail.data.status === "ACTIVE"}
                    enrollmentId={id}
                    outstanding={outstanding.data ?? null}
                    receipts={available}
                    onDone={() => {
                      if (readFunds) void outstanding.refetch();
                      if (readFunds) void receipts.refetch();
                      if (readFunds) void balance.refetch();
                      if (readFunds) void allocations.refetch();
                    }}
                    onError={setError}
                  />
                )}
              {allowed("ENROLLMENT_UNAPPROVE") && (
                <UnapproveButton
                  enrollment={detail.data}
                  onDone={() => {
                    void detail.refetch();
                    if (readFunds) void outstanding.refetch();
                    if (readFunds) void receipts.refetch();
                    if (readFunds) void balance.refetch();
                    if (readFunds) void allocations.refetch();
                  }}
                  onError={setError}
                  onUnauthorized={onUnauthorized}
                />
              )}
            </Space>
            {readFunds && (
              <QueryContent
                embedded
                loading={receipts.isPending}
                error={receipts.error}
                onRetry={() => void receipts.refetch()}
              >
                <Table
                  scroll={{ x: 850 }}
                  rowKey="id"
                  size="small"
                  style={{ marginTop: 12 }}
                  dataSource={receipts.data ?? []}
                  pagination={false}
                  columns={[
                    { title: "收款", dataIndex: "amount" },
                    { title: "可用", dataIndex: "availableAmount" },
                    {
                      title: "方式",
                      dataIndex: "method",
                      render: (method: string, receipt) =>
                        receipt.methodLabel ?? paymentMethods.label(method),
                    },
                    {
                      title: "用途",
                      dataIndex: "purpose",
                      render: (value: string, receipt) =>
                        receipt.purposeLabel ?? amountTypes.label(value),
                    },
                    { title: "日期", dataIndex: "occurredOn" },
                    {
                      title: "银行账号",
                      dataIndex: "bankAccountLabel",
                      render: (label: string | null, receipt: Receipt) =>
                        label ?? (receipt.bankAccountId ? "账号已删除" : "—"),
                    },
                    {
                      title: "到账日期",
                      dataIndex: "valueDate",
                      render: (value: string | null) => value ?? "—",
                    },
                    {
                      title: "清账",
                      dataIndex: "clearedOn",
                      render: (clearedOn: string | null, receipt: Receipt) => {
                        if (receipt.method !== "BANK") return "—";
                        if (receipt.status !== "CONFIRMED") return "—";
                        return clearedOn ? (
                          <Tag color="blue">已清账 {clearedOn}</Tag>
                        ) : (
                          <Tag color="orange">待清账</Tag>
                        );
                      },
                    },
                    {
                      title: "状态",
                      dataIndex: "status",
                      render: (status: string) =>
                        status === "CONFIRMED" ? (
                          <Tag color="green">已确认</Tag>
                        ) : (
                          <Tag>已撤销</Tag>
                        ),
                    },
                    {
                      title: "操作",
                      key: "actions",
                      render: (_: unknown, receipt: Receipt) => (
                        <Space>
                          {receipt.id ? (
                            <>
                              <Button
                                size="small"
                                onClick={() => setDocumentId(receipt.id)}
                              >
                                正式收据
                              </Button>
                              <BusinessAttachmentButton
                                kind="RECEIPT"
                                ownerId={receipt.id}
                                onUnauthorized={onUnauthorized}
                              />
                            </>
                          ) : null}
                          {allowed("FUNDS_RECEIPT") && (
                            <VoidReceiptButton
                              receipt={receipt}
                              onDone={() => {
                                if (readFunds) void receipts.refetch();
                                if (readFunds) void balance.refetch();
                                if (readFunds) void outstanding.refetch();
                              }}
                              onError={setError}
                            />
                          )}
                          {receipt.method === "BANK" &&
                          receipt.status === "CONFIRMED" &&
                          !receipt.clearedOn ? (
                            <Button
                              size="small"
                              onClick={() => setClearing(receipt)}
                            >
                              清账
                            </Button>
                          ) : null}
                          {allowed("RECEIPT_REVERSE") && (
                            <ReverseReceiptButton
                              canApprove={allowed("RECEIPT_REVERSAL_APPROVE")}
                              receipt={receipt}
                              onDone={() => {
                                if (readFunds) void receipts.refetch();
                                if (readFunds) void balance.refetch();
                                if (readFunds) void outstanding.refetch();
                              }}
                              onError={setError}
                              onUnauthorized={onUnauthorized}
                            />
                          )}
                        </Space>
                      ),
                    },
                  ]}
                  locale={{ emptyText: "该学员还没有收款记录" }}
                />
              </QueryContent>
            )}
          </Card>

          {allowed("TEACHING_READ") &&
          detail.data.status === "ACTIVE" &&
          !!detail.data.courses?.length ? (
            <Card size="small" title="预进班" style={{ marginTop: 16 }}>
              <PreassignmentPanel
                enrollmentId={id}
                schoolId={detail.data.schoolId!}
                canMaintain={
                  !!permissions?.grantedActions?.includes("CLASS_PREASSIGN")
                }
                onUnauthorized={onUnauthorized}
              />
            </Card>
          ) : null}
          <Card size="small" title="退款与现金退出" style={{ marginTop: 16 }}>
            <RefundPanel
              canReadFunds={readFunds}
              canReconcile={
                allowed("TEACHING_READ") && !!detail.data.courses?.length
              }
              canOverride={allowed("REFUND_OVERRIDE")}
              canApplyRefund={allowed("REFUND_APPLY")}
              reversalAllowed={allowed}
              canPayRefund={allowed("REFUND_PAY")}
              canExecuteRefund={allowed("REFUND_EXECUTE")}
              canCancelRefund={allowed("REFUND_CANCEL")}
              canReconcileRefund={allowed("REFUND_RECONCILE")}
              enrollmentId={id}
              studentId={studentId!}
              schoolId={detail.data.schoolId!}
              courses={detail.data.courses ?? []}
              receipts={readFunds && receipts.isSuccess ? receipts.data : []}
              netAmount={detail.data.netAmount}
              version={detail.data.version}
              enrollmentActive={detail.data.status === "ACTIVE"}
              canMaintainGoods={
                allowed("ENROLLMENT_MAINTAIN") && allowed("PRODUCT_READ")
              }
              canRefundGoods={
                permissions?.grantedActions?.includes("REFUND_APPLY") ?? false
              }
              canReviewGoods={
                permissions?.grantedActions?.includes("SERVICE_FEE_REVIEW") ??
                false
              }
              canCorrectPrice={
                permissions?.grantedActions?.includes(
                  "ENROLLMENT_PRICE_CORRECT",
                ) ?? false
              }
              onUnauthorized={onUnauthorized}
              onChanged={() => {
                void detail.refetch();
                if (readFunds) void outstanding.refetch();
                if (readFunds) void balance.refetch();
                if (readFunds) void allocations.refetch();
                if (readFunds) void receipts.refetch();
              }}
            />
          </Card>
          {readPromotions && (
            <Card
              size="small"
              title={`已用优惠：${redemptions.isSuccess ? redemptionTotal : "—"}（优惠后净应收 ${detail.data.netAmount ?? "—"}）`}
              style={{ marginTop: 16 }}
            >
              <QueryContent
                embedded
                loading={redemptions.isPending}
                error={redemptions.error}
                onRetry={() => void redemptions.refetch()}
              >
                <Table
                  scroll={{ x: 550 }}
                  rowKey="id"
                  size="small"
                  dataSource={redemptions.data ?? []}
                  pagination={false}
                  columns={[
                    { title: "活动", dataIndex: "campaignName" },
                    {
                      title: "券码",
                      dataIndex: "couponCode",
                      render: (value: string | null) => value ?? "未用券",
                    },
                    { title: "优惠基数", dataIndex: "baseAmount" },
                    { title: "优惠金额", dataIndex: "discountAmount" },
                    { title: "原因", dataIndex: "reason" },
                    {
                      title: "时间",
                      dataIndex: "createdAt",
                      render: (v: string) =>
                        toLocalInput(v).replace("T", " ") || "—",
                    },
                  ]}
                  locale={{ emptyText: "还没有使用优惠活动或券" }}
                />
              </QueryContent>
            </Card>
          )}
          {readFunds && (
            <Card size="small" title="分配记录" style={{ marginTop: 16 }}>
              <QueryContent
                embedded
                loading={allocations.isPending}
                error={allocations.error}
                onRetry={() => void allocations.refetch()}
              >
                <Table
                  scroll={{ x: 500 }}
                  rowKey="id"
                  size="small"
                  dataSource={allocations.data ?? []}
                  pagination={false}
                  columns={[
                    { title: "金额", dataIndex: "amount" },
                    {
                      title: "状态",
                      dataIndex: "status",
                      render: (status: string) =>
                        status === "ACTIVE" ? (
                          <Tag color="green">占用中</Tag>
                        ) : (
                          <Tag>已释放</Tag>
                        ),
                    },
                    {
                      title: "操作",
                      key: "actions",
                      render: (_: unknown, allocation: Allocation) =>
                        allocation.status === "ACTIVE" &&
                        allowed("FUNDS_ALLOCATE") ? (
                          <ReleaseButton
                            allocation={allocation}
                            onDone={() => {
                              if (readFunds) void allocations.refetch();
                              if (readFunds) void outstanding.refetch();
                              if (readFunds) void receipts.refetch();
                              if (readFunds) void balance.refetch();
                            }}
                            onError={setError}
                          />
                        ) : null,
                    },
                  ]}
                  locale={{ emptyText: "还没有分配" }}
                />
              </QueryContent>
            </Card>
          )}
        </>
      ) : null}
      {discounting ? (
        <DiscountModal
          enrollmentId={id}
          expectedVersion={detail.data?.version ?? 0}
          onCancel={() => setDiscounting(false)}
          onDone={() => {
            setDiscounting(false);
            void detail.refetch();
            if (readFunds) void outstanding.refetch();
          }}
          onError={setError}
        />
      ) : null}
      {reducing ? (
        <DiscountModal
          enrollmentId={id}
          expectedVersion={detail.data?.version ?? 0}
          reduction
          onCancel={() => setReducing(false)}
          onDone={() => {
            setReducing(false);
            void detail.refetch();
            if (readFunds) void outstanding.refetch();
          }}
          onError={setError}
        />
      ) : null}
      {applyingPromotion ? (
        <PromotionApplyModal
          enrollmentId={id}
          expectedVersion={detail.data?.version ?? 0}
          schoolId={detail.data?.schoolId ?? ""}
          onCancel={() => setApplyingPromotion(false)}
          onDone={(result) => {
            setApplyingPromotion(false);
            setError("");
            setNotice(
              result.couponCode
                ? `券 ${result.couponCode} 已核销，优惠 ${result.discountAmount}，优惠后净应收 ${result.netAmount}。`
                : `活动已核销，优惠 ${result.discountAmount}，优惠后净应收 ${result.netAmount}。`,
            );
            void detail.refetch();
            if (readFunds) void outstanding.refetch();
            if (readPromotions) void redemptions.refetch();
          }}
          onError={setError}
        />
      ) : null}
      {receipting && studentId ? (
        <ReceiptCreator
          enrollment={detail.data}
          unpaid={readFunds && outstanding.isSuccess ? outstanding.data : null}
          schoolId={detail.data!.schoolId!}
          studentId={studentId}
          enrollmentId={id}
          onCancel={() => setReceipting(false)}
          onCreated={(receiptId) => {
            setReceipting(false);
            if (receiptId) setDocumentId(receiptId);
            if (readFunds) void receipts.refetch();
            if (readFunds) void balance.refetch();
            if (readFunds) void outstanding.refetch();
          }}
        />
      ) : null}
      {documentId ? (
        <FormalReceiptDialog
          id={documentId}
          onClose={() => setDocumentId(undefined)}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {clearing ? (
        <ClearReceiptModal
          receipt={clearing}
          onCancel={() => setClearing(undefined)}
          onDone={() => {
            setClearing(undefined);
            if (readFunds) void receipts.refetch();
          }}
          onError={setError}
        />
      ) : null}
    </DetailDrawer>
  );
}

/** 银行收款清账：补录银行流水号与到账日期并落清账日期；同一笔收款不能重复清账。 */
export function ClearReceiptModal({
  receipt,
  onCancel,
  onDone,
  onError,
}: {
  receipt: Receipt;
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const today = new Date().toISOString().slice(0, 10);
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const request = useRef<{ signature: string; id: string } | null>(null);

  async function save() {
    let values: { bankReference: string; valueDate: string; clearedOn: string };
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    const body = {
      bankReference: values.bankReference.trim(),
      valueDate: values.valueDate.trim(),
      clearedOn: values.clearedOn.trim(),
    };
    const signature = JSON.stringify({ id: receipt.id, ...body });
    if (request.current?.signature !== signature)
      request.current = { signature, id: newRequestId() };
    setBusy(true);
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/funds/receipts/{id}/clear",
        {
          params: { path: { id: receipt.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId: request.current.id, ...body },
        },
      );
      if (!response.ok) {
        if (response.status === 409) {
          onError(
            businessError(
              problem,
              "这笔收款已清账或状态已变化，请刷新后核对。",
            ),
          );
          onDone();
          return;
        }
        onError("清账失败，请核对权限与日期。");
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="收款清账"
      open
      onCancel={busy ? undefined : onCancel}
      mask={{ closable: !busy }}
      onOk={() => void save()}
      okText="确认清账"
      cancelText="取消"
      confirmLoading={busy}
    >
      <Typography.Paragraph type="secondary">
        清账会把银行流水号、到账日期与清账日期写入这笔收款并留下审计；
        已清账的收款不能再清账。
      </Typography.Paragraph>
      <Form
        form={form}
        layout="vertical"
        initialValues={{
          bankReference: receipt.bankReference ?? "",
          valueDate: receipt.valueDate ?? receipt.occurredOn ?? today,
          clearedOn: today,
        }}
      >
        <Form.Item
          label="银行流水号"
          name="bankReference"
          rules={[{ required: true, message: "请填写银行流水号" }]}
        >
          <Input maxLength={64} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="到账日期"
          name="valueDate"
          rules={[{ required: true, message: "请填写到账日期" }]}
        >
          <Input maxLength={10} disabled={busy} placeholder="YYYY-MM-DD" />
        </Form.Item>
        <Form.Item
          label="清账日期"
          name="clearedOn"
          rules={[{ required: true, message: "请填写清账日期" }]}
        >
          <Input maxLength={10} disabled={busy} placeholder="YYYY-MM-DD" />
        </Form.Item>
      </Form>
    </Modal>
  );
}

export function AllocateAction({
  active,
  enrollmentId,
  outstanding,
  receipts,
  onDone,
  onError,
}: {
  active: boolean;
  enrollmentId: string;
  outstanding: string | null;
  receipts: Receipt[];
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm();

  const [failure, setFailure] = useState("");
  if (!active) {
    return (
      <Typography.Text type="secondary">
        报名生效后才可分配收款。
      </Typography.Text>
    );
  }

  function fail(message: string) {
    setFailure(message);
    onError(message);
  }

  async function save() {
    if (busy) return;
    setFailure("");
    const values = await form.validateFields().catch(() => null);
    if (!values) return;
    setBusy(true);
    try {
      const token = await csrf();
      const { response, error } = await api.POST("/api/funds/allocations", {
        headers: { [token.headerName!]: token.token! },
        body: {
          receiptId: values.receiptId,
          enrollmentId,
          amount: String(values.amount),
        },
      });
      if (response.status === 409) {
        fail(
          (error as { code?: string } | undefined)?.code ===
            "ENROLLMENT_NOT_ACTIVE"
            ? "报名尚未生效或状态已变化，请刷新报名详情。"
            : "超出可用收款或报名未收金额，请核对后重试。",
        );
        return;
      }
      if (!response.ok) {
        fail("分配失败，请核对分配权限。");
        return;
      }
      form.resetFields();
      setOpen(false);
      onDone();
    } catch {
      fail("分配结果未知，请先刷新核对分配记录，避免重复分配。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <Button onClick={() => setOpen(true)} disabled={receipts.length === 0}>
        分配收款
      </Button>
      <Modal
        title="分配收款到本报名"
        open={open}
        onCancel={() => {
          if (busy) return;
          setFailure("");
          form.resetFields();
          setOpen(false);
        }}
        mask={{ closable: !busy }}
        footer={null}
      >
        {failure && <Alert type="error" title={failure} showIcon />}
        <Typography.Text type="secondary">
          未收金额：{outstanding ?? "—"}
        </Typography.Text>
        <Form form={form} layout="vertical">
          <Form.Item
            label="收款记录"
            name="receiptId"
            rules={[{ required: true, message: "请选择收款" }]}
          >
            <Select
              options={receipts.map((item) => ({
                value: item.id,
                label: `${item.occurredOn} 可用 ${item.availableAmount} 元`,
              }))}
              disabled={busy}
            />
          </Form.Item>
          <Form.Item
            label="分配金额（元）"
            name="amount"
            rules={[{ required: true, message: "请输入金额" }]}
          >
            <InputNumber
              min={0.01}
              precision={2}
              style={{ width: "100%" }}
              disabled={busy}
            />
          </Form.Item>
          <Button
            type="primary"
            onClick={() => void save()}
            loading={busy}
            disabled={busy}
          >
            确认分配
          </Button>
        </Form>
      </Modal>
    </>
  );
}

export function ReleaseButton({
  allocation,
  onDone,
  onError,
}: {
  allocation: Allocation;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);

  async function release() {
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/funds/allocations/{id}/release",
        {
          params: { path: { id: allocation.id! } },
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (!response.ok) {
        onError("释放失败，请核对分配权限。");
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Button size="small" disabled={busy} onClick={() => void release()}>
      释放
    </Button>
  );
}

export function VoidReceiptButton({
  receipt,
  onDone,
  onError,
}: {
  receipt: Receipt;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState("");

  async function voidIt() {
    setBusy(true);
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/funds/receipts/{id}/void",
        {
          params: { path: { id: receipt.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: receipt.version, reason: reason.trim() },
        },
      );
      if (response.status === 409) {
        onError(businessError(problem, "该收款已被分配或已变化，无法作废。"));
        return;
      }
      if (!response.ok) {
        onError("撤销失败，请核对权限。");
        return;
      }
      setOpen(false);
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <Button
        size="small"
        danger
        disabled={busy || receipt.status !== "CONFIRMED"}
        onClick={() => {
          setReason("");
          setOpen(true);
        }}
      >
        误录作废
      </Button>
      {open ? (
        <Modal
          open
          title="作废误录收款"
          onCancel={() => setOpen(false)}
          onOk={() => void voidIt()}
          okText="确认作废"
          confirmLoading={busy}
          okButtonProps={{ danger: true, disabled: !reason.trim() }}
        >
          <Input.TextArea
            aria-label="作废原因"
            placeholder="填写实际未收到款的原因"
            value={reason}
            onChange={(event) => setReason(event.target.value)}
            maxLength={500}
          />
        </Modal>
      ) : null}
    </>
  );
}

/** 反审核的阻塞原因：服务端按资金、预占、进班、消费四类前置条件返回稳定错误码。 */
const UNAPPROVE_BLOCKERS: Record<string, string> = {
  ENROLLMENT_HAS_ALLOCATION: "该报名仍有有效资金分配，请先释放分配。",
  ENROLLMENT_HAS_RESERVATION:
    "该报名仍有有效资金预占，请先取消现金退款的准备单。",
  ENROLLMENT_IN_CLASS: "该报名已进班，请先退班。",
  ENROLLMENT_HAS_CONSUMPTION: "该报名已有课次消费或考勤记录，请先退课。",
  ENROLLMENT_NOT_ACTIVE: "只有已审核生效的报名才能反审核。",
};

/**
 * 反审核报名：仅已审核报名可回退到待审核。
 *
 * <p>服务端会先检查资金分配、资金预占、班级成员与课次消费；任一命中即 409，
 * 这里把具体阻塞原因留在弹窗里，方便操作者按提示先撤分配 / 退班 / 退课。
 */
export function UnapproveButton({
  enrollment,
  onDone,
  onError,
  onUnauthorized,
}: {
  enrollment: EnrollmentView;
  onDone: () => void;
  onError: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState("");
  const [blocking, setBlocking] = useState<{ code: string; message: string }>();
  const requestId = useRef<string | null>(null);

  if (enrollment.status !== "ACTIVE") return null;

  async function unapproveIt() {
    setBusy(true);
    setBlocking(undefined);
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/enrollment/enrollments/{id}/unapprove",
        {
          params: { path: { id: enrollment.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: requestId.current ?? newRequestId(),
            reason: reason.trim(),
          },
        },
      );
      const code = (problem as { code?: string } | undefined)?.code;
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409 && code) {
        setBlocking({
          code,
          message:
            UNAPPROVE_BLOCKERS[code] ??
            businessError(problem, "当前不能反审核。"),
        });
        return;
      }
      if (!response.ok) {
        onError(businessError(problem, "反审核失败，请核对权限。"));
        return;
      }
      setOpen(false);
      requestId.current = null;
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <Button
        danger
        disabled={busy}
        onClick={() => {
          setReason("");
          setBlocking(undefined);
          requestId.current = newRequestId();
          setOpen(true);
        }}
      >
        反审核
      </Button>
      {open ? (
        <Modal
          open
          title="反审核报名"
          onCancel={() => setOpen(false)}
          onOk={() => void unapproveIt()}
          okText="确认反审核"
          confirmLoading={busy}
          okButtonProps={{ danger: true, disabled: !reason.trim() }}
        >
          <Typography.Paragraph type="secondary">
            反审核会把报名退回待审核。若仍有资金分配、资金预占、班级成员或课次消费，系统会拒绝并给出原因。
          </Typography.Paragraph>
          <Input.TextArea
            aria-label="反审核原因"
            placeholder="填写反审核原因（写入审计）"
            value={reason}
            onChange={(event) => setReason(event.target.value)}
            maxLength={200}
          />
          {blocking ? (
            <Alert
              style={{ marginTop: 12 }}
              type="warning"
              showIcon
              title={blocking.message}
              description={`错误码：${blocking.code}`}
            />
          ) : null}
        </Modal>
      ) : null}
    </>
  );
}

/** 现金收款冲正：原收款保留并新增负向流水，改由重录正确收款完成纠错。 */
const REVERSAL_BLOCKERS: Record<string, string> = {
  REVERSAL_SELF_APPROVAL: "不能审批自己发起的冲正。",
  REVERSAL_MANUAL_REVIEW: "已有关联消费或退费，请交财务专项核查。",
  REVERSAL_ALREADY_REQUESTED: "已有冲正申请，请重新打开查看。",
  RECEIPT_HAS_ALLOCATIONS: "该收款已有有效分配，请先释放分配再冲正。",
  RECEIPT_HAS_REFUNDS: "该收款已有退款占用，请先处理退款再冲正。",
  RECEIPT_ALREADY_REVERSED: "该收款已经冲正，不能重复冲正。",
  RECEIPT_NOT_CASH: "只有现金收款可以走冲正，其他方式请用作废或退款。",
  RECEIPT_NOT_CONFIRMED: "只有已确认的收款才能冲正。",
  PERIOD_LOCKED: "原收款所在财务月份已锁定，请先在财务锁月中解锁再冲正。",
};

export function ReverseReceiptButton({
  canApprove = false,
  receipt,
  onDone,
  onError,
  onUnauthorized,
}: {
  canApprove?: boolean;
  receipt: Receipt;
  onDone: () => void;
  onError: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState("");
  const [proof, setProof] = useState("");
  const [pending, setPending] = useState(false);
  const [notice, setNotice] = useState("");
  async function loadApplication() {
    setBusy(true);
    try {
      const { data, response } = await api.GET(
        "/api/funds/receipts/{id}/reversal-application",
        { params: { path: { id: receipt.id! } } },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        onError("读取冲正申请失败。");
        return;
      }
      setPending(!!data?.requestId);
      setProof(data?.proof ?? "");
      setReason(data?.reason ?? "");
      setOpen(true);
    } catch {
      onError("无法读取冲正申请，请重试。");
    } finally {
      setBusy(false);
    }
  }
  const [blocking, setBlocking] = useState<{ code: string; message: string }>();
  const requestId = useRef<string | null>(null);

  if (receipt.method !== "CASH" || receipt.status !== "CONFIRMED") return null;

  async function reverseIt() {
    setBusy(true);
    setBlocking(undefined);
    try {
      const token = await csrf();
      const { error: problem, response } = !pending
        ? await api.POST("/api/funds/receipts/{id}/reversal-application", {
            params: { path: { id: receipt.id! } },
            headers: { [token.headerName!]: token.token! },
            body: {
              requestId: requestId.current ?? newRequestId(),
              reason: reason.trim(),
              proof: proof.trim(),
            },
          })
        : await api.POST("/api/funds/receipts/{id}/reverse", {
            params: { path: { id: receipt.id! } },
            headers: { [token.headerName!]: token.token! },
            body: {
              requestId: requestId.current ?? newRequestId(),
              reason: reason.trim(),
            },
          });
      const code = (problem as { code?: string } | undefined)?.code;
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409 && code) {
        setBlocking({
          code,
          message:
            REVERSAL_BLOCKERS[code] ?? businessError(problem, "当前不能冲正。"),
        });
        return;
      }
      if (!response.ok) {
        onError(businessError(problem, "冲正失败，请核对权限。"));
        return;
      }
      setOpen(false);
      requestId.current = null;
      setNotice(pending ? "已整笔冲正" : "已申请，待他人复核");
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <Button
        size="small"
        disabled={busy}
        onClick={() => {
          setReason("");
          setBlocking(undefined);
          requestId.current = newRequestId();
          void loadApplication();
        }}
      >
        现金冲正
      </Button>
      {notice && <Tag role="status">{notice}</Tag>}
      {open ? (
        <Modal
          open
          title={pending ? "复核整笔现金冲正" : "申请整笔现金冲正"}
          onCancel={() => setOpen(false)}
          onOk={() => void reverseIt()}
          okText={
            pending
              ? canApprove
                ? "批准并冲正"
                : "等待财务主管复核"
              : "提交申请"
          }
          confirmLoading={busy}
          okButtonProps={{
            danger: pending,
            disabled:
              !reason.trim() || !proof.trim() || (pending && !canApprove),
          }}
        >
          <Typography.Paragraph type="secondary">
            原收款编号 <Typography.Text copyable>{receipt.id}</Typography.Text>
            ，日期 {receipt.occurredOn}，金额 {receipt.amount}{" "}
            元。冲正保留原单，由另一名财务主管复核后在原月整笔冲销。锁月需先申请解锁，处理后复核并复锁。仅在需要时重录正确收款。
          </Typography.Paragraph>
          <Input
            aria-label="凭证编号"
            placeholder="凭证编号"
            value={proof}
            onChange={(e) => setProof(e.target.value)}
            maxLength={200}
            readOnly={pending}
          />
          <Input.TextArea
            readOnly={pending}
            aria-label="冲正原因"
            placeholder="填写冲正原因（写入审计）"
            value={reason}
            onChange={(event) => setReason(event.target.value)}
            maxLength={500}
          />
          {blocking ? (
            <Alert
              style={{ marginTop: 12 }}
              type="warning"
              showIcon
              title={blocking.message}
              description={`错误码：${blocking.code}`}
            />
          ) : null}
        </Modal>
      ) : null}
    </>
  );
}

/** 登记一次性减免：独立授权、审批单（策略要求时）和报名版本共同防止并发改价。 */
export function DiscountModal({
  enrollmentId,
  expectedVersion,
  reduction = false,
  onCancel,
  onDone,
  onError,
}: {
  enrollmentId: string;
  expectedVersion: number;
  reduction?: boolean;
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const request = useRef<{
    requestId: string;
    amount: string;
    reason?: string;
    expectedVersion: number;
    approvalId?: string;
    action?: string;
  } | null>(null);
  const [form] = Form.useForm();

  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    if (busy) return;
    setBusy(true);
    try {
      const token = await csrf();
      const base = {
        requestId: newRequestId(),
        amount: String(values.amount),
        reason: values.reason || undefined,
        expectedVersion,
        approvalId: values.approvalId || undefined,
      };
      let response;
      let error: unknown;
      if (reduction) {
        const payload = (request.current ??= {
          ...base,
          action: values.action,
        });
        ({ response, error } = await api.POST(
          "/api/enrollment/enrollments/{id}/reductions",
          {
            params: { path: { id: enrollmentId } },
            headers: { [token.headerName!]: token.token! },
            body: payload as typeof base & {
              action: string;
              requestId: string;
            },
          },
        ));
      } else {
        const payload = (request.current ??= {
          ...base,
          requestId: base.requestId,
        });
        ({ response, error } = await api.POST(
          "/api/enrollment/enrollments/{id}/discounts",
          {
            params: { path: { id: enrollmentId } },
            headers: { [token.headerName!]: token.token! },
            body: payload,
          },
        ));
      }
      if (response.status === 409) {
        request.current = null;
        setUncertain(false);
        const code = (error as { code?: string })?.code;
        onError(
          code === "DISCOUNT_PRICE_FLOOR"
            ? "优惠后低于产品或课程成交底线，请核实学校规则。"
            : code === "APPROVAL_MISMATCH"
              ? "金额、原因、计价规则或报名内容与审批不一致，请核实后重新申请。"
              : code === "DISCOUNT_STACKING_NOT_ALLOWED"
                ? "学校规则不允许此优惠组合。"
                : code === "APPROVAL_REQUIRED"
                  ? "请先申请审批并填写已通过的审批单号。"
                  : "当前状态不允许减免，请检查分配、消费、退款及财务期间。",
        );
        return;
      }
      if (!response.ok) {
        if (response.status >= 500) setUncertain(true);
        else {
          request.current = null;
          setUncertain(false);
        }
        onError("登记减免失败，请核对优惠权限、审批单和报名版本。");
        return;
      }
      onDone();
    } catch {
      setUncertain(true);
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={reduction ? "登记批准减款" : "登记减免"}
      open
      onCancel={uncertain ? undefined : onCancel}
      closable={!busy && !uncertain}
      keyboard={!busy && !uncertain}
      mask={{ closable: !busy && !uncertain }}
      footer={null}
    >
      <Form form={form} layout="vertical">
        {reduction ? (
          <Form.Item
            label="减款类别"
            name="action"
            initialValue="ENROLLMENT_REDUCTION"
            rules={[{ required: true, message: "请选择减款类别" }]}
          >
            <Select
              disabled={busy || uncertain}
              options={[
                { value: "ENROLLMENT_REDUCTION", label: "报名金额减款" },
                { value: "SERVICE_FEE_REDUCTION", label: "服务费减款" },
              ]}
            />
          </Form.Item>
        ) : null}
        <Form.Item
          label="减免金额（元）"
          name="amount"
          rules={[{ required: true, message: "请输入金额" }]}
        >
          <InputNumber
            min={0.01}
            precision={2}
            style={{ width: "100%" }}
            disabled={busy || uncertain}
          />
        </Form.Item>
        <Form.Item
          label="原因"
          name="reason"
          rules={
            reduction
              ? [
                  {
                    required: true,
                    whitespace: true,
                    message: "请填写与审批申请一致的减款原因",
                  },
                ]
              : []
          }
        >
          <Input maxLength={200} disabled={busy || uncertain} />
        </Form.Item>
        <Form.Item
          label={
            reduction
              ? "已通过的特殊减款审批单号"
              : "已通过的审批单号（如策略要求）"
          }
          name="approvalId"
          rules={
            reduction
              ? [
                  {
                    required: true,
                    whitespace: true,
                    message: "特殊减款须逐笔审批",
                  },
                ]
              : []
          }
        >
          <Input disabled={busy || uncertain} />
        </Form.Item>
        <Typography.Text type="secondary">
          已发生消费或退课后暂不支持直接减款；多分配金额会原子释放回学员账户。
          {uncertain ? "上次结果未确认，请使用相同内容重试。" : ""}
        </Typography.Text>
        <div style={{ marginTop: 12 }}>
          <Button
            type="primary"
            onClick={() => void save()}
            loading={busy}
            disabled={busy}
          >
            {reduction ? "确认减款" : "确认减免"}
          </Button>
        </div>
      </Form>
    </Modal>
  );
}
