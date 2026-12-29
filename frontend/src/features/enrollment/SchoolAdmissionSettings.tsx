import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
  Divider,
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
import { newRequestId } from "../../shared/ids";
import { checked, errorMessage } from "../shared/commercial";
import { AttendanceCardTemplateWorkspace } from "./AttendanceCardTemplateWorkspace";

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
  const tenantPolicy = useQuery({
    queryKey: ["tenant-admission-policy"],
    enabled: !!policy.data?.canManageTenantDefaults,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/tenant/admission-policy", { signal }),
        "无法读取租户默认签约与收费规则",
      ),
  });
  const templates = useQuery({
    queryKey: ["school-contract-templates", school],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/schools/{school}/contract-templates", {
          params: { path: { school } },
          signal,
        }),
        "无法读取学校合同模板",
      ),
  });
  return (
    <Modal
      open
      title="学校签约与收费规则"
      width={940}
      onCancel={onClose}
      footer={null}
    >
      {policy.error ? (
        <Alert
          type="error"
          title={errorMessage(policy.error, onUnauthorized)}
        />
      ) : null}
      {templates.error ? (
        <Alert
          type="error"
          title={errorMessage(templates.error, onUnauthorized)}
        />
      ) : null}
      {tenantPolicy.error ? (
        <Alert
          type="error"
          title={errorMessage(tenantPolicy.error, onUnauthorized)}
        />
      ) : null}
      {policy.isPending && templates.isPending ? (
        <Typography.Text>正在读取规则…</Typography.Text>
      ) : null}
      {policy.data || templates.data ? (
        <Tabs
          defaultActiveKey={
            templates.data && !policy.data?.canManage ? "contract" : "policy"
          }
          items={[
            ...(policy.data
              ? [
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
                ]
              : []),
            ...(tenantPolicy.data
              ? [
                  {
                    key: "tenant-policy",
                    label: "租户默认",
                    children: (
                      <PolicyForm
                        key={`tenant-${tenantPolicy.data.version}`}
                        school={school}
                        policy={tenantPolicy.data}
                        tenantDefault
                        onSaved={() => {
                          void tenantPolicy.refetch();
                          void policy.refetch();
                        }}
                        onUnauthorized={onUnauthorized}
                      />
                    ),
                  },
                ]
              : []),
            ...(templates.data
              ? [
                  {
                    key: "contract",
                    label: "合同模板",
                    children: (
                      <ContractTemplateWorkspace
                        school={school}
                        catalog={templates.data}
                        onSaved={() => void templates.refetch()}
                        onUnauthorized={onUnauthorized}
                      />
                    ),
                  },
                ]
              : []),
            ...(templates.data
              ? [
                  {
                    key: "attendance-card",
                    label: "听课证模板",
                    children: (
                      <AttendanceCardTemplateWorkspace
                        school={school}
                        onSaved={() => void templates.refetch()}
                        onUnauthorized={onUnauthorized}
                      />
                    ),
                  },
                ]
              : []),
            ...(policy.data?.canManage
              ? [
                  {
                    key: "receipt",
                    label: "收据模板",
                    children: (
                      <ReceiptTemplateForm
                        school={school}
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
type PolicyVersion = components["schemas"]["AdmissionPolicyVersion"];
type PolicyImpact = components["schemas"]["AdmissionPolicyImpact"];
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
  tenantDefault = false,
  onSaved,
  onUnauthorized,
}: {
  school: string;
  policy: Policy;
  tenantDefault?: boolean;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<FormValues>();
  const values = Form.useWatch("gates", form);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [historyOpen, setHistoryOpen] = useState(false);
  const [search, setSearch] = useState("");
  const editable = tenantDefault
    ? !!policy.canManageTenantDefaults
    : !!policy.canManage;
  const history = useQuery({
    queryKey: [
      tenantDefault
        ? "tenant-admission-policy-history"
        : "school-admission-policy-history",
      school,
    ],
    enabled: editable,
    queryFn: async ({ signal }) => {
      if (tenantDefault)
        return checked(
          await api.GET("/api/enrollment/tenant/admission-policy/history", {
            signal,
          }),
          "无法读取租户规则历史",
        );
      return checked(
        await api.GET(
          "/api/enrollment/schools/{school}/admission-policy/history",
          {
            params: { path: { school } },
            signal,
          },
        ),
        "无法读取学校规则历史",
      );
    },
  });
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
  const matches = (text: string) =>
    !search.trim() ||
    text.toLocaleLowerCase().includes(search.trim().toLocaleLowerCase());

  async function save(input: FormValues) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const body = {
        expectedVersion: policy.version,
        depositBeforeSign: input.depositBeforeSign,
        tuitionRequiresSigned: input.tuitionRequiresSigned,
        receiptRequiresReview: input.receiptRequiresReview,
        blockConsumedServiceFeeRefund:
          tenantDefault ||
          input.blockConsumedServiceFeeRefund !==
            policy.blockConsumedServiceFeeRefund
            ? input.blockConsumedServiceFeeRefund
            : undefined,
        gates: ruleRows.map(({ kind, stage }, index) => {
          const rule = input.gates[index];
          return {
            classKind: kind.value,
            checkpoint: stage.value,
            mode: rule.mode,
            minimum: rule.mode === "MINIMUM" ? String(rule.minimum) : undefined,
          };
        }),
      };
      const preview = tenantDefault
        ? checked(
            await api.POST(
              "/api/enrollment/tenant/admission-policy/impact-preview",
              {
                headers: { [token.headerName!]: token.token! },
                body,
              },
            ),
            "无法预览租户默认规则影响",
          )
        : checked(
            await api.POST(
              "/api/enrollment/schools/{school}/admission-policy/impact-preview",
              {
                params: { path: { school } },
                headers: { [token.headerName!]: token.token! },
                body,
              },
            ),
            "无法预览学校规则影响",
          );
      const confirmed = await new Promise<boolean>((resolve) =>
        Modal.confirm({
          title: "确认配置影响后保存",
          okText: "确认保存",
          cancelText: "返回调整",
          content: <PolicyImpactSummary impact={preview} />,
          onOk: () => resolve(true),
          onCancel: () => resolve(false),
        }),
      );
      if (!confirmed) return;
      if (tenantDefault) {
        checked(
          await api.PUT("/api/enrollment/tenant/admission-policy", {
            headers: { [token.headerName!]: token.token! },
            body,
          }),
          "保存租户默认规则失败",
        );
      } else {
        checked(
          await api.PUT("/api/enrollment/schools/{school}/admission-policy", {
            params: { path: { school } },
            headers: { [token.headerName!]: token.token! },
            body,
          }),
          "保存学校规则失败",
        );
      }
      void history.refetch();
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
      {history.error ? (
        <Alert
          type="error"
          title={errorMessage(history.error, onUnauthorized)}
        />
      ) : null}
      <Alert
        type="info"
        showIcon
        title={
          tenantDefault
            ? `租户默认规则版本 ${policy.version}；权限：${editable ? "可维护租户内全部学校" : "只读"}；生效范围：未单独覆盖的学校`
            : `签约与付款：${policy.policySource}；付款门槛：${policy.paymentGateSource}；消费服务费退费：${policy.serviceFeeRefundSource}；权限：${editable ? "可维护当前学校" : "只读"}；生效范围：当前学校`
        }
        style={{ marginBottom: 16 }}
      />
      <Input.Search
        allowClear
        value={search}
        onChange={(event) => setSearch(event.target.value)}
        placeholder="搜索规则名称、业务作用或生效范围"
        style={{ marginBottom: 16, maxWidth: 420 }}
      />
      <Divider titlePlacement="start">签约与收款</Divider>
      <Space wrap size="large">
        {matches("允许签约前收定金 签约 报名 定金 范围 租户 学校") ? (
          <Form.Item
            name="depositBeforeSign"
            label="允许签约前收定金"
            valuePropName="checked"
            extra="默认允许；控制未签约报名能否收取定金，租户默认或单校覆盖。"
          >
            <Switch />
          </Form.Item>
        ) : null}
        {matches("正式学费要求已签合同 学费 合同 收款 范围 租户 学校") ? (
          <Form.Item
            name="tuitionRequiresSigned"
            label="正式学费要求已签合同"
            valuePropName="checked"
            extra="默认不要求；开启后正式学费收款和分配前检查签约状态。"
          >
            <Switch />
          </Form.Item>
        ) : null}
        {matches("正式收据需财务审核 收据 财务 审核 范围 租户 学校") ? (
          <Form.Item
            name="receiptRequiresReview"
            label="正式收据需财务审核"
            valuePropName="checked"
            extra="默认不要求；开启后收款仍可登记，正式收据需审核后开具。"
          >
            <Switch />
          </Form.Item>
        ) : null}
      </Space>
      {matches("服务费退款 消费 服务费 退款 范围 租户 学校") ? (
        <>
          <Divider titlePlacement="start">退款</Divider>
          <Form.Item
            name="blockConsumedServiceFeeRefund"
            label="有消费记录的服务费项目禁止继续退款"
            valuePropName="checked"
            extra="默认不禁止；开启后已产生课时消费的服务费项目不能继续退款。"
          >
            <Switch />
          </Form.Item>
        </>
      ) : null}
      {matches(
        "付款门槛 多人班 一对一 留班 预约 上课 最低金额 范围 租户 学校",
      ) ? (
        <>
          <Divider titlePlacement="start">付款门槛</Divider>
          <Typography.Paragraph type="secondary">
            默认不限；可按班型和留位、入班、开课阶段要求部分付款、付清或达到最低金额。
            仅对后续业务校验生效，修改权限为当前配置范围内的收费规则维护权限。
          </Typography.Paragraph>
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
        </>
      ) : null}
      {editable ? (
        <Space>
          <Button onClick={() => setHistoryOpen(true)}>版本历史</Button>
          <Button type="primary" htmlType="submit" loading={busy}>
            {tenantDefault ? "保存租户默认" : "保存学校规则"}
          </Button>
          {!tenantDefault &&
          (policy.policySource === "学校覆盖" ||
            policy.paymentGateSource === "学校覆盖" ||
            policy.serviceFeeRefundSource === "学校覆盖") ? (
            <Button loading={busy} onClick={() => void resetInheritance()}>
              恢复继承租户默认
            </Button>
          ) : null}
        </Space>
      ) : null}
      <Modal
        open={historyOpen}
        title={tenantDefault ? "租户默认规则版本历史" : "学校规则版本历史"}
        onCancel={() => setHistoryOpen(false)}
        footer={null}
      >
        <Typography.Paragraph>
          恢复会生成一个新版本；已生成的合同、收据及课时记录保留原有快照。
        </Typography.Paragraph>
        <Space direction="vertical" style={{ width: "100%" }}>
          {(history.data as PolicyVersion[] | undefined)?.map((version) => {
            if (!version.id) return null;
            return (
              <Space
                key={version.id}
                style={{ justifyContent: "space-between", width: "100%" }}
              >
                <Typography.Text>
                  v{version.version} ·{" "}
                  {versionActionLabel(version.action ?? "UNKNOWN")} ·{" "}
                  {version.occurredAt}
                </Typography.Text>
                <Button
                  disabled={version.version === policy.version}
                  loading={busy}
                  onClick={() => void restoreVersion(version.id!)}
                >
                  恢复为新版本
                </Button>
              </Space>
            );
          })}
          {!history.isPending && !history.data?.length ? (
            <Typography.Text type="secondary">
              暂无可恢复历史版本
            </Typography.Text>
          ) : null}
        </Space>
      </Modal>
    </Form>
  );

  async function restoreVersion(historyId: string) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      if (tenantDefault) {
        checked(
          await api.POST(
            "/api/enrollment/tenant/admission-policy/history/{historyId}/restore",
            {
              params: { path: { historyId } },
              headers: { [token.headerName!]: token.token! },
              body: { expectedVersion: policy.version },
            },
          ),
          "恢复租户规则失败",
        );
      } else {
        checked(
          await api.POST(
            "/api/enrollment/schools/{school}/admission-policy/history/{historyId}/restore",
            {
              params: { path: { school, historyId } },
              headers: { [token.headerName!]: token.token! },
              body: { expectedVersion: policy.version },
            },
          ),
          "恢复学校规则失败",
        );
      }
      setHistoryOpen(false);
      void history.refetch();
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function resetInheritance() {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.POST(
          "/api/enrollment/schools/{school}/admission-policy/inherit",
          {
            params: { path: { school } },
            headers: { [token.headerName!]: token.token! },
            body: { expectedVersion: policy.version },
          },
        ),
        "恢复租户默认失败",
      );
      void history.refetch();
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }
}

function PolicyImpactSummary({ impact }: { impact: PolicyImpact }) {
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Text>
        受影响学校：{impact.affectedSchools?.length ?? 0} 所
      </Typography.Text>
      <Typography.Text>
        变化配置：
        {impact.changedSettings?.length
          ? impact.changedSettings.join("、")
          : "无配置值变化"}
      </Typography.Text>
      {impact.affectedSchools?.length ? (
        <Typography.Text>
          {impact.affectedSchools.map((school) => school.name).join("、")}
        </Typography.Text>
      ) : null}
      <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
        {impact.effectBoundary}
      </Typography.Paragraph>
    </Space>
  );
}

function versionActionLabel(action: string) {
  switch (action) {
    case "SAVE":
      return "保存";
    case "INHERIT":
      return "恢复租户继承";
    case "RESTORE":
      return "恢复历史版本";
    case "MIGRATION_BASELINE":
      return "迁移前基线";
    default:
      return action;
  }
}

type ContractTemplateCatalog = components["schemas"]["ContractTemplateCatalog"];
type ContractTemplateFormValues = {
  name: string;
  title: string;
  terms: string;
  /** 打印版式：标准版 / 正式交付版 / 套打版（DEC-044 通用版式） */
  layout: string;
  allCampuses: boolean;
  campusIds: string[];
  allProducts: boolean;
  productIds: string[];
};
const LAYOUT_OPTIONS = [
  { value: "STANDARD", label: "标准版（A4 单页正文）" },
  { value: "FORMAL", label: "正式交付版（含金额合计与签署区）" },
  { value: "OVERLAY", label: "套打版（对应旧版套打纸）" },
];

function ContractTemplateWorkspace({
  school,
  catalog,
  onSaved,
  onUnauthorized,
}: {
  school: string;
  catalog: ContractTemplateCatalog;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [selectedId, setSelectedId] = useState<string>();
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [previewBusy, setPreviewBusy] = useState(false);
  const [previewUrl, setPreviewUrl] = useState<string>();
  const [previewEnrollmentId, setPreviewEnrollmentId] = useState<string>();
  const [partyNames, setPartyNames] = useState<Record<string, string>>({});
  const [savingPartyId, setSavingPartyId] = useState<string>();
  const newTemplateId = useRef<string | undefined>(undefined);
  const templates = catalog.templates ?? [];
  const selected = creating
    ? undefined
    : (templates.find((template) => template.templateId === selectedId) ??
      templates[0]);
  const currentId = selected?.templateId ?? (creating ? "new" : undefined);
  const [form] = Form.useForm<ContractTemplateFormValues>();
  const actualEnrollments = useQuery({
    queryKey: ["contract-template-preview-enrollments", school],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/enrollments", {
          params: { query: { schoolId: school, page: 0, size: 100 } },
          signal,
        }),
        "无法读取真实报名预览数据",
      ),
  });

  useEffect(() => {
    if (!previewUrl) return;
    return () => URL.revokeObjectURL(previewUrl);
  }, [previewUrl]);

  async function saveDraft(values: ContractTemplateFormValues) {
    if (!catalog.canEdit) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const templateId =
        selected?.templateId ?? (newTemplateId.current ??= newRequestId());
      // 版式随草稿一起保存：同一模板的不同版本可以分别采用标准/正式交付/套打版。
      const draft = {
        templateId,
        expectedRevision: selected?.revision ?? 0,
        name: values.name,
        title: values.title,
        terms: values.terms,
        layout: values.layout || "STANDARD",
        allCampuses: values.allCampuses,
        campusIds: values.allCampuses ? [] : values.campusIds,
        allProducts: values.allProducts,
        productIds: values.allProducts ? [] : values.productIds,
      };
      const saved = checked(
        await api.PUT(
          "/api/enrollment/schools/{school}/contract-templates/{templateId}/draft",
          {
            params: { path: { school, templateId } },
            headers: { [token.headerName!]: token.token! },
            body: draft,
          },
        ),
        "保存合同草稿失败",
      );
      setCreating(false);
      setSelectedId(saved.templateId);
      newTemplateId.current = undefined;
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function publishDraft() {
    if (
      !selected?.templateId ||
      selected.status !== "DRAFT" ||
      !catalog.canPublish
    )
      return;
    const templateId = selected.templateId;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.POST(
          "/api/enrollment/schools/{school}/contract-templates/{templateId}/publish",
          {
            params: { path: { school, templateId } },
            headers: { [token.headerName!]: token.token! },
            body: { expectedRevision: selected.revision },
          },
        ),
        "发布合同版本失败",
      );
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function preview() {
    if (!selected || !catalog.canPreview || !previewEnrollmentId) {
      setError("请选择模板版本和真实报名记录后预览。");
      return;
    }
    setPreviewBusy(true);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch(
        "/api/enrollment/schools/" +
          encodeURIComponent(school) +
          "/contract-templates/preview",
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({
            templateId: selected.templateId,
            revision: selected.revision,
            enrollmentId: previewEnrollmentId,
            enrollmentIds: [previewEnrollmentId],
          }),
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) {
        const problem = await response.json().catch(() => null);
        throw new Error(errorMessage(problem, onUnauthorized));
      }
      setPreviewUrl(URL.createObjectURL(await response.blob()));
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setPreviewBusy(false);
    }
  }

  async function updateSigningParty(
    unitId: string,
    expectedVersion: number,
    displayName: string | null,
  ) {
    if (unitId === school && !displayName?.trim()) {
      setError("学校默认签约主体不能为空。");
      return;
    }
    setSavingPartyId(unitId);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.PUT(
          "/api/enrollment/schools/{school}/contract-signing-parties/{unitId}",
          {
            params: { path: { school, unitId } },
            headers: { [token.headerName!]: token.token! },
            body: {
              expectedVersion,
              displayName: displayName ?? "",
              inheritSchool: displayName === null,
            },
          },
        ),
        "保存签约主体失败",
      );
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setSavingPartyId(undefined);
    }
  }

  const initialValues: ContractTemplateFormValues = {
    name: selected?.name ?? "",
    title: selected?.title ?? "",
    terms: selected?.terms ?? "",
    layout:
      (selected as unknown as { layout?: string } | undefined)?.layout ??
      "STANDARD",
    allCampuses: selected?.allCampuses ?? true,
    campusIds: selected?.campusIds ?? [],
    allProducts: selected?.allProducts ?? true,
    productIds: selected?.productIds ?? [],
  };

  return (
    <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
      {error ? <Alert type="error" title={error} /> : null}
      <Space wrap>
        <Select
          aria-label="合同模板"
          style={{ minWidth: 260 }}
          value={currentId === "new" ? undefined : currentId}
          placeholder="选择合同模板"
          options={templates.map((template) => ({
            value: template.templateId,
            label:
              template.name +
              " · " +
              (template.status === "DRAFT"
                ? "草稿"
                : "已发布 v" + template.revision),
          }))}
          onChange={(value) => {
            setCreating(false);
            setSelectedId(value);
          }}
        />
        {catalog.canEdit ? (
          <Button
            onClick={() => {
              setCreating(true);
              setSelectedId(undefined);
              setPreviewUrl(undefined);
            }}
          >
            新建合同模板
          </Button>
        ) : null}
      </Space>
      {currentId ? (
        <>
          <Form
            key={currentId + ":" + (selected?.revision ?? 0)}
            form={form}
            layout="vertical"
            initialValues={initialValues}
            disabled={!catalog.canEdit || busy}
            onFinish={(values) => void saveDraft(values)}
          >
            <Form.Item
              name="name"
              label="模板名称"
              rules={[{ required: true }]}
            >
              <Input maxLength={100} />
            </Form.Item>
            <Form.Item
              name="title"
              label="合同打印标题"
              rules={[{ required: true }]}
            >
              <Input maxLength={120} />
            </Form.Item>
            <Form.Item
              name="terms"
              label="合同正文"
              rules={[{ required: true }]}
            >
              <Input.TextArea maxLength={16000} rows={9} />
            </Form.Item>
            <Form.Item
              name="layout"
              label="打印版式"
              tooltip="正式交付版会补金额合计、有效期与签署区；套打版按旧套打纸留白，不追求像素级一致。"
            >
              <Select options={LAYOUT_OPTIONS} style={{ maxWidth: 320 }} />
            </Form.Item>
            <Typography.Paragraph type="secondary">
              可用变量：{"{{contract.number}}"}、{"{{contract.date}}"}、
              {"{{contract.totalAmount}}"}、{"{{contract.hours}}"}、
              {"{{contract.price}}"}、{"{{contract.serviceFee}}"}、
              {"{{contract.discount}}"}、{"{{contract.validUntil}}"}、
              {"{{contract.enrolledOn}}"}、{"{{contract.consultant}}"}、
              {"{{school.name}}"}、{"{{school.fullName}}"}、{"{{school.city}}"}
              、{"{{school.phone}}"}、{"{{campus.name}}"}、
              {"{{campus.address}}"}、{"{{campus.phone}}"}、
              {"{{campus.contactPhone}}"}、{"{{signingParty}}"}、
              {"{{student.name}}"}、{"{{student.no}}"}、{"{{enrollment.items}}"}
              。未知变量不能保存。
            </Typography.Paragraph>
            <Space wrap align="start">
              <Form.Item name="allCampuses" valuePropName="checked">
                <Checkbox>适用于全部校区</Checkbox>
              </Form.Item>
              <Form.Item noStyle shouldUpdate>
                {({ getFieldValue }) =>
                  getFieldValue("allCampuses") ? null : (
                    <Form.Item
                      name="campusIds"
                      label="适用校区"
                      rules={[{ required: true, type: "array", min: 1 }]}
                    >
                      <Select
                        mode="multiple"
                        style={{ minWidth: 280 }}
                        options={(catalog.campuses ?? []).map((campus) => ({
                          value: campus.id,
                          label: campus.name,
                        }))}
                      />
                    </Form.Item>
                  )
                }
              </Form.Item>
              <Form.Item name="allProducts" valuePropName="checked">
                <Checkbox>适用于全部产品</Checkbox>
              </Form.Item>
              <Form.Item noStyle shouldUpdate>
                {({ getFieldValue }) =>
                  getFieldValue("allProducts") ? null : (
                    <Form.Item
                      name="productIds"
                      label="适用产品"
                      rules={[{ required: true, type: "array", min: 1 }]}
                    >
                      <Select
                        mode="multiple"
                        style={{ minWidth: 280 }}
                        options={(catalog.products ?? []).map((product) => ({
                          value: product.id,
                          label: product.name,
                        }))}
                      />
                    </Form.Item>
                  )
                }
              </Form.Item>
            </Space>
            {catalog.canEdit ? (
              <Button type="primary" htmlType="submit" loading={busy}>
                保存草稿
              </Button>
            ) : null}
          </Form>
          {selected?.status === "DRAFT" && catalog.canPublish ? (
            <Button loading={busy} onClick={() => void publishDraft()}>
              发布此版本
            </Button>
          ) : null}
        </>
      ) : (
        <Typography.Text type="secondary">
          当前没有合同模板。创建模板后可单独保存草稿、预览和发布。
        </Typography.Text>
      )}
      {selected && catalog.canPreview ? (
        <>
          <Divider titlePlacement="start">使用真实报名数据预览</Divider>
          <Space wrap>
            <Select
              aria-label="预览报名"
              showSearch
              optionFilterProp="label"
              style={{ minWidth: 340 }}
              loading={actualEnrollments.isPending}
              value={previewEnrollmentId}
              placeholder="选择真实报名记录"
              options={(actualEnrollments.data?.items ?? []).map((item) => ({
                value: item.id,
                label:
                  item.studentName +
                  " · " +
                  item.productName +
                  " · " +
                  item.createdAt,
              }))}
              onChange={(value) => {
                setPreviewEnrollmentId(value);
                setPreviewUrl(undefined);
              }}
            />
            <Button loading={previewBusy} onClick={() => void preview()}>
              生成预览 PDF
            </Button>
          </Space>
          {actualEnrollments.error ? (
            <Alert
              type="error"
              title={errorMessage(actualEnrollments.error, onUnauthorized)}
            />
          ) : null}
          {previewUrl ? (
            <iframe
              title="真实报名数据合同预览"
              src={previewUrl}
              style={{ width: "100%", height: 480, border: "1px solid #ddd" }}
            />
          ) : null}
        </>
      ) : null}
      {catalog.canEdit ? (
        <>
          <Divider titlePlacement="start">学校与校区签约主体</Divider>
          {(catalog.signingParties ?? []).map((party) => {
            const unitId = party.unitId;
            const unitName = party.unitName;
            if (!unitId || !unitName) return null;
            const campus = unitId !== school;
            const value =
              partyNames[unitId] ??
              (party.inherited ? "" : (party.displayName ?? ""));
            return (
              <Space key={unitId} wrap>
                <Typography.Text style={{ minWidth: 120 }}>
                  {campus ? unitName : "学校默认主体"}
                </Typography.Text>
                <Input
                  aria-label={unitName + "签约主体名称"}
                  style={{ minWidth: 260 }}
                  value={value}
                  placeholder={
                    campus
                      ? "继承：" + (party.displayName ?? "学校主体")
                      : unitName
                  }
                  maxLength={160}
                  onChange={(event) =>
                    setPartyNames((current) => ({
                      ...current,
                      [unitId]: event.target.value,
                    }))
                  }
                />
                <Button
                  loading={savingPartyId === unitId}
                  onClick={() =>
                    void updateSigningParty(
                      unitId,
                      party.version ?? 0,
                      value.trim() || (campus ? null : ""),
                    )
                  }
                >
                  {campus && !value.trim() ? "继承学校主体" : "保存主体"}
                </Button>
              </Space>
            );
          })}
        </>
      ) : null}
    </Space>
  );
}

type ReceiptTemplateScope = Required<
  components["schemas"]["ReceiptTemplateScope"]
>;
type ReceiptTemplateCatalog = {
  school: ReceiptTemplateScope;
  campuses: ReceiptTemplateScope[];
};
type ReceiptTemplateFormValues = {
  title: string;
  contact: string;
  footer: string;
  inheritSchoolTemplate: boolean;
  inheritContractParty: boolean;
  signingParty: string;
};

function ReceiptTemplateForm({
  school,
  onUnauthorized,
}: {
  school: string;
  onUnauthorized: () => void;
}) {
  const query = useQuery({
    queryKey: ["commercial-template", school, "receipt"],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/funds/schools/{school}/receipt-templates", {
          params: { path: { school } },
          signal,
        }),
        "无法读取收据模板",
      ),
  });
  const [selectedUnitId, setSelectedUnitId] = useState(school);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [previewBusy, setPreviewBusy] = useState(false);
  const [previewUrl, setPreviewUrl] = useState<string>();
  const [form] = Form.useForm<ReceiptTemplateFormValues>();

  useEffect(() => {
    if (!previewUrl) return;
    return () => URL.revokeObjectURL(previewUrl);
  }, [previewUrl]);

  const catalog = query.data as ReceiptTemplateCatalog | undefined;
  const campuses = catalog?.campuses ?? [];
  const selected =
    selectedUnitId === school
      ? catalog?.school
      : campuses.find((campus) => campus.unitId === selectedUnitId);
  const isCampus = selected?.unitKind === "CAMPUS";
  const initialValues: ReceiptTemplateFormValues = {
    title: selected?.title ?? "收款收据",
    contact: selected?.contact ?? "",
    footer: selected?.footer ?? "",
    inheritSchoolTemplate: selected?.inheritSchoolTemplate ?? false,
    inheritContractParty: selected?.inheritContractParty ?? true,
    signingParty: selected?.signingParty ?? "",
  };

  async function publish(values: ReceiptTemplateFormValues) {
    if (!selected) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.PUT(
          "/api/funds/schools/{school}/receipt-templates/{unitId}",
          {
            params: { path: { school, unitId: selected.unitId } },
            headers: { [token.headerName!]: token.token! },
            body: {
              expectedRevision: selected.revision,
              title: values.title,
              contact: values.contact,
              footer: values.footer,
              inheritSchoolTemplate: isCampus && values.inheritSchoolTemplate,
              inheritContractParty: values.inheritContractParty,
              signingParty: values.signingParty,
            },
          },
        ),
        "发布收据模板失败",
      );
      await query.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function preview() {
    if (!selected) return;
    setPreviewBusy(true);
    setError("");
    try {
      const values = await form.validateFields();
      const token = await csrf();
      const response = await fetch(
        "/api/funds/schools/" +
          encodeURIComponent(school) +
          "/receipt-templates/" +
          encodeURIComponent(selected.unitId) +
          "/preview",
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify(values),
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) {
        const problem = await response.json().catch(() => null);
        throw new Error(errorMessage(problem, onUnauthorized));
      }
      setPreviewUrl(URL.createObjectURL(await response.blob()));
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setPreviewBusy(false);
    }
  }

  if (query.error)
    return (
      <Alert type="error" title={errorMessage(query.error, onUnauthorized)} />
    );
  if (!catalog || !selected)
    return <Typography.Text>正在读取收据模板…</Typography.Text>;

  return (
    <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
      {error ? <Alert type="error" title={error} /> : null}
      <Select
        aria-label="收据适用范围"
        style={{ minWidth: 280 }}
        value={selectedUnitId}
        options={[
          { value: school, label: catalog.school.unitName + "（默认）" },
          ...campuses.map((campus) => ({
            value: campus.unitId,
            label:
              campus.unitName +
              (campus.revision ? "（校区覆盖）" : "（继承默认）"),
          })),
        ]}
        onChange={(value) => {
          setSelectedUnitId(value);
          setPreviewUrl(undefined);
          setError("");
          const next =
            value === school
              ? catalog.school
              : campuses.find((campus) => campus.unitId === value);
          if (next)
            form.setFieldsValue({
              title: next.title,
              contact: next.contact,
              footer: next.footer,
              inheritSchoolTemplate: next.inheritSchoolTemplate,
              inheritContractParty: next.inheritContractParty,
              signingParty: next.signingParty ?? "",
            });
        }}
      />
      <Form
        name="receiptTemplate"
        key={selected.unitId + ":" + selected.revision}
        form={form}
        layout="vertical"
        initialValues={initialValues}
        onFinish={(values) => void publish(values)}
      >
        <Typography.Paragraph type="secondary">
          {selected.revision
            ? "当前已发布第 " + selected.revision + " 版"
            : isCampus
              ? "尚无校区版本，当前继承学校默认模板"
              : "尚未发布学校模板，开具时使用系统标准标题"}
        </Typography.Paragraph>
        {isCampus ? (
          <Form.Item name="inheritSchoolTemplate" valuePropName="checked">
            <Checkbox>沿用学校默认版式与内容</Checkbox>
          </Form.Item>
        ) : null}
        <Form.Item noStyle shouldUpdate>
          {({ getFieldValue }) => {
            const inherited =
              isCampus && getFieldValue("inheritSchoolTemplate");
            return (
              <>
                <Form.Item
                  name="title"
                  label="打印标题"
                  rules={[{ required: true }]}
                >
                  <Input maxLength={120} disabled={inherited} />
                </Form.Item>
                <Form.Item name="contact" label="联系方式">
                  <Input maxLength={300} disabled={inherited} />
                </Form.Item>
                <Form.Item name="footer" label="收据说明">
                  <Input.TextArea
                    maxLength={500}
                    rows={3}
                    disabled={inherited}
                  />
                </Form.Item>
                <Form.Item name="inheritContractParty" valuePropName="checked">
                  <Checkbox disabled={inherited}>
                    收款主体沿用当前学校/校区合同签约主体
                  </Checkbox>
                </Form.Item>
                {getFieldValue("inheritContractParty") ? null : (
                  <Form.Item
                    name="signingParty"
                    label="收款主体"
                    rules={[{ required: true }]}
                  >
                    <Input maxLength={160} disabled={inherited} />
                  </Form.Item>
                )}
              </>
            );
          }}
        </Form.Item>
        <Space wrap>
          <Button type="primary" htmlType="submit" loading={busy}>
            发布新版本
          </Button>
          <Button loading={previewBusy} onClick={() => void preview()}>
            预览 PDF
          </Button>
        </Space>
      </Form>
      {previewUrl ? (
        <iframe
          title="收据模板预览"
          src={previewUrl}
          style={{ width: "100%", height: 420, border: "1px solid #ddd" }}
        />
      ) : null}
    </Space>
  );
}
