import { useEffect, useRef, useState } from "react";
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
} from "antd";
import { api, csrf, SessionExpired } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";
import { businessError, checked, errorMessage } from "../shared/commercial";
import { BusinessAttachmentButton } from "../shared/BusinessAttachmentPanel";
import { AttendanceCardPanel } from "./AttendanceCardPanel";

type Context = components["schemas"]["ContractContext"];
type Contract = components["schemas"]["ContractSummary"];
/** 合同打印登记：份数、用途与操作人，用于正式交付与套打留痕。 */
interface ContractPrintRow {
  id: string;
  contractId: string;
  layout?: string;
  copies: number;
  purpose?: string;
  printedAt?: string;
  printedBy?: string;
}
/** 版式与打印次数由合同服务返回；生成类型未覆盖时按可选字段读取。 */
type ContractRow = Contract & {
  layout?: string;
  printCount?: number;
  lastPrintedAt?: string;
};
const layoutLabels: Record<string, string> = {
  STANDARD: "标准版",
  FORMAL: "正式交付版",
  OVERLAY: "套打版",
};
type Exception = components["schemas"]["PaymentExceptionInput"];
type ExceptionRow = components["schemas"]["PaymentExceptionView"];
const stageLabels: Record<string, string> = {
  HOLD: "留位",
  JOIN: "入班或约课",
  START: "上课",
};

export function EnrollmentAdmission({
  id,
  onUnauthorized,
  showCards = true,
  allowed = () => false,
}: {
  allowed?: (action: string) => boolean;
  showCards?: boolean;
  id: string;
  onUnauthorized: () => void;
}) {
  const [contractMode, setContractMode] = useState<
    "generate" | "precontract" | "external" | Contract
  >();
  const [exceptionOpen, setExceptionOpen] = useState(false);
  const [printTarget, setPrintTarget] = useState<Contract>();
  const [error, setError] = useState("");
  const contracts = useQuery({
    queryKey: ["enrollment-contracts", id],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/enrollments/{id}/contracts", {
          params: { path: { id } },
          signal,
        }),
        "无法读取合同",
      ),
  });
  const rules = useQuery({
    queryKey: ["enrollment-payment-rules", id],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/enrollments/{id}/payment-rules", {
          params: { path: { id } },
          signal,
        }),
        "无法读取报名付款放行记录",
      ),
  });

  async function revoke(exceptionId: string) {
    setError("");
    try {
      const token = await csrf();
      const { response, error: problem } = await api.DELETE(
        "/api/enrollment/enrollments/{id}/payment-exceptions/{exceptionId}",
        {
          params: { path: { id, exceptionId } },
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (response.status === 401) throw new SessionExpired();
      if (!response.ok) throw new Error(businessError(problem, "撤销放行失败"));
      await rules.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    }
  }

  return (
    <>
      <Card title="合同与付款放行" size="small" style={{ marginTop: 16 }}>
        {error || contracts.error || rules.error ? (
          <Alert
            type="error"
            title={error || contracts.error?.message || rules.error?.message}
            action={
              contracts.error || rules.error ? (
                <Button
                  onClick={() => {
                    if (contracts.error) void contracts.refetch();
                    if (rules.error) void rules.refetch();
                  }}
                >
                  重试
                </Button>
              ) : undefined
            }
          />
        ) : null}
        <Space wrap>
          {rules.isSuccess && rules.data ? (
            <Tag color={rules.data.signed ? "green" : "default"}>
              {rules.data.signed ? "已签约" : "待签约"}
            </Tag>
          ) : null}
          {contracts.isSuccess && contracts.data?.canWrite ? (
            <>
              <Button
                onClick={() => setContractMode("generate")}
                disabled={!contracts.data.templates?.length}
              >
                生成合同
              </Button>
              {contracts.data.canPrecontract ? (
                <Button
                  onClick={() => setContractMode("precontract")}
                  disabled={!contracts.data.templates?.length}
                >
                  生成预合同
                </Button>
              ) : null}
              <Button onClick={() => setContractMode("external")}>
                关联外部已签合同
              </Button>
            </>
          ) : null}
          {rules.isSuccess && rules.data?.canGrant ? (
            <Button onClick={() => setExceptionOpen(true)}>
              登记或调整放行
            </Button>
          ) : null}
        </Space>
        {!contracts.error && (
          <Table
            scroll={{ x: 760 }}
            size="small"
            rowKey="id"
            pagination={false}
            loading={contracts.isPending}
            dataSource={contracts.data?.contracts ?? []}
            locale={{ emptyText: "该报名尚无合同" }}
            columns={[
              { title: "合同编号", dataIndex: "number" },
              {
                title: "类型",
                render: (_: unknown, row: Contract) =>
                  row.kind === "PRE" ? (
                    <Tag color={row.convertedContractId ? "green" : "gold"}>
                      {row.convertedContractId ? "预合同 · 已转正式" : "预合同"}
                    </Tag>
                  ) : (
                    <Tag>正式合同</Tag>
                  ),
              },
              {
                title: "覆盖报名",
                render: (_: unknown, row: Contract) =>
                  row.covered?.map((item) => item.productName).join("、"),
              },
              {
                title: "版式",
                render: (_: unknown, row: Contract) => {
                  const item = row as ContractRow;
                  return layoutLabels[item.layout ?? "STANDARD"] ?? "标准版";
                },
              },
              {
                title: "签署日期",
                dataIndex: "signedOn",
                render: (date: string | undefined, row: Contract) =>
                  date || (row.convertedContractId ? "—" : "待签"),
              },
              {
                title: "已打印",
                render: (_: unknown, row: Contract) => {
                  const item = row as ContractRow;
                  const count = item.printCount ?? 0;
                  return count > 0
                    ? `${count} 份 · ${item.lastPrintedAt?.slice(0, 10) ?? ""}`
                    : "未打印";
                },
              },
              {
                title: "原件",
                render: (_: unknown, row: Contract) => (
                  <Space wrap>
                    {row.generated ? (
                      <Button
                        type="link"
                        href={`/api/enrollment/contracts/${row.id}/original`}
                        target="_blank"
                        rel="noreferrer"
                      >
                        预览打印
                      </Button>
                    ) : null}
                    {row.signedOn ? (
                      <Button
                        type="link"
                        href={`/api/enrollment/contracts/${row.id}/original?signed=true`}
                      >
                        下载签署原件
                      </Button>
                    ) : contracts.data?.canWrite && row.generated ? (
                      <Button size="small" onClick={() => setContractMode(row)}>
                        上传已签原件
                      </Button>
                    ) : null}
                    {row.generated &&
                    contracts.isSuccess &&
                    contracts.data?.canWrite &&
                    allowed(
                      ((row as ContractRow).printCount ?? 0) > 0
                        ? "CONTRACT_REPRINT"
                        : "CONTRACT_PRINT",
                    ) ? (
                      <Button size="small" onClick={() => setPrintTarget(row)}>
                        打印登记
                      </Button>
                    ) : null}
                  </Space>
                ),
              },
              {
                title: "附件",
                render: (_: unknown, row: Contract) =>
                  row.id ? (
                    <BusinessAttachmentButton
                      kind="CONTRACT"
                      ownerId={row.id}
                      onUnauthorized={onUnauthorized}
                    />
                  ) : null,
              },
            ]}
          />
        )}
        {rules.isSuccess && rules.data?.exceptions?.length ? (
          <Table
            scroll={{ x: 760 }}
            size="small"
            rowKey="id"
            pagination={false}
            dataSource={rules.data.exceptions}
            columns={[
              {
                title: "放行环节",
                render: (_: unknown, row: ExceptionRow) =>
                  `${row.classKind === "ONE_ON_ONE" ? "一对一" : "多人班"} · ${stageLabels[row.checkpoint ?? ""]}`,
              },
              { title: "截止日", dataIndex: "expiresOn" },
              {
                title: "已用/允许课次",
                render: (_: unknown, row: ExceptionRow) =>
                  row.lessonLimit == null
                    ? "—"
                    : `${row.used ?? 0} / ${row.lessonLimit}`,
              },
              { title: "原因", dataIndex: "reason" },
              {
                title: "状态",
                render: (_: unknown, row: ExceptionRow) =>
                  row.active ? (
                    <Space>
                      <Tag color="green">有效</Tag>
                      {rules.data?.canGrant && row.id ? (
                        <Button
                          size="small"
                          onClick={() => void revoke(row.id!)}
                        >
                          撤销
                        </Button>
                      ) : null}
                    </Space>
                  ) : (
                    <Tag>已结束</Tag>
                  ),
              },
            ]}
          />
        ) : null}
        {contractMode && contracts.data ? (
          <ContractForm
            id={id}
            mode={contractMode}
            context={contracts.data}
            onClose={() => setContractMode(undefined)}
            onUnauthorized={onUnauthorized}
            onDone={() => {
              setContractMode(undefined);
              void contracts.refetch();
              void rules.refetch();
            }}
          />
        ) : null}
        {printTarget ? (
          <ContractPrintForm
            canBatch={allowed("CONTRACT_BATCH_PRINT")}
            canReprint={allowed("CONTRACT_REPRINT")}
            contract={printTarget}
            onClose={() => setPrintTarget(undefined)}
            onUnauthorized={onUnauthorized}
            onDone={() => {
              void contracts.refetch();
            }}
          />
        ) : null}
        {exceptionOpen ? (
          <ExceptionForm
            id={id}
            onClose={() => setExceptionOpen(false)}
            onUnauthorized={onUnauthorized}
            onDone={() => {
              setExceptionOpen(false);
              void rules.refetch();
            }}
          />
        ) : null}
      </Card>
      {showCards && (
        <AttendanceCardPanel id={id} onUnauthorized={onUnauthorized} />
      )}
    </>
  );
}

function ContractForm({
  id,
  mode,
  context,
  onClose,
  onDone,
  onUnauthorized,
}: {
  id: string;
  mode: "generate" | "precontract" | "external" | Contract;
  context: Context;
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm();
  const [file, setFile] = useState<File>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [previewBusy, setPreviewBusy] = useState(false);
  const [previewUrl, setPreviewUrl] = useState<string>();
  const request = useRef(newRequestId());
  const existing = typeof mode === "object" ? mode : undefined;
  const generating = mode === "generate" || mode === "precontract";
  const precontract = mode === "precontract";

  useEffect(() => {
    if (!previewUrl) return;
    return () => URL.revokeObjectURL(previewUrl);
  }, [previewUrl]);

  async function save(input: {
    enrollmentIds?: string[];
    signedOn?: string;
    externalNumber?: string;
    templateId?: string;
  }) {
    if (!generating && !file) {
      setError("请选择已签署的合同 PDF。");
      return;
    }
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      const enrollmentIds = [...new Set([id, ...(input.enrollmentIds ?? [])])];
      if (generating) {
        const template = context.templates?.find(
          (candidate) => candidate.id === input.templateId,
        );
        if (!template)
          throw new Error("请选择适用于当前报名的已发布合同模板。");
        checked(
          await api.POST(
            precontract
              ? "/api/enrollment/enrollments/{id}/precontracts"
              : "/api/enrollment/enrollments/{id}/contracts",
            {
              params: { path: { id } },
              headers,
              body: {
                requestId: request.current,
                enrollmentIds,
                templateId: template.id,
                templateRevision: template.revision,
              },
            },
          ),
          precontract ? "生成预合同失败" : "生成合同失败",
        );
      } else {
        const body = new FormData();
        body.append("pdf", file!);
        body.append("signedOn", input.signedOn!);
        if (!existing) {
          body.append("requestId", request.current);
          body.append("externalNumber", input.externalNumber!);
          for (const enrollmentId of enrollmentIds)
            body.append("enrollmentIds", enrollmentId);
        }
        const route = existing
          ? `/api/enrollment/contracts/${encodeURIComponent(existing.id!)}/signature`
          : `/api/enrollment/enrollments/${encodeURIComponent(id)}/external-contract`;
        const response = await fetch(route, {
          method: "POST",
          body,
          headers,
          credentials: "same-origin",
        });
        if (response.status === 401) throw new SessionExpired();
        if (!response.ok)
          throw new Error(
            businessError(
              await response.json().catch(() => null),
              "归档已签原件失败",
            ),
          );
      }
      onDone();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function preview() {
    const input = form.getFieldsValue();
    const template = context.templates?.find(
      (candidate) => candidate.id === input.templateId,
    );
    if (!template) {
      setError("请选择适用于当前报名的合同模板。");
      return;
    }
    setPreviewBusy(true);
    setError("");
    try {
      const token = await csrf();
      const enrollmentIds = [...new Set([id, ...(input.enrollmentIds ?? [])])];
      const response = await fetch(
        "/api/enrollment/schools/" +
          encodeURIComponent(context.schoolId!) +
          "/contract-templates/preview",
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({
            templateId: template.id,
            revision: template.revision,
            enrollmentId: id,
            enrollmentIds,
          }),
        },
      );
      if (response.status === 401) throw new SessionExpired();
      if (!response.ok)
        throw new Error(
          businessError(
            await response.json().catch(() => null),
            precontract ? "生成预合同预览失败" : "生成真实报名合同预览失败",
          ),
        );
      setPreviewUrl(URL.createObjectURL(await response.blob()));
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setPreviewBusy(false);
    }
  }

  return (
    <Modal
      open
      title={
        existing
          ? "上传已签原件"
          : precontract
            ? "生成预合同"
            : generating
              ? "生成合同"
              : "关联外部已签合同"
      }
      onCancel={onClose}
      onOk={() => form.submit()}
      okText={precontract ? "生成预合同" : generating ? "生成合同" : "归档原件"}
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Form
        form={form}
        disabled={busy}
        scrollToFirstError
        layout="vertical"
        initialValues={{
          enrollmentIds: [id],
          templateId: context.templates?.[0]?.id,
        }}
        onFinish={(input) => void save(input)}
      >
        {generating ? (
          <Form.Item
            name="templateId"
            label="已发布合同模板"
            rules={[{ required: true, message: "请选择合同模板" }]}
          >
            <Select
              options={context.templates?.map((template) => ({
                value: template.id,
                label: template.name + " · v" + template.revision,
              }))}
              onChange={() => setPreviewUrl(undefined)}
            />
          </Form.Item>
        ) : null}
        {!existing ? (
          <Form.Item
            name="enrollmentIds"
            label="合同覆盖的报名"
            rules={[{ required: true }]}
          >
            <Select
              mode="multiple"
              options={context.options?.map((item) => ({
                value: item.id,
                label:
                  item.productName +
                  " · " +
                  item.enrollmentDate +
                  " · " +
                  (item.campusName ? item.campusName + " · " : "") +
                  item.amount +
                  " 元",
                disabled: item.id === id,
              }))}
              onChange={() => setPreviewUrl(undefined)}
            />
          </Form.Item>
        ) : null}
        {generating ? (
          <Space direction="vertical" style={{ width: "100%" }}>
            <Button
              htmlType="button"
              loading={previewBusy}
              onClick={() => void preview()}
            >
              用已选报名数据预览
            </Button>
            {previewUrl ? (
              <iframe
                title="合同真实数据预览"
                src={previewUrl}
                style={{ width: "100%", height: 440, border: "1px solid #ddd" }}
              />
            ) : null}
          </Space>
        ) : null}
        {mode === "external" ? (
          <Form.Item
            name="externalNumber"
            label="外部合同编号"
            rules={[{ required: true }]}
          >
            <Input maxLength={120} />
          </Form.Item>
        ) : null}
        {!generating ? (
          <>
            <Form.Item
              name="signedOn"
              label="签署日期"
              rules={[{ required: true }]}
            >
              <Input type="date" />
            </Form.Item>
            <Form.Item label="已签合同 PDF（不超过 5 MB）">
              <Input
                type="file"
                accept="application/pdf,.pdf"
                onChange={(event) => {
                  const picked = event.target.files?.[0];
                  if (picked && picked.size > 5 * 1024 * 1024) {
                    setFile(undefined);
                    setError("合同 PDF 不能超过 5 MB。");
                  } else {
                    setFile(picked);
                    setError("");
                  }
                }}
              />
            </Form.Item>
          </>
        ) : null}
      </Form>
    </Modal>
  );
}

function ExceptionForm({
  id,
  onClose,
  onDone,
  onUnauthorized,
}: {
  id: string;
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<Exception>();
  const checkpoint = Form.useWatch("checkpoint", form) ?? "START";
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function save(input: Exception) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/enrollment/enrollments/{id}/payment-exceptions", {
          params: { path: { id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            ...input,
            lessonLimit:
              input.checkpoint === "START" ? input.lessonLimit : undefined,
          },
        }),
        "保存放行失败",
      );
      onDone();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title="报名付款放行"
      onCancel={onClose}
      onOk={() => form.submit()}
      okText="确认授权"
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Form
        form={form}
        disabled={busy}
        scrollToFirstError
        layout="vertical"
        initialValues={{
          classKind: "GROUP",
          checkpoint: "START",
          lessonLimit: 2,
        }}
        onFinish={(input) => void save(input)}
      >
        <Form.Item
          name="classKind"
          label="适用班型"
          rules={[{ required: true }]}
        >
          <Select
            options={[
              { value: "GROUP", label: "多人班" },
              { value: "ONE_ON_ONE", label: "一对一" },
            ]}
          />
        </Form.Item>
        <Form.Item
          name="checkpoint"
          label="放行环节"
          rules={[{ required: true }]}
        >
          <Select
            options={Object.entries(stageLabels).map(([value, label]) => ({
              value,
              label,
            }))}
          />
        </Form.Item>
        <Form.Item
          name="expiresOn"
          label="放行截止日"
          rules={[{ required: true }]}
        >
          <Input type="date" />
        </Form.Item>
        {checkpoint === "START" ? (
          <Form.Item
            name="lessonLimit"
            label="最多放行课次"
            rules={[{ required: true }]}
          >
            <InputNumber min={1} max={100} precision={0} />
          </Form.Item>
        ) : null}
        <Form.Item
          name="reason"
          label="授权原因"
          rules={[{ required: true, whitespace: true }]}
        >
          <Input.TextArea maxLength={500} />
        </Form.Item>
      </Form>
    </Modal>
  );
}
/**
 * 合同打印登记：按合同记录交付份数、用途与操作人。
 *
 * 合同正文版式由模板决定（标准/正式交付/套打），这里只登记“这一次打印了几份、为什么打印”，
 * 以便正式交付与套打都有可查的留痕。
 */
function ContractPrintForm({
  canBatch,
  canReprint,
  contract,
  onClose,
  onDone,
  onUnauthorized,
}: {
  canBatch: boolean;
  canReprint: boolean;
  contract: ContractRow;
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [prints, setPrints] = useState<ContractPrintRow[]>([]);
  const reprint = (contract.printCount ?? 0) > 0 || prints.length > 0;
  const [loading, setLoading] = useState(true);
  const request = useRef(newRequestId());

  useEffect(() => {
    let active = true;
    void (async () => {
      try {
        const response = await fetch(
          `/api/enrollment/contracts/${encodeURIComponent(contract.id!)}/prints`,
          { credentials: "same-origin" },
        );
        if (response.status === 401) throw new SessionExpired();
        if (!response.ok) throw new Error("无法读取合同打印记录");
        const rows = (await response.json()) as ContractPrintRow[];
        if (active) setPrints(rows);
      } catch (failure) {
        if (active) setError(errorMessage(failure, onUnauthorized));
      } finally {
        if (active) setLoading(false);
      }
    })();
    return () => {
      active = false;
    };
    // 只在打开该合同时拉一次记录；重放同一请求身份由服务端幂等保证。
  }, [contract.id, onUnauthorized]);

  async function save(input: { copies: number; purpose: string }) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch(
        `/api/enrollment/contracts/${encodeURIComponent(contract.id!)}/prints`,
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({
            requestId: request.current,
            copies: input.copies,
            purpose: input.purpose,
          }),
        },
      );
      if (response.status === 401) throw new SessionExpired();
      if (!response.ok)
        throw new Error(
          businessError(
            await response.json().catch(() => null),
            "登记打印失败",
          ),
        );
      const saved = (await response.json()) as ContractPrintRow;
      setPrints((current) => [saved, ...current]);
      request.current = newRequestId();
      form.setFieldsValue({ copies: 1, purpose: "" });
      onDone();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title="合同打印登记"
      onCancel={onClose}
      onOk={() => form.submit()}
      okText="登记打印"
      okButtonProps={{ disabled: loading || (reprint && !canReprint) }}
      cancelText="关闭"
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
      width={720}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Form
        form={form}
        disabled={busy}
        scrollToFirstError
        layout="vertical"
        initialValues={{ copies: 1, purpose: reprint ? "" : "正式交付" }}
        onFinish={(input) => void save(input)}
      >
        <Form.Item
          name="copies"
          label="打印份数"
          rules={[
            { required: true, message: "请填写打印份数" },
            {
              validator: (_, value: number) =>
                value >= 1 && value <= 20
                  ? Promise.resolve()
                  : Promise.reject(new Error("打印份数须在 1 至 20 之间")),
            },
          ]}
        >
          <InputNumber
            disabled={!canBatch}
            min={1}
            max={canBatch ? 20 : 1}
            precision={0}
            style={{ width: 160 }}
          />
        </Form.Item>
        <Form.Item
          name="purpose"
          label="打印用途"
          extra="补打须填写具体原因，多份打印需另行授权。"
          rules={[
            { required: true, whitespace: true, message: "请填写打印用途" },
            {
              validator: (_, value) =>
                reprint && value?.trim() === "正式交付"
                  ? Promise.reject(new Error("请填写具体补打原因"))
                  : Promise.resolve(),
            },
          ]}
        >
          <Input
            maxLength={200}
            placeholder="例如：正式交付、学员留存、学校备案"
          />
        </Form.Item>
      </Form>
      <Table
        scroll={{ x: 760 }}
        size="small"
        rowKey="id"
        loading={loading}
        pagination={false}
        dataSource={prints}
        locale={{ emptyText: "该合同还没有打印记录" }}
        columns={[
          { title: "打印时间", dataIndex: "printedAt" },
          {
            title: "版式",
            dataIndex: "layout",
            render: (value?: string) =>
              layoutLabels[value ?? "STANDARD"] ?? "标准版",
          },
          { title: "份数", dataIndex: "copies" },
          { title: "用途", dataIndex: "purpose" },
          { title: "操作人", dataIndex: "printedBy" },
        ]}
      />
    </Modal>
  );
}
