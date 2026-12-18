import { financeAmount } from "../finance/financeDisplay";
import { FinanceDateRange } from "../finance/FinanceDateRange";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { ColumnsType } from "antd/es/table";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Segmented,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { downloadCsv, SessionExpired } from "../../shared/http";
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
  AdvisorProblem,
  advisorExportUrl,
  advisorReport,
  advisorSchools,
  basisLabel,
  commissionRules,
  createCommissionRule,
  groupByLabel,
  groupName,
  monthRange,
  percentText,
  problemMessage,
  updateCommissionRule,
  type AdvisorRow,
  type CommissionRuleView,
  type SaveCommissionRuleBody,
} from "./advisorClient";

type RuleValues = { rate: number; basis: string; effectiveFrom: string };

/**
 * 顾问业绩对账：按顾问或校区汇总报名、实收、退费、净实收与提成。
 *
 * 提成口径由学校的提成规则决定：默认按净实收（确认收款 − 已确认退款），
 * 也可按报名金额。没有规则的学校仍能核对业绩，提成显示 0 并标“未配置规则”。
 */
export function AdvisorPerformancePage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const { permissions } = useSession();
  const granted = (action: string) =>
    !!permissions?.grantedActions?.includes(action);
  const canRead = granted("REPORT_READ") || granted("ENROLLMENT_READ");
  const canExport = granted("REPORT_EXPORT");
  const canMaintainRule = granted("COMMISSION_RULE_MAINTAIN");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);
  const [groupBy, setGroupBy] = useState("CONSULTANT");
  const [notice, setNotice] = useState("");
  const [formError, setFormError] = useState("");
  const [saving, setSaving] = useState(false);
  const [exporting, setExporting] = useState(false);
  const [ruleOpen, setRuleOpen] = useState(false);
  const [ruleError, setRuleError] = useState("");
  const [form] = Form.useForm<RuleValues>();

  const schools = useQuery({
    queryKey: ["advisor-schools"],
    enabled: canRead,
    retry: false,
    queryFn: async () => {
      try {
        return await advisorSchools();
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const options = schools.data ?? [];
  const current = schoolId ?? options[0]?.id;
  const rangeValid = !!range.from && !!range.to && range.from <= range.to;

  const report = useQuery({
    queryKey: ["advisor-performance", current, range.from, range.to, groupBy],
    enabled: Boolean(current) && rangeValid,
    retry: false,
    queryFn: async () => {
      try {
        return await advisorReport({
          schoolId: current!,
          from: range.from,
          to: range.to,
          groupBy,
        });
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const rules = useQuery({
    queryKey: ["commission-rules", current],
    enabled: Boolean(current) && canMaintainRule,
    retry: false,
    queryFn: async () => {
      try {
        return await commissionRules(current!);
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const currentRule = rules.isSuccess ? rules.data?.[0] : undefined;
  const data = report.data;

  function reload() {
    setNotice("");
    setFormError("");
    void queryClient.invalidateQueries({ queryKey: ["advisor-performance"] });
    void queryClient.invalidateQueries({ queryKey: ["commission-rules"] });
  }

  async function exportCsv() {
    if (!current || !rangeValid) return;
    setExporting(true);
    setNotice("");
    try {
      const ok = await downloadCsv(
        advisorExportUrl({
          schoolId: current,
          from: range.from,
          to: range.to,
          groupBy,
        }),
        `顾问业绩-${range.from}-${range.to}.csv`,
      );
      if (ok) setNotice("导出完成，口径与当前筛选一致，并已写入查询审计留痕。");
    } finally {
      setExporting(false);
    }
  }

  function openRule(rule?: CommissionRuleView) {
    if (!current) return;
    setRuleError("");
    form.resetFields();
    form.setFieldsValue({
      rate: rule ? Number(rule.rate) * 100 : 10,
      basis: rule?.basis ?? "COLLECTED",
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
    const body: SaveCommissionRuleBody = {
      schoolId: current,
      // 页面按百分比填写，后端存 0~1 的小数，保留四位。
      rate: (Number(values.rate) / 100).toFixed(4),
      basis: values.basis,
      effectiveFrom: values.effectiveFrom,
      requestId: currentRule ? undefined : newRequestId(),
      expectedVersion: currentRule?.version,
    };
    setSaving(true);
    try {
      if (currentRule) await updateCommissionRule(currentRule.id, body);
      else await createCommissionRule(body);
      setRuleOpen(false);
      setNotice(
        currentRule
          ? "提成规则已更新；重新查询后报表按新规则计算提成。"
          : "提成规则已新增；重新查询后报表显示提成。",
      );
      reload();
    } catch (error) {
      setRuleError(problemMessage(error));
    } finally {
      setSaving(false);
    }
  }

  if (
    !canRead ||
    (report.error instanceof AdvisorProblem && report.error.status === 403)
  )
    return (
      <PageState
        title="顾问业绩对账"
        description="按顾问或校区核对报名、实收、退费、净实收与提成。"
        stateTitle="当前账号没有顾问业绩查看权限"
        stateHint="请确认当前学校的报表查看权限，或核对本人顾问档案的账号绑定。"
        action={<Button href="/permissions">查看我的权限</Button>}
      />
    );

  if (schools.error)
    return (
      <PageState
        title="顾问业绩对账"
        description="按顾问或校区核对报名、实收、退费、净实收与提成。"
        stateTitle="无法读取学校范围"
        stateHint={problemMessage(schools.error)}
        action={<Button onClick={() => void schools.refetch()}>重试</Button>}
      />
    );
  if (schools.isPending)
    return (
      <PageState
        title="顾问业绩对账"
        description="正在读取学校范围。"
        loading
      />
    );
  if (options.length === 0)
    return (
      <PageState
        title="顾问业绩对账"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先给账号分配学校范围，顾问业绩才可用。"
      />
    );

  const columns: ColumnsType<AdvisorRow> = [
    {
      title: groupBy === "CAMPUS" ? "校区" : "顾问",
      key: "name",
      render: (_, row) => groupName(row),
    },
    { title: "报名数", dataIndex: "enrollments", align: "right", width: 90 },
    {
      title: "报名金额",
      dataIndex: "enrollAmount",
      render: financeAmount,
      align: "right",
      width: 120,
      className: "ts-numeric",
    },
    {
      title: "实收",
      dataIndex: "collected",
      render: financeAmount,
      align: "right",
      width: 120,
      className: "ts-numeric",
    },
    {
      title: "退费",
      dataIndex: "refunded",
      render: financeAmount,
      align: "right",
      width: 110,
      className: "ts-numeric",
    },
    {
      title: "净实收",
      dataIndex: "netCollected",
      render: financeAmount,
      align: "right",
      width: 120,
      className: "ts-numeric",
    },
    {
      title: "提成比例",
      dataIndex: "commissionRate",
      align: "right",
      width: 110,
      render: (value: string | null) => percentText(value),
    },
    {
      title: "提成",
      dataIndex: "commission",
      render: financeAmount,
      align: "right",
      width: 120,
      className: "ts-numeric",
    },
    {
      title: "状态",
      dataIndex: "noRule",
      width: 120,
      render: (value: boolean) =>
        value ? (
          <StatusTag tone="warn">未配置规则</StatusTag>
        ) : (
          <StatusTag tone="ok">已计提成</StatusTag>
        ),
    },
  ];

  return (
    <Page>
      <PageHeader
        title="顾问业绩对账"
        description="按顾问或校区核对报名、实收、退费、净实收与提成。实收取确认收款（未分配按意向报名归属），退费取已确认退款，净实收 = 实收 − 退费。"
        actions={
          <Space>
            <Button
              disabled={!rangeValid}
              onClick={reload}
              loading={report.isFetching}
            >
              刷新
            </Button>
            {canExport ? (
              <Button
                onClick={() => void exportCsv()}
                loading={exporting}
                disabled={
                  !current ||
                  !rangeValid ||
                  !report.isSuccess ||
                  report.isFetching
                }
              >
                导出 CSV
              </Button>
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
            options={options.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => setSchoolId(value)}
          />
        )}
        <FinanceDateRange
          range={range}
          onChange={(next) => {
            setNotice("");
            setRange(next);
          }}
        />
        <Segmented
          aria-label="分组方式"
          value={groupBy}
          options={[
            { value: "CONSULTANT", label: "按顾问" },
            { value: "CAMPUS", label: "按校区" },
          ]}
          onChange={(value) => setGroupBy(String(value))}
        />
      </Toolbar>
      {!rangeValid ? (
        <Alert type="warning" showIcon title="请选择有效的起止日期。" />
      ) : null}
      {notice ? <Alert type="success" showIcon title={notice} /> : null}
      {formError ? <Alert type="error" showIcon title={formError} /> : null}
      {report.error ? (
        <Alert
          type="error"
          showIcon
          action={<Button onClick={() => void report.refetch()}>重试</Button>}
          title={problemMessage(report.error)}
        />
      ) : null}
      {report.isLoading && <p role="status">正在读取顾问业绩…</p>}
      {data && !report.error ? (
        <>
          {" "}
          <StatStrip
            items={[
              {
                label: "报名金额",
                value: financeAmount(data?.totalEnrollAmount),
              },
              { label: "实收", value: financeAmount(data?.totalCollected) },
              { label: "退费", value: financeAmount(data?.totalRefunded) },
              {
                label: "净实收 / 提成",
                value: `${financeAmount(data?.totalNetCollected)} / ${financeAmount(data?.totalCommission)}`,
                detail: data ? basisLabel(data.basis) : "提成口径",
              },
            ]}
          />
          <Panel
            head={`业绩明细 · ${groupByLabel(groupBy)}`}
            ariaLabel="顾问业绩明细"
            headEnd={
              data?.noRule ? (
                <Typography.Text type="warning">
                  部分顾问未配置提成规则，提成按 0 显示。
                </Typography.Text>
              ) : null
            }
          >
            <Table
              rowKey={(row) =>
                `${row.consultantId ?? ""}-${row.campusId ?? ""}-${row.consultantName ?? ""}`
              }
              size="small"
              loading={report.isFetching}
              dataSource={data?.rows ?? []}
              pagination={false}
              scroll={{ x: 1080 }}
              columns={columns}
              locale={{ emptyText: "该日期段内没有报名或收款记录。" }}
            />
          </Panel>
        </>
      ) : null}
      {canMaintainRule ? (
        <Panel
          head="提成规则"
          ariaLabel="提成规则"
          headEnd={
            <Button
              size="small"
              disabled={!rules.isSuccess || rules.isFetching}
              onClick={() => openRule(currentRule)}
            >
              {currentRule ? "编辑规则" : "新增规则"}
            </Button>
          }
        >
          {rules.error ? (
            <Alert
              type="error"
              showIcon
              action={
                <Button onClick={() => void rules.refetch()}>重试</Button>
              }
              title={problemMessage(rules.error)}
            />
          ) : null}
          {!rules.error && (
            <Table<CommissionRuleView>
              rowKey={(row) => row.id}
              size="small"
              loading={rules.isFetching}
              dataSource={rules.data ?? []}
              pagination={false}
              scroll={{ x: 640 }}
              columns={[
                { title: "学校", dataIndex: "schoolName" },
                {
                  title: "提成比例",
                  dataIndex: "rate",
                  width: 120,
                  render: (value: string) => percentText(value),
                },
                {
                  title: "提成口径",
                  dataIndex: "basis",
                  width: 140,
                  render: (value: string) => basisLabel(value),
                },
                { title: "生效日期", dataIndex: "effectiveFrom", width: 112 },
                {
                  title: "更新时间",
                  dataIndex: "createdAt",
                  width: 160,
                  render: (value: string) =>
                    value.slice(0, 16).replace("T", " "),
                },
              ]}
              locale={{
                emptyText:
                  "尚未配置提成规则；报表仍可核对实收与退费，提成按 0 显示。",
              }}
            />
          )}
        </Panel>
      ) : null}
      <Modal
        title={currentRule ? "编辑提成规则" : "新增提成规则"}
        open={ruleOpen}
        onCancel={() => setRuleOpen(false)}
        onOk={() => void submitRule()}
        okText={currentRule ? "保存" : "新增"}
        cancelText="取消"
        confirmLoading={saving}
        mask={{ closable: false }}
        keyboard={!saving}
        closable={!saving}
        cancelButtonProps={{ disabled: saving }}
        destroyOnHidden
      >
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
            name="rate"
            label="提成比例（%）"
            extra="输入 10 表示按净实收的 10% 计算提成。"
            rules={[{ required: true, message: "请填写提成比例" }]}
          >
            <InputNumber
              min={0}
              max={100}
              precision={2}
              step={0.5}
              addonAfter="%"
              style={{ width: "100%" }}
            />
          </Form.Item>
          <Form.Item
            name="basis"
            label="提成口径"
            extra="按净实收：确认收款 − 已确认退款；按报名金额：报名原价 + 服务费，退款不冲减。"
            rules={[{ required: true, message: "请选择提成口径" }]}
          >
            <Select
              options={[
                { value: "COLLECTED", label: "按净实收" },
                { value: "ENROLLED", label: "按报名金额" },
              ]}
            />
          </Form.Item>
          <Form.Item
            name="effectiveFrom"
            label="生效日期"
            rules={[{ required: true, message: "请选择生效日期" }]}
          >
            <Input type="date" />
          </Form.Item>
        </Form>
      </Modal>
    </Page>
  );
}
