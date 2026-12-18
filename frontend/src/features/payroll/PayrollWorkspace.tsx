import { QueryContent } from "../../shared/ui/Page";
import { financeAmount } from "../finance/financeDisplay";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { ColumnsType } from "antd/es/table";
import {
  Alert,
  AutoComplete,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { useSession } from "../../app/session";
import {
  Page,
  PageHeader,
  PageState,
  Panel,
  StatStrip,
  StatusTag,
  Toolbar,
} from "../../shared/ui/Page";
import {
  amountStatusLabel,
  confirmPayroll,
  createPayRule,
  currentPeriod,
  generatePayroll,
  listClassModels,
  listPayRules,
  listPayrolls,
  listTeachers,
  problemMessage,
  ruleScopeLabel,
  runStatusLabel,
  sourceTypeLabel,
  teachingCapabilities,
  updatePayRule,
  type PayRuleView,
  type PayrollRunView,
} from "./payrollClient";

type RuleValues = {
  teacherId?: string;
  classModelCode?: string;
  lessonRate: number;
  activityRate: number;
  effectiveFrom: string;
};

function statusTone(status: string) {
  if (status === "CONFIRMED") return "ok" as const;
  if (status === "DRAFT") return "warn" as const;
  return "neutral" as const;
}

function rateText(value: number | null | undefined) {
  if (value === null || value === undefined || Number.isNaN(value))
    return "0.00";
  return Number(value).toFixed(2);
}

/**
 * 教师课酬：按月份生成课酬单、确认结算，并维护分层计酬规则。
 *
 * 规则优先级为 教师 + 班型 > 教师 > 班型 > 全校默认；没有命中规则的行不阻断生成，
 * 金额记 0 并标“未配置规则”，需要先补规则再重新生成草稿。
 */
export function PayrollWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const { permissions } = useSession();
  const canRead = !!permissions?.grantedActions?.includes("PAYROLL_READ");
  const canMaintain =
    !!permissions?.grantedActions?.includes("PAYROLL_MAINTAIN");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [period, setPeriod] = useState(() => currentPeriod());
  const [selectedRunId, setSelectedRunId] = useState<string>();
  const [notice, setNotice] = useState("");
  const [formError, setFormError] = useState("");
  const [saving, setSaving] = useState(false);
  const [ruleOpen, setRuleOpen] = useState(false);
  const [editingRule, setEditingRule] = useState<PayRuleView | null>(null);
  const [ruleError, setRuleError] = useState("");
  const [form] = Form.useForm<RuleValues>();

  const capabilities = useQuery({
    queryKey: ["teaching-capabilities"],
    queryFn: async () => {
      try {
        return await teachingCapabilities();
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
    retry: false,
  });

  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;

  const payrolls = useQuery({
    queryKey: ["payrolls", current, period],
    enabled: Boolean(current) && Boolean(period) && canRead,
    retry: false,
    queryFn: async () => {
      try {
        return await listPayrolls(current!, period);
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const runs = payrolls.isSuccess ? payrolls.data : [];
  const selectedRun =
    runs.find((run) => run.id === selectedRunId) ?? runs[0] ?? null;

  const rules = useQuery({
    queryKey: ["pay-rules", current],
    enabled: Boolean(current) && canRead,
    retry: false,
    queryFn: async () => {
      try {
        return await listPayRules(current!);
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const teachers = useQuery({
    queryKey: ["teaching-teachers", current],
    enabled: !!current && ruleOpen && canMaintain,
    retry: false,
    queryFn: () => listTeachers(current!),
  });

  const classModels = useQuery({
    queryKey: ["product-class-models", current],
    enabled:
      !!current &&
      ruleOpen &&
      canMaintain &&
      !!permissions?.grantedActions?.includes("PRODUCT_READ"),
    retry: false,
    queryFn: () => listClassModels(current!),
  });

  function reloadRuns() {
    void queryClient.invalidateQueries({ queryKey: ["payrolls"] });
  }

  function reloadRules() {
    void queryClient.invalidateQueries({ queryKey: ["pay-rules"] });
  }

  async function generate() {
    if (!current || !period) return;
    setSaving(true);
    setNotice("");
    setFormError("");
    try {
      await generatePayroll(current, period, newRequestId());
      setNotice(
        period +
          " 的课酬单已生成。未配置规则的明细金额为 0，补规则后可重新生成草稿。",
      );
      reloadRuns();
    } catch (error) {
      setFormError(problemMessage(error));
    } finally {
      setSaving(false);
    }
  }

  async function confirmRun() {
    if (!selectedRun) return;
    setSaving(true);
    setNotice("");
    setFormError("");
    try {
      await confirmPayroll(selectedRun.id);
      setNotice("课酬单已确认并锁定，不能再重新生成。");
      reloadRuns();
    } catch (error) {
      setFormError(problemMessage(error));
    } finally {
      setSaving(false);
    }
  }

  function openRule(rule?: PayRuleView) {
    setRuleError("");
    setEditingRule(rule ?? null);
    form.resetFields();
    form.setFieldsValue({
      teacherId: rule?.teacherId ?? undefined,
      classModelCode: rule?.classModelCode ?? undefined,
      lessonRate: Number(rule?.lessonRate ?? "0"),
      activityRate: Number(rule?.activityRate ?? "0"),
      effectiveFrom:
        rule?.effectiveFrom ?? new Date().toISOString().slice(0, 10),
    });
    setRuleOpen(true);
  }

  async function submitRule() {
    if (!current) return;
    setRuleError("");
    let values: RuleValues;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    const body = {
      schoolId: current,
      teacherId: values.teacherId ?? null,
      classModelCode: values.classModelCode?.trim() || null,
      lessonRate: rateText(values.lessonRate),
      activityRate: rateText(values.activityRate),
      effectiveFrom: values.effectiveFrom,
      requestId: editingRule ? undefined : newRequestId(),
      expectedVersion: editingRule?.version,
    };
    setSaving(true);
    try {
      if (editingRule) await updatePayRule(editingRule.id, body);
      else await createPayRule(body);
      setRuleOpen(false);
      setEditingRule(null);
      setNotice(
        editingRule
          ? "计酬规则已更新；已生成的草稿课酬单不受影响，需要时重新生成。"
          : "计酬规则已新增，对之后生成的课酬单生效。",
      );
      reloadRules();
    } catch (error) {
      setRuleError(problemMessage(error));
    } finally {
      setSaving(false);
    }
  }

  if (!canRead)
    return (
      <PageState
        title="教师课酬"
        description="按月份生成课酬单并确认结算。"
        stateTitle="当前账号没有课酬查阅权限"
        stateHint="课酬名单涉及薪资，需要 PAYROLL_READ。教师本人请从“我的课酬”查看自己的课酬。"
      />
    );

  if (capabilities.error)
    return (
      <PageState
        title="教师课酬"
        description="按月份生成课酬单并确认结算。"
        stateTitle="无法读取教务权限"
        stateHint={problemMessage(capabilities.error)}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState title="教师课酬" description="正在读取学校范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="教师课酬"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先给账号分配教务学校范围，课酬单才可用。"
      />
    );

  const runColumns: ColumnsType<PayrollRunView> = [
    { title: "月份", dataIndex: "period", width: 100 },
    {
      title: "状态",
      dataIndex: "status",
      width: 100,
      render: (value: string) => (
        <StatusTag tone={statusTone(value)}>{runStatusLabel(value)}</StatusTag>
      ),
    },
    {
      title: "课酬合计",
      dataIndex: "totalAmount",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 130,
    },
    { title: "明细条数", dataIndex: "itemCount", align: "right", width: 100 },
    {
      title: "未配置规则",
      dataIndex: "noRuleCount",
      align: "right",
      width: 110,
      render: (value: number) =>
        value > 0 ? <StatusTag tone="warn">{value} 条</StatusTag> : "0",
    },
    {
      title: "生成时间",
      dataIndex: "generatedAt",
      width: 160,
      render: (value: string) => value.slice(0, 16).replace("T", " "),
    },
    {
      title: "确认时间",
      dataIndex: "confirmedAt",
      width: 160,
      render: (value: string | null) =>
        value ? value.slice(0, 16).replace("T", " ") : "—",
    },
    {
      title: "操作",
      width: 90,
      render: (_, row) => (
        <Button
          type="link"
          size="small"
          onClick={() => setSelectedRunId(row.id)}
        >
          查看明细
        </Button>
      ),
    },
  ];

  const itemColumns: ColumnsType<PayrollRunView["items"][number]> = [
    { title: "教师", dataIndex: "teacherName" },
    {
      title: "来源",
      dataIndex: "sourceType",
      width: 100,
      render: (value: string) => sourceTypeLabel(value),
    },
    { title: "发生日期", dataIndex: "occurredOn", width: 112 },
    { title: "课时", dataIndex: "hours", align: "right", width: 90 },
    {
      title: "费率",
      dataIndex: "rate",
      align: "right",
      width: 100,
      className: "ts-numeric",
    },
    {
      title: "金额",
      dataIndex: "amount",
      render: financeAmount,
      align: "right",
      width: 120,
      className: "ts-numeric",
    },
    {
      title: "计酬状态",
      dataIndex: "amountStatus",
      width: 120,
      render: (value: string) => (
        <StatusTag tone={value === "NO_RULE" ? "warn" : "ok"}>
          {amountStatusLabel(value)}
        </StatusTag>
      ),
    },
  ];

  const ruleColumns: ColumnsType<PayRuleView> = [
    {
      title: "作用域",
      key: "scope",
      render: (_, row) => ruleScopeLabel(row),
    },
    {
      title: "课次费率（元/课时）",
      dataIndex: "lessonRate",
      align: "right",
      width: 160,
      className: "ts-numeric",
    },
    {
      title: "活动费率（元/课时）",
      dataIndex: "activityRate",
      align: "right",
      width: 160,
      className: "ts-numeric",
    },
    { title: "生效日期", dataIndex: "effectiveFrom", width: 112 },
    {
      title: "创建人",
      dataIndex: "createdByLogin",
      width: 120,
      render: (value: string | null) => value || "—",
    },
    {
      title: "操作",
      width: 90,
      render: (_, row) =>
        canMaintain ? (
          <Button type="link" size="small" onClick={() => openRule(row)}>
            编辑
          </Button>
        ) : (
          "—"
        ),
    },
  ];

  const teacherOptions = (teachers.data ?? []).map((item) => ({
    value: item.id,
    label: item.name,
  }));
  const modelOptions = (classModels.data ?? [])
    .filter((item) => item.active)
    .map((item) => ({
      value: item.code,
      label: `${item.name}（${item.code}）`,
    }));

  return (
    <Page>
      <PageHeader
        title="教师课酬"
        description="按月份生成课酬单并确认结算。计酬规则优先级：教师 + 班型 > 教师 > 班型 > 全校默认；未命中规则的明细记 0 并标记，不阻断生成。"
        actions={
          <Space>
            <Button
              onClick={() => {
                reloadRuns();
                reloadRules();
              }}
              loading={payrolls.isFetching}
            >
              刷新
            </Button>
            {canMaintain ? (
              <Popconfirm
                title="生成课酬单"
                description={
                  <>
                    {schools.find((item) => item.id === current)?.name} ·{" "}
                    {period}，生成将覆盖该月草稿，已确认的课酬单不能重新生成。
                  </>
                }
                okText="生成"
                cancelText="取消"
                onConfirm={() => void generate()}
                disabled={saving || !current || !period}
              >
                <Button
                  type="primary"
                  loading={saving}
                  disabled={
                    !current ||
                    !period ||
                    !payrolls.isSuccess ||
                    payrolls.isFetching ||
                    selectedRun?.status === "CONFIRMED"
                  }
                >
                  生成课酬单
                </Button>
              </Popconfirm>
            ) : null}
          </Space>
        }
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 200 }}
            value={current}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => {
              setSchoolId(value);
              setSelectedRunId(undefined);
            }}
          />
        )}
        <Input
          aria-label="课酬月份"
          type="month"
          style={{ width: 160 }}
          value={period}
          onChange={(event) => {
            setNotice("");
            setFormError("");
            setPeriod(event.target.value);
            setSelectedRunId(undefined);
          }}
        />
      </Toolbar>
      {notice ? <Alert type="success" showIcon title={notice} /> : null}
      {formError ? <Alert type="error" showIcon title={formError} /> : null}
      <QueryContent
        embedded
        errorTitle="课酬单读取失败"
        error={payrolls.error}
        loading={payrolls.isLoading}
        onRetry={() => void payrolls.refetch()}
        invalid={period ? undefined : "请选择课酬月份"}
      >
        {" "}
        <StatStrip
          items={[
            {
              label: "课酬合计",
              value: financeAmount(selectedRun?.totalAmount),
              detail: selectedRun ? selectedRun.period : "未生成",
            },
            {
              label: "明细条数",
              value: selectedRun?.itemCount ?? "—",
              detail: "课次与教学活动合计",
            },
            {
              label: "未配置规则",
              value: selectedRun?.noRuleCount ?? "—",
              detail: "金额记 0，需补规则",
            },
            {
              label: "课酬单状态",
              value: selectedRun
                ? runStatusLabel(selectedRun.status)
                : "未生成",
              detail: !selectedRun
                ? "尚未生成"
                : selectedRun.status === "CONFIRMED"
                  ? "已锁定"
                  : "可重算",
            },
          ]}
        />
        <Panel
          head={`课酬单 · ${period}`}
          ariaLabel="课酬单列表"
          headEnd={
            selectedRun?.status === "DRAFT" && canMaintain ? (
              <Popconfirm
                title="确认这张课酬单"
                description={
                  <>
                    {schools.find((item) => item.id === current)?.name} ·{" "}
                    {selectedRun.period}，合计 ¥
                    {financeAmount(selectedRun.totalAmount)}，未配置规则{" "}
                    {selectedRun.noRuleCount} 条。确认后金额锁定，不能重新生成。
                  </>
                }
                okText="确认"
                cancelText="取消"
                onConfirm={() => void confirmRun()}
                disabled={saving}
              >
                <Button type="primary" size="small" loading={saving}>
                  确认课酬单
                </Button>
              </Popconfirm>
            ) : null
          }
        >
          <Table
            rowKey={(row) => row.id}
            size="small"
            loading={payrolls.isFetching}
            dataSource={runs}
            pagination={false}
            scroll={{ x: 900 }}
            columns={runColumns}
            locale={{ emptyText: "本月还没有课酬单，生成后即可查看明细。" }}
          />
        </Panel>
        <Panel
          head={
            <Space>
              <span>课酬明细</span>
              <Typography.Text type="secondary">
                {selectedRun
                  ? `${selectedRun.period} · ${runStatusLabel(selectedRun.status)}`
                  : "选择课酬单后查看"}
              </Typography.Text>
            </Space>
          }
          ariaLabel="课酬明细"
        >
          <Table
            rowKey={(row) => row.id}
            size="small"
            loading={payrolls.isFetching}
            dataSource={selectedRun?.items ?? []}
            pagination={false}
            scroll={{ x: 860 }}
            columns={itemColumns}
            locale={{ emptyText: "这张课酬单没有明细。" }}
          />
        </Panel>
      </QueryContent>{" "}
      <Panel
        head="计酬规则"
        ariaLabel="计酬规则"
        headEnd={
          canMaintain ? (
            <Button size="small" onClick={() => openRule()}>
              新增规则
            </Button>
          ) : null
        }
      >
        <QueryContent
          embedded
          errorTitle="计酬规则读取失败"
          error={rules.error}
          loading={rules.isLoading}
          onRetry={() => void rules.refetch()}
        >
          {" "}
          <Table
            rowKey={(row) => row.id}
            size="small"
            loading={rules.isFetching}
            dataSource={rules.data ?? []}
            pagination={false}
            scroll={{ x: 840 }}
            columns={ruleColumns}
            locale={{
              emptyText:
                "还没有计酬规则；没有规则时生成的明细金额为 0 并标记“未配置规则”。",
            }}
          />
        </QueryContent>{" "}
      </Panel>
      <Modal
        keyboard={!saving}
        closable={!saving}
        mask={{ closable: !saving }}
        cancelButtonProps={{ disabled: saving }}
        title={editingRule ? "编辑计酬规则" : "新增计酬规则"}
        open={ruleOpen}
        onCancel={() => {
          setRuleOpen(false);
          setEditingRule(null);
        }}
        onOk={() => void submitRule()}
        okText={editingRule ? "保存" : "新增"}
        cancelText="取消"
        confirmLoading={saving}
        destroyOnHidden
      >
        {teachers.error && (
          <Alert
            title="教师选项加载失败"
            type="warning"
            action={
              <Button onClick={() => void teachers.refetch()}>重试</Button>
            }
          />
        )}
        {classModels.error && (
          <Alert
            title="班型选项加载失败"
            type="warning"
            action={
              <Button onClick={() => void classModels.refetch()}>重试</Button>
            }
          />
        )}
        {ruleError ? (
          <Alert
            type="error"
            showIcon
            title={ruleError}
            style={{ marginBottom: 12 }}
          />
        ) : null}
        <Form<RuleValues> form={form} layout="vertical">
          <Form.Item
            name="teacherId"
            label="教师"
            extra="留空表示不限教师。教师 + 班型同时填写时优先级最高。"
          >
            <Select
              allowClear
              showSearch
              optionFilterProp="label"
              placeholder="不限教师"
              options={teacherOptions}
            />
          </Form.Item>
          <Form.Item
            name="classModelCode"
            label="班型码"
            extra="留空表示不限班型；可填班型目录里的 code，也可直接输入。"
          >
            <AutoComplete
              allowClear
              placeholder="不限班型，如 VIP"
              options={modelOptions}
            />
          </Form.Item>
          <Form.Item
            name="lessonRate"
            label="课次费率（元/课时）"
            rules={[{ required: true, message: "请填写课次费率" }]}
          >
            <InputNumber
              min={0}
              precision={2}
              step={10}
              style={{ width: "100%" }}
            />
          </Form.Item>
          <Form.Item
            name="activityRate"
            label="活动费率（元/课时）"
            rules={[{ required: true, message: "请填写活动费率" }]}
          >
            <InputNumber
              min={0}
              precision={2}
              step={10}
              style={{ width: "100%" }}
            />
          </Form.Item>
          <Form.Item
            name="effectiveFrom"
            label="生效日期"
            extra="同一作用域取生效日期最新的一条规则；课酬按发生月份最后一天取有效版本。"
            rules={[{ required: true, message: "请选择生效日期" }]}
          >
            <Input type="date" disabled={!!editingRule} />
          </Form.Item>
        </Form>
      </Modal>
    </Page>
  );
}
