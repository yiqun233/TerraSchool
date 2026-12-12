import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import type { ColumnsType } from "antd/es/table";
import { Alert, Button, Input, Table } from "antd";
import { SessionExpired } from "../../shared/http";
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
  currentPeriod,
  myPayroll,
  PayrollProblem,
  problemMessage,
  runStatusLabel,
  sourceTypeLabel,
  type PayrollItemView,
} from "./payrollClient";

/**
 * 我的课酬：按登录账号绑定的教师查看本人月度课酬。
 *
 * 只读取本人数据，后端按 organization.teacher.employee_id → employee.account_id 定位教师；
 * 账号未绑定教师时返回 403，页面据此给出明确提示，不退化成空表。
 */
export function MyPayrollPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [period, setPeriod] = useState(() => currentPeriod());

  const payroll = useQuery({
    queryKey: ["my-payroll", period],
    enabled: Boolean(period),
    retry: false,
    queryFn: async () => {
      try {
        return await myPayroll(period);
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const data = payroll.data;
  const denied =
    payroll.error instanceof PayrollProblem && payroll.error.status === 403;

  if (denied)
    return (
      <PageState
        title="我的课酬"
        description="按登录账号查看本人月度课酬。"
        stateTitle="无法查看本人课酬"
        stateHint="当前账号未绑定教师档案，或没有“我的课酬”查询权限。请联系教务或管理员核对教师档案绑定的登录账号。"
        action={<Button onClick={() => void payroll.refetch()}>重试</Button>}
      />
    );

  const itemColumns: ColumnsType<PayrollItemView> = [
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

  return (
    <Page>
      <PageHeader
        title="我的课酬"
        description="按登录账号绑定的教师档案查看本人月度课酬；只显示本人数据，确认金额以学校确认的课酬单为准。"
        actions={
          <Button
            onClick={() => void payroll.refetch()}
            loading={payroll.isFetching}
          >
            刷新
          </Button>
        }
      />
      <Toolbar>
        <Input
          aria-label="课酬月份"
          type="month"
          style={{ width: 160 }}
          value={period}
          onChange={(event) => setPeriod(event.target.value)}
        />
      </Toolbar>
      {payroll.error ? (
        <Alert type="error" showIcon title={problemMessage(payroll.error)} />
      ) : null}
      {data && data.status === "MISSING" ? (
        <Alert
          type="info"
          showIcon
          title="该月还没有生成课酬单，生成后这里会显示本人的课酬明细。"
        />
      ) : null}
      <StatStrip
        items={[
          {
            label: "课酬合计",
            value: data?.totalAmount ?? "0.00",
            detail: data?.teacherName ?? "未绑定教师",
          },
          {
            label: "已确认金额",
            value: data?.confirmedAmount ?? "0.00",
            detail: "仅学校已确认的课酬单",
          },
          {
            label: "明细条数",
            value: data?.items.length ?? 0,
            detail: period,
          },
          {
            label: "课酬单状态",
            value: runStatusLabel(data?.status ?? "MISSING"),
            detail: data?.status === "CONFIRMED" ? "已锁定" : "待学校确认",
          },
        ]}
      />
      <Panel head={`课酬明细 · ${period}`} ariaLabel="本人课酬明细">
        <Table
          rowKey={(row) => row.id}
          size="small"
          loading={payroll.isFetching}
          dataSource={data?.items ?? []}
          pagination={false}
          scroll={{ x: 700 }}
          columns={itemColumns}
          locale={{ emptyText: "该月没有本人课酬明细。" }}
        />
      </Panel>
    </Page>
  );
}
