import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Descriptions,
} from "antd";
import { api, csrf } from "../../shared/http";
import { useSession } from "../../app/session";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";
import { businessError } from "../shared/commercial";
import type { StudentSummary, EnrollmentView } from "./enrollmentShared";
import {
  AMOUNT_TYPES,
  PAYMENT_METHODS,
  useSchoolDictionaryLabels,
} from "../shared/schoolDictionaryLabels";
type BankAccount = components["schemas"]["BankAccount"];

/**
 * 收款表单的银行账号候选：只列本校启用中的账号。
 *
 * 与设置页的 ["bank-accounts", schoolId] 分开缓存：这里按 ACTIVE 过滤，
 * 不能覆盖设置页需要的停用账号。
 */
function useBankAccounts(
  schoolId: string,
  enabled: boolean,
  onUnauthorized: () => void,
) {
  return useQuery({
    queryKey: ["receipt-bank-accounts", schoolId],
    enabled: enabled && !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/bank-accounts", {
        params: { query: { schoolId } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取本校银行账号，请确认银行账号查看权限");
      return data.filter((account: BankAccount) => account.status === "ACTIVE");
    },
  });
}

/** BANK 方式专用：银行账号、流水号、到账日期。非银行方式服务端会拒绝这些字段。 */
function BankReceiptFields({
  bankAccounts,
  disabled,
}: {
  bankAccounts: ReturnType<typeof useBankAccounts>;
  disabled?: boolean;
}) {
  return (
    <>
      <Form.Item
        label="收款银行账号"
        name="bankAccountId"
        rules={[{ required: true, message: "请选择本校启用中的银行账号" }]}
      >
        <Select
          disabled={disabled}
          loading={bankAccounts.isFetching}
          placeholder="选择本校银行账号"
          options={(bankAccounts.data ?? []).map((account) => ({
            value: account.id!,
            label: `${account.accountName ?? ""} ${account.bankName ?? ""} ****${(account.accountNumber ?? "").slice(-4)}`,
          }))}
          notFoundContent={
            bankAccounts.error
              ? bankAccounts.error.message
              : bankAccounts.isFetching
                ? "正在读取…"
                : "本校还没有启用中的银行账号"
          }
        />
      </Form.Item>
      <Form.Item label="银行流水号" name="bankReference">
        <Input
          maxLength={64}
          disabled={disabled}
          placeholder="银行回单流水号，可留空，清账时补录"
        />
      </Form.Item>
      <Form.Item label="到账日期" name="valueDate">
        <Input
          maxLength={10}
          disabled={disabled}
          placeholder="YYYY-MM-DD，留空则同收款日期"
        />
      </Form.Item>
    </>
  );
}

/**
 * 报名/收款的表单与弹窗：收款、分配、释放、作废、优惠、批量报名、详情。
 *
 * 与工作台列表分开，避免单文件继续膨胀；它们只依赖 props 与服务端接口，不持有列表状态。
 */
export function PrepaymentCreator({
  schoolId,
  open,
  onCancel,
  onCreated,
  onUnauthorized,
}: {
  schoolId: string;
  open: boolean;
  onCancel: () => void;
  onCreated: (studentId: string, receiptId?: string) => void;
  onUnauthorized: () => void;
}) {
  const paymentMethods = useSchoolDictionaryLabels(
    schoolId,
    "PAYMENT_METHOD",
    PAYMENT_METHODS,
    false,
  );
  const [keyword, setKeyword] = useState("");
  const [studentId, setStudentId] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();
  const requestRef = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );
  const students = useQuery({
    queryKey: ["prepayment-students", schoolId, keyword.trim()],
    enabled: open && keyword.trim().length >= 2,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/archive/students", {
        params: {
          query: { schoolId, search: keyword.trim(), page: 0, size: 20 },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法检索学员档案，请确认学员读取权限");
      return (data.items ?? []).filter((item) => item.schoolId === schoolId);
    },
  });

  const method = Form.useWatch("method", form) ?? "CASH";
  const bankAccounts = useBankAccounts(
    schoolId,
    open && method === "BANK",
    onUnauthorized,
  );

  async function save() {
    let values: {
      amount: number;
      method: string;
      occurredOn: string;
      replacesReceiptId?: string;
      bankAccountId?: string;
      bankReference?: string;
      valueDate?: string;
    };
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    if (!studentId || busy) {
      setError("请选择本校学员");
      return;
    }
    const body = {
      schoolId,
      studentId,
      amount: String(values.amount),
      method: values.method ?? "CASH",
      occurredOn: values.occurredOn,
      replacesReceiptId: values.replacesReceiptId?.trim() || undefined,
      purpose: "DEPOSIT",
      ...(values.method === "BANK"
        ? {
            bankAccountId: values.bankAccountId,
            bankReference: values.bankReference?.trim() || undefined,
            valueDate: values.valueDate?.trim() || undefined,
          }
        : {}),
    };
    const fingerprint = JSON.stringify(body);
    if (requestRef.current?.fingerprint !== fingerprint) {
      requestRef.current = { fingerprint, requestId: newRequestId() };
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const {
        data,
        error: problem,
        response,
      } = await api.POST("/api/funds/receipts", {
        headers: { [token.headerName!]: token.token! },
        body: { ...body, requestId: requestRef.current.requestId },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          response.status >= 500
            ? "收款结果暂时未知；保持学员、金额、方式和日期不变后重试，系统将使用同一请求身份防止重复入账。"
            : response.status === 409
              ? businessError(
                  problem,
                  "该校的签约规则可能需要从报名详情收取定金，请核对条件。",
                )
              : "预收款登记失败，请核对收款权限、财务期间和金额。",
        );
        return;
      }
      requestRef.current = null;
      onCreated(studentId, data?.id);
    } catch {
      setError(
        "收款结果暂时未知；保持学员、金额、方式和日期不变后重试，系统将使用同一请求身份防止重复入账。",
      );
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="登记学员预收款"
      open={open}
      onCancel={onCancel}
      onOk={() => void save()}
      okText="确认收款"
      cancelText="取消"
      confirmLoading={busy}
      okButtonProps={{ disabled: !studentId || busy }}
      mask={{ closable: false }}
      closable={!busy}
      keyboard={!busy}
      cancelButtonProps={{ disabled: busy }}
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {students.error ? (
        <Alert title={students.error.message} type="error" showIcon />
      ) : null}
      <Form
        form={form}
        disabled={busy}
        scrollToFirstError
        layout="vertical"
        initialValues={{
          method: "CASH",
          occurredOn: new Date().toISOString().slice(0, 10),
        }}
      >
        <Form.Item label="学员（输入姓名、学员号或电话检索）" required>
          <Select
            aria-label="学员（输入姓名、学员号或电话检索）"
            showSearch
            filterOption={false}
            placeholder="输入至少 2 个字符检索本校学员"
            searchValue={keyword}
            onSearch={(value) => {
              setKeyword(value);
              if (value.trim()) setStudentId(undefined);
            }}
            onChange={setStudentId}
            value={studentId}
            loading={students.isFetching}
            options={(students.data ?? []).map((item: StudentSummary) => ({
              value: item.id!,
              label: `${item.studentNo ?? ""} ${item.name ?? "未命名学员"}${item.phone ? ` · ${item.phone}` : ""}`,
            }))}
            notFoundContent={
              keyword.trim().length < 2
                ? "请输入至少 2 个字符"
                : students.isFetching
                  ? "正在检索…"
                  : "没有匹配的本校学员"
            }
          />
        </Form.Item>
        <Form.Item
          label="预收金额（元）"
          name="amount"
          rules={[{ required: true, message: "请输入金额" }]}
        >
          <InputNumber min={0.01} precision={2} style={{ width: "100%" }} />
        </Form.Item>
        <Form.Item label="收款方式" name="method">
          <Select options={paymentMethods.options} />
        </Form.Item>
        {method === "BANK" ? (
          <BankReceiptFields bankAccounts={bankAccounts} />
        ) : null}
        <Form.Item
          label="冲正后重录的原收款编号"
          name="replacesReceiptId"
          extra="仅纠错重录时填写，普通收款留空。"
          rules={[
            {
              pattern: /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i,
              message: "请输入完整的原收款编号",
            },
          ]}
        >
          <Input allowClear maxLength={36} />
        </Form.Item>
        <Form.Item
          label="收款日期"
          name="occurredOn"
          rules={[{ required: true, message: "请输入日期" }]}
        >
          <Input maxLength={10} />
        </Form.Item>
      </Form>
      <Alert
        type="info"
        showIcon
        title="该笔款项先进入学员可用余额；报名成立后，在报名详情中分配到对应报名抵扣未收金额。"
      />
    </Modal>
  );
}

export function ReceiptCreator({
  schoolId,
  studentId,
  enrollmentId,
  enrollment,
  unpaid,
  onCancel,
  onCreated,
}: {
  schoolId: string;
  studentId: string;
  enrollmentId?: string;
  enrollment?: EnrollmentView;
  unpaid?: string | null;
  onCancel: () => void;
  onCreated: (receiptId?: string) => void;
}) {
  const paymentMethods = useSchoolDictionaryLabels(
    schoolId,
    "PAYMENT_METHOD",
    PAYMENT_METHODS,
    false,
  );
  const amountTypes = useSchoolDictionaryLabels(
    schoolId,
    "AMOUNT_TYPE",
    AMOUNT_TYPES,
    false,
  );
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();
  const request = useRef<{ signature: string; id: string } | null>(null);
  const { onUnauthorized } = useSession();
  const method = Form.useWatch("method", form) ?? "CASH";
  const bankAccounts = useBankAccounts(
    schoolId,
    method === "BANK",
    onUnauthorized,
  );

  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    const body = {
      schoolId,
      studentId,
      amount: String(values.amount),
      method: values.method ?? "CASH",
      occurredOn: values.occurredOn,
      replacesReceiptId: values.replacesReceiptId?.trim() || undefined,
      purpose: values.purpose,
      intendedEnrollmentId: enrollmentId,
      ...(values.method === "BANK"
        ? {
            bankAccountId: values.bankAccountId,
            bankReference: values.bankReference?.trim() || undefined,
            valueDate: values.valueDate?.trim() || undefined,
          }
        : {}),
    };
    const signature = JSON.stringify(body);
    if (request.current?.signature !== signature)
      request.current = { signature, id: newRequestId() };
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const {
        data,
        error: problem,
        response,
      } = await api.POST("/api/funds/receipts", {
        headers: { [token.headerName!]: token.token! },
        body: { ...body, requestId: request.current.id },
      });
      if (!response.ok) {
        setError(
          response.status === 409
            ? businessError(problem, "收款条件或财务期间已变化。")
            : response.status >= 500
              ? "收款结果尚未确认，请先核对收款记录，重试时保持内容不变。"
              : "收款确认失败，请核对权限与金额。",
        );
        return;
      }
      onCreated(data?.id);
    } catch {
      setError("网络或登录异常，请先核对收款记录，重试时保持内容不变。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="确认收款"
      open
      onCancel={onCancel}
      mask={{ closable: false }}
      closable={!busy}
      keyboard={!busy}
      cancelButtonProps={{ disabled: busy }}
      footer={null}
    >
      {enrollment && (
        <Descriptions
          column={1}
          size="small"
          bordered
          style={{ marginBottom: 16 }}
          items={[
            { key: "student", label: "学员", children: enrollment.studentName },
            {
              key: "number",
              label: "报名号",
              children: enrollment.enrollmentNo ?? "历史记录未分配",
            },
            { key: "product", label: "产品", children: enrollment.productName },
            { key: "amount", label: "未收金额（元）", children: unpaid ?? "—" },
          ]}
        />
      )}
      {error ? <Alert title={error} type="error" /> : null}
      {enrollmentId && (
        <Alert
          type="info"
          showIcon
          title="确认收款后，款项先计入学员账户。请由有分配权限的人员将款项分配到本报名，未收金额才会减少。"
        />
      )}
      <Form
        form={form}
        disabled={busy}
        scrollToFirstError
        layout="vertical"
        initialValues={{
          method: "CASH",
          purpose: enrollmentId ? "TUITION" : undefined,
        }}
      >
        {enrollmentId ? (
          <Form.Item
            label="收款用途"
            name="purpose"
            rules={[{ required: true }]}
          >
            <Select
              disabled={busy}
              options={amountTypes.options.filter(
                (option) => option.value !== "UNSPECIFIED",
              )}
            />
          </Form.Item>
        ) : null}
        <Form.Item
          label="收款金额（元）"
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
        <Form.Item label="收款方式" name="method">
          <Select options={paymentMethods.options} disabled={busy} />
        </Form.Item>
        {method === "BANK" ? (
          <BankReceiptFields bankAccounts={bankAccounts} disabled={busy} />
        ) : null}
        <Form.Item
          label="冲正后重录的原收款编号"
          name="replacesReceiptId"
          extra="仅纠错重录时填写，普通收款留空。"
          rules={[
            {
              pattern: /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i,
              message: "请输入完整的原收款编号",
            },
          ]}
        >
          <Input allowClear maxLength={36} />
        </Form.Item>
        <Form.Item
          label="收款日期"
          name="occurredOn"
          rules={[{ required: true, message: "请输入日期" }]}
          initialValue={new Date().toISOString().slice(0, 10)}
        >
          <Input maxLength={10} disabled={busy} />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          确认收款
        </Button>
      </Form>
    </Modal>
  );
}
