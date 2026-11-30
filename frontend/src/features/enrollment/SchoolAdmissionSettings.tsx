import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Switch,
  Tabs,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { checked, errorMessage } from "../shared/commercial";

const checkpoints = [
  { value: "HOLD", label: "留班位或占预约时段" },
  { value: "JOIN", label: "进班或发布一对一预约" },
  { value: "START", label: "上课并登记或确认实际出勤" },
] as const;

const kinds = [
  { value: "GROUP", label: "多人班" },
  { value: "ONE_ON_ONE", label: "一对一" },
] as const;

const ruleRows = kinds.flatMap((kind) =>
  checkpoints.map((stage) => ({ kind, stage })),
);
const modes = [
  { value: "NONE", label: "不限" },
  { value: "PARTIAL", label: "已付部分即可" },
  { value: "FULL", label: "需要付清" },
  { value: "MINIMUM", label: "达到最低金额" },
];

export function SchoolAdmissionSettings({
  school,
  onClose,
  onUnauthorized,
}: {
  school: string;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const policy = useQuery({
    queryKey: ["school-admission-policy", school],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/schools/{school}/admission-policy", {
          params: { path: { school } },
          signal,
        }),
        "无法读取学校签约与收费规则",
      ),
  });
  return (
    <Modal
      open
      title="学校签约与收费规则"
      width={760}
      onCancel={onClose}
      footer={null}
    >
      {policy.error ? (
        <Alert
          type="error"
          title={errorMessage(policy.error, onUnauthorized)}
        />
      ) : null}
      {policy.isPending ? (
        <Typography.Text>正在读取规则…</Typography.Text>
      ) : null}
      {policy.data ? (
        <Tabs
          items={[
            {
              key: "policy",
              label: "签约与付款",
              children: (
                <PolicyForm
                  key={policy.data.version}
                  school={school}
                  policy={policy.data}
                  onSaved={() => void policy.refetch()}
                  onUnauthorized={onUnauthorized}
                />
              ),
            },
            ...(policy.data.canManage
              ? [
                  {
                    key: "contract",
                    label: "合同模板",
                    children: (
                      <TemplateForm
                        school={school}
                        kind="contract"
                        onUnauthorized={onUnauthorized}
                      />
                    ),
                  },
                  {
                    key: "receipt",
                    label: "收据模板",
                    children: (
                      <TemplateForm
                        school={school}
                        kind="receipt"
                        onUnauthorized={onUnauthorized}
                      />
                    ),
                  },
                ]
              : []),
          ]}
        />
      ) : null}
    </Modal>
  );
}

type Gate = components["schemas"]["PaymentGateRule"];
type Policy = components["schemas"]["AdmissionPolicyView"];
type FormValues = {
  depositBeforeSign: boolean;
  tuitionRequiresSigned: boolean;
  receiptRequiresReview: boolean;
  blockConsumedServiceFeeRefund: boolean;
  gates: Gate[];
};

function PolicyForm({
  school,
  policy,
  onSaved,
  onUnauthorized,
}: {
  school: string;
  policy: Policy;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<FormValues>();
  const values = Form.useWatch("gates", form);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const editable = !!policy.canManage;
  const initialValues: FormValues = {
    depositBeforeSign: !!policy.depositBeforeSign,
    tuitionRequiresSigned: !!policy.tuitionRequiresSigned,
    receiptRequiresReview: !!policy.receiptRequiresReview,
    blockConsumedServiceFeeRefund: !!policy.blockConsumedServiceFeeRefund,
    gates: ruleRows.map(
      ({ kind, stage }) =>
        policy.gates?.find(
          (rule) =>
            rule.classKind === kind.value && rule.checkpoint === stage.value,
        ) ?? { classKind: kind.value, checkpoint: stage.value, mode: "NONE" },
    ),
  };

  async function save(input: FormValues) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.PUT("/api/enrollment/schools/{school}/admission-policy", {
          params: { path: { school } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: policy.version,
            depositBeforeSign: input.depositBeforeSign,
            tuitionRequiresSigned: input.tuitionRequiresSigned,
            receiptRequiresReview: input.receiptRequiresReview,
            blockConsumedServiceFeeRefund: input.blockConsumedServiceFeeRefund,
            gates: ruleRows.map(({ kind, stage }, index) => {
              const rule = input.gates[index];
              return {
                classKind: kind.value,
                checkpoint: stage.value,
                mode: rule.mode,
                minimum:
                  rule.mode === "MINIMUM" ? String(rule.minimum) : undefined,
              };
            }),
          },
        }),
        "保存学校规则失败",
      );
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Form
      form={form}
      layout="vertical"
      disabled={!editable || busy}
      initialValues={initialValues}
      onFinish={(input) => void save(input)}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Space wrap size="large">
        <Form.Item
          name="depositBeforeSign"
          label="允许签约前收定金"
          valuePropName="checked"
        >
          <Switch />
        </Form.Item>
        <Form.Item
          name="blockConsumedServiceFeeRefund"
          label="有消费记录的服务费项目禁止继续退款"
          valuePropName="checked"
        >
          <Switch />
        </Form.Item>
        <Form.Item
          name="tuitionRequiresSigned"
          label="正式学费要求已签合同"
          valuePropName="checked"
        >
          <Switch />
        </Form.Item>
        <Form.Item
          name="receiptRequiresReview"
          label="正式收据需财务审核"
          valuePropName="checked"
        >
          <Switch />
        </Form.Item>
      </Space>
      {ruleRows.map(({ kind, stage }, index) => (
        <Space key={kind.value + stage.value} align="start" wrap>
          <Form.Item
            name={["gates", index, "mode"]}
            label={`${kind.label} · ${stage.label}`}
          >
            <Select style={{ minWidth: 170 }} options={modes} />
          </Form.Item>
          {(values?.[index]?.mode ?? initialValues.gates[index].mode) ===
          "MINIMUM" ? (
            <Form.Item
              name={["gates", index, "minimum"]}
              label="最低实付（元）"
              rules={[{ required: true }]}
            >
              <InputNumber stringMode min="0.01" precision={2} />
            </Form.Item>
          ) : null}
        </Space>
      ))}
      {editable ? (
        <Button type="primary" htmlType="submit" loading={busy}>
          保存学校规则
        </Button>
      ) : null}
    </Form>
  );
}

function TemplateForm({
  school,
  kind,
  onUnauthorized,
}: {
  school: string;
  kind: "contract" | "receipt";
  onUnauthorized: () => void;
}) {
  const isContract = kind === "contract";
  const path = isContract
    ? "/api/enrollment/schools/{school}/contract-template"
    : "/api/funds/schools/{school}/receipt-template";
  const query = useQuery({
    queryKey: ["commercial-template", school, kind],
    queryFn: async ({ signal }) => {
      const params = { path: { school } };
      if (isContract) {
        const data = checked(
          await api.GET("/api/enrollment/schools/{school}/contract-template", {
            params,
            signal,
          }),
          "无法读取合同模板",
        );
        return { ...data, text: data.terms };
      }
      const data = checked(
        await api.GET("/api/funds/schools/{school}/receipt-template", {
          params,
          signal,
        }),
        "无法读取收据模板",
      );
      return { ...data, text: data.footer };
    },
  });
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  async function publish(values: { title: string; text: string }) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const options = {
        params: { path: { school } },
        headers: { [token.headerName!]: token.token! },
      };
      const base = {
        title: values.title,
        expectedRevision: query.data?.revision ?? 0,
      };
      if (path === "/api/enrollment/schools/{school}/contract-template")
        checked(
          await api.PUT(path, {
            ...options,
            body: { ...base, terms: values.text },
          }),
          "发布合同模板失败",
        );
      else
        checked(
          await api.PUT(path, {
            ...options,
            body: { ...base, footer: values.text },
          }),
          "发布收据模板失败",
        );
      await query.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  if (query.error)
    return (
      <Alert type="error" title={errorMessage(query.error, onUnauthorized)} />
    );
  if (!query.data) return <Typography.Text>正在读取模板…</Typography.Text>;
  return (
    <Form
      key={query.data.revision}
      initialValues={query.data}
      layout="vertical"
      onFinish={(values) => void publish(values)}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Typography.Paragraph type="secondary">
        {query.data.revision
          ? `当前已发布第 ${query.data.revision} 版`
          : "尚未发布学校模板"}
      </Typography.Paragraph>
      <Form.Item name="title" label="打印标题" rules={[{ required: true }]}>
        <Input maxLength={120} />
      </Form.Item>
      <Form.Item
        name="text"
        label={isContract ? "学校确认的合同正文" : "收据说明"}
        rules={[{ required: isContract }]}
      >
        <Input.TextArea
          maxLength={isContract ? 16000 : 500}
          rows={isContract ? 8 : 3}
        />
      </Form.Item>
      <Button type="primary" htmlType="submit" loading={busy}>
        发布新版本
      </Button>
    </Form>
  );
}
