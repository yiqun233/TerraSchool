import { useSchoolId } from "../../app/school";
import { useSession } from "../../app/session";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { PeriodBatchDialog } from "./PeriodBatchDialog";
import { downloadFinanceReportCsv } from "./financeReportCsv";
import { Page, PageHeader, PageState, Toolbar } from "../../shared/ui/Page";
import {
  AMOUNT_TYPES,
  PAYMENT_METHODS,
  useSchoolDictionaryLabels,
} from "../shared/schoolDictionaryLabels";

type PeriodView = components["schemas"]["PeriodView"];
type PeriodLockPreview = components["schemas"]["PeriodLockPreview"];
type FundsReconciliation = components["schemas"]["FundsReconciliation"];
type ReceiptDailyTotal = components["schemas"]["ReceiptDailyTotal"];
type DailyOverview = components["schemas"]["DailyOverview"];
type ClassConsumptionReport = components["schemas"]["ClassConsumptionReport"];

const YEAR = new Date().getFullYear();
function localDay() {
  const now = new Date();
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, "0")}-${String(now.getDate()).padStart(2, "0")}`;
}

/**
 * 财务期间：按自然月锁定/解锁。
 *
 * 锁定后该月的收款、分配、退费与课次消费都会被服务端拒绝；页面只负责发起，不会预先过滤数据。
 */
export function PeriodManager({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const { session } = useSession();
  const [year, setYear] = useState(String(YEAR));
  const [target, setTarget] = useState<{
    period: PeriodView;
    lock: boolean;
  } | null>(null);
  const [batchOpen, setBatchOpen] = useState(false);
  const [error, setError] = useState("");
  const [overviewDay, setOverviewDay] = useState(localDay);
  const [receiptRange, setReceiptRange] = useState(() => {
    const today = new Date();
    const year = today.getFullYear();
    const month = String(today.getMonth() + 1).padStart(2, "0");
    const end = new Date(year, today.getMonth() + 1, 0).getDate();
    return { from: `${year}-${month}-01`, to: `${year}-${month}-${end}` };
  });

  const capabilities = useQuery({
    queryKey: ["finance-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/finance/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取期间权限");
      return data;
    },
  });
  const current = schoolId ?? capabilities.data?.schools?.[0]?.id;
  const school = capabilities.data?.schools?.find(
    (item) => item.id === current,
  );
  const paymentMethods = useSchoolDictionaryLabels(
    current ?? "",
    "PAYMENT_METHOD",
    PAYMENT_METHODS,
    false,
  );
  const amountTypes = useSchoolDictionaryLabels(
    current ?? "",
    "AMOUNT_TYPE",
    AMOUNT_TYPES,
    false,
  );
  const validRange =
    !!receiptRange.from &&
    !!receiptRange.to &&
    receiptRange.from <= receiptRange.to;
  const periods = useQuery({
    queryKey: ["finance-periods", current, year],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/finance/periods", {
        params: { query: { schoolId: current!, year } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      // 不能把失败当成“这个月没有期间”：空表和读不到是两种状态，用户要能区分。
      if (!response.ok || !data)
        throw new Error("无法读取财务期间，请稍后重试");
      return data;
    },
  });
  const reconciliation = useQuery<FundsReconciliation | null>({
    queryKey: ["finance-funds-reconciliation", current],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/finance/reports/funds-reconciliation",
        { params: { query: { schoolId: current! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403) return null;
      if (!response.ok || !data) throw new Error("无法读取资金总账对账");
      return data;
    },
  });
  const receiptTotals = useQuery<ReceiptDailyTotal[] | null>({
    queryKey: [
      "finance-receipt-daily",
      current,
      receiptRange.from,
      receiptRange.to,
    ],
    enabled: !!current && validRange,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/finance/reports/receipt-daily",
        {
          params: {
            query: {
              schoolId: current!,
              from: receiptRange.from,
              to: receiptRange.to,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403) return null;
      if (!response.ok || !data) throw new Error("无法读取收款统计");
      return data;
    },
  });
  const dailyOverview = useQuery<DailyOverview | null>({
    queryKey: ["finance-daily-overview", current, overviewDay],
    enabled: !!current && !!overviewDay,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/finance/reports/daily-overview",
        { params: { query: { schoolId: current!, day: overviewDay } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403) return null;
      if (!response.ok || !data) throw new Error("无法读取每日概况");
      return data;
    },
  });
  const classConsumption = useQuery<ClassConsumptionReport | null>({
    queryKey: [
      "finance-class-consumption",
      current,
      receiptRange.from,
      receiptRange.to,
    ],
    enabled:
      !!current &&
      validRange &&
      Date.parse(`${receiptRange.to}T00:00:00Z`) -
        Date.parse(`${receiptRange.from}T00:00:00Z`) <=
        30 * 24 * 60 * 60 * 1000,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/reports/class-consumption",
        {
          params: {
            query: {
              schoolId: current!,
              from: receiptRange.from,
              to: receiptRange.to,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403) return null;
      if (!response.ok || !data) throw new Error("无法读取班级课次消费");
      return data;
    },
  });

  if (capabilities.error)
    return (
      <PageState
        title="财务期间"
        description="正在确认当前账号的财务期间权限。"
        stateTitle="无法读取财务期间权限"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState
        title="财务期间"
        description="正在确认当前账号的财务期间权限。"
        loading
      />
    );
  const schools = capabilities.data?.schools ?? [];
  if (schools.length === 0)
    return (
      <PageState
        title="财务期间"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，财务期间才会可用。"
      />
    );
  const locked = (periods.data ?? []).filter(
    (item) => item.status === "LOCKED",
  );

  return (
    <Page>
      <PageHeader
        title="财务期间"
        description="按自然月锁定资金与消费事实。锁定后该月收款、分配、释放、退课时、现金退款与课次关闭都不可写入。解锁须由另一名有解锁权限的人员办理。"
        actions={
          <Space>
            <Button
              onClick={() => {
                void periods.refetch();
                void reconciliation.refetch();
                if (overviewDay) void dailyOverview.refetch();
                if (validRange) {
                  void receiptTotals.refetch();
                  if (
                    Date.parse(receiptRange.to) -
                      Date.parse(receiptRange.from) <=
                    30 * 86400000
                  )
                    void classConsumption.refetch();
                }
              }}
              loading={periods.isFetching}
            >
              刷新
            </Button>
            {schools.some((item) => item.canLock || item.canUnlock) ? (
              <Button onClick={() => setBatchOpen(true)}>批量处理月份</Button>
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
            onChange={(value) => setSchoolId(value)}
          />
        )}
        <Select
          aria-label="年份"
          style={{ width: 120 }}
          value={year}
          options={[YEAR - 1, YEAR, YEAR + 1].map((item) => ({
            value: String(item),
            label: `${item} 年`,
          }))}
          onChange={(value) => setYear(value)}
        />
        <Typography.Text type="secondary">
          {periods.isSuccess
            ? `已锁定 ${locked.length} 个月`
            : periods.isError
              ? "锁定状态读取失败"
              : "正在读取锁定状态…"}
        </Typography.Text>
      </Toolbar>
      {error ? <Alert title={error} type="error" showIcon /> : null}
      <Descriptions column={1} size="small" bordered>
        <Descriptions.Item label="锁定范围">
          收款、分配、释放、退课时、现金退款与课次关闭；按业务日期归属自然月
        </Descriptions.Item>
      </Descriptions>
      {periods.error ? (
        <Alert
          type="error"
          title={periods.error.message}
          showIcon
          action={
            <Button
              size="small"
              onClick={() => {
                void periods.refetch();
                void reconciliation.refetch();
                if (overviewDay) void dailyOverview.refetch();
                if (validRange) {
                  void receiptTotals.refetch();
                  if (
                    Date.parse(receiptRange.to) -
                      Date.parse(receiptRange.from) <=
                    30 * 86400000
                  )
                    void classConsumption.refetch();
                }
              }}
            >
              重试
            </Button>
          }
        />
      ) : null}
      {!periods.error && (
        <Table
          rowKey="period"
          scroll={{ x: 620 }}
          size="small"
          loading={periods.isPending || periods.isFetching}
          dataSource={periods.error ? [] : (periods.data ?? [])}
          locale={{ emptyText: "该年度还没有财务期间记录" }}
          pagination={false}
          columns={[
            { title: "期间", dataIndex: "period" },
            {
              title: "状态",
              dataIndex: "status",
              render: (status: string) =>
                status === "LOCKED" ? (
                  <Tag color="red">已锁定</Tag>
                ) : (
                  <Tag color="green">开放</Tag>
                ),
            },
            {
              title: "锁定人",
              dataIndex: "lockedBy",
              render: (value?: string) => value ?? "—",
            },
            {
              title: "原因",
              dataIndex: "reason",
              render: (value?: string) => value ?? "—",
            },
            {
              title: "操作",
              key: "actions",
              render: (_: unknown, period: PeriodView) =>
                period.status === "LOCKED" &&
                period.lockedBy === session.accountId ? (
                  "本人锁定，请由其他授权人员解锁"
                ) : (
                    period.status === "LOCKED"
                      ? school?.canUnlock
                      : school?.canLock
                  ) ? (
                  <Button
                    size="small"
                    danger={period.status !== "LOCKED"}
                    onClick={() =>
                      setTarget({ period, lock: period.status !== "LOCKED" })
                    }
                  >
                    {period.status === "LOCKED" ? "解锁" : "锁定"}
                  </Button>
                ) : null,
            },
          ]}
        />
      )}
      {reconciliation.error ? (
        <Alert
          type="error"
          title={reconciliation.error.message}
          action={
            <Button onClick={() => void reconciliation.refetch()}>重试</Button>
          }
          showIcon
          style={{ marginTop: 12 }}
        />
      ) : null}
      {reconciliation.isSuccess && reconciliation.data ? (
        <Card
          title="资金总账对账（累计）"
          size="small"
          loading={reconciliation.isFetching}
          extra={
            <Button
              size="small"
              onClick={() =>
                downloadFinanceReportCsv(
                  `资金总账对账-${current}.csv`,
                  ["项目", "金额"],
                  [
                    ["期初余额", reconciliation.data!.openingAmount],
                    ["净收款", reconciliation.data!.netReceiptAmount],
                    ["现金退款", reconciliation.data!.cashRefundAmount],
                    ["有效分配", reconciliation.data!.activeAllocatedAmount],
                    ["学员账户余额", reconciliation.data!.accountBalanceAmount],
                    ["对账差额", reconciliation.data!.differenceAmount],
                  ],
                )
              }
            >
              下载 CSV
            </Button>
          }
          style={{ marginTop: 12 }}
        >
          <Descriptions size="small" column={{ xs: 1, sm: 2, lg: 3 }}>
            <Descriptions.Item label="期初余额">
              {reconciliation.data.openingAmount}
            </Descriptions.Item>
            <Descriptions.Item label="净收款">
              {reconciliation.data.netReceiptAmount}
            </Descriptions.Item>
            <Descriptions.Item label="现金退款">
              {reconciliation.data.cashRefundAmount}
            </Descriptions.Item>
            <Descriptions.Item label="有效分配">
              {reconciliation.data.activeAllocatedAmount}
            </Descriptions.Item>
            <Descriptions.Item label="学员账户余额">
              {reconciliation.data.accountBalanceAmount}
            </Descriptions.Item>
            <Descriptions.Item label="对账差额">
              <Typography.Text
                type={
                  reconciliation.data.differenceAmount === "0.00"
                    ? "success"
                    : "danger"
                }
              >
                {reconciliation.data.differenceAmount}
              </Typography.Text>
            </Descriptions.Item>
          </Descriptions>
          <Typography.Text type="secondary">
            核对式：期初余额＋净收款－现金退款＝有效分配＋学员账户余额；该数值为全量累计，不按所选年份或财务期间筛选。
          </Typography.Text>
        </Card>
      ) : null}
      <Card
        title="按日收款统计（单据原额）"
        size="small"
        loading={receiptTotals.isFetching}
        extra={
          <Button
            size="small"
            disabled={!receiptTotals.isSuccess || !receiptTotals.data}
            onClick={() =>
              downloadFinanceReportCsv(
                `收款日报-${receiptRange.from}-${receiptRange.to}.csv`,
                [
                  "发生日",
                  "方式",
                  "金额类型",
                  "单据状态",
                  "单据数",
                  "收款单原额",
                ],
                (receiptTotals.data ?? []).map((row) => [
                  row.day,
                  paymentMethods.label(row.method),
                  amountTypes.label(row.purpose),
                  row.status === "VOIDED" ? "已撤销" : "已确认",
                  row.receiptCount,
                  row.grossAmount,
                ]),
              )
            }
          >
            下载 CSV
          </Button>
        }
        style={{ marginTop: 12 }}
      >
        <Space className="toolbar" wrap>
          <label htmlFor="receipt-report-from">开始日期</label>
          <Input
            id="receipt-report-from"
            aria-label="收款统计开始日期"
            type="date"
            value={receiptRange.from}
            onChange={(event) =>
              setReceiptRange((range) => ({
                ...range,
                from: event.target.value,
              }))
            }
          />
          <label htmlFor="receipt-report-to">结束日期</label>
          <Input
            id="receipt-report-to"
            aria-label="收款统计结束日期"
            type="date"
            value={receiptRange.to}
            onChange={(event) =>
              setReceiptRange((range) => ({ ...range, to: event.target.value }))
            }
          />
        </Space>
        {!validRange ? (
          <Alert
            type="warning"
            title="结束日期不能早于开始日期"
            showIcon
            style={{ marginTop: 12 }}
          />
        ) : null}
        {receiptTotals.error ? (
          <Alert
            type="error"
            title={receiptTotals.error.message}
            action={
              <Button onClick={() => void receiptTotals.refetch()}>重试</Button>
            }
            showIcon
            style={{ marginTop: 12 }}
          />
        ) : receiptTotals.data === null ? (
          <Typography.Text type="secondary">
            当前账号没有该校收款统计权限
          </Typography.Text>
        ) : (
          <Table
            style={{ marginTop: 12 }}
            size="small"
            rowKey={(row) =>
              `${row.day}-${row.method}-${row.purpose}-${row.status}`
            }
            pagination={false}
            dataSource={receiptTotals.data ?? []}
            scroll={{ x: 720 }}
            columns={[
              { title: "发生日", dataIndex: "day" },
              {
                title: "方式",
                dataIndex: "method",
                filters: paymentMethods.allOptions.map((option) => ({
                  text: option.label,
                  value: option.value,
                })),
                onFilter: (value, row) => row.method === value,
                render: (method: string) => paymentMethods.label(method),
              },
              {
                title: "金额类型",
                dataIndex: "purpose",
                filters: amountTypes.allOptions.map((option) => ({
                  text: option.label,
                  value: option.value,
                })),
                onFilter: (value, row) => row.purpose === value,
                render: (purpose: string) => amountTypes.label(purpose),
              },
              {
                title: "单据状态",
                dataIndex: "status",
                render: (status: string) =>
                  status === "VOIDED" ? "已撤销" : "已确认",
              },
              {
                title: "单据数",
                dataIndex: "receiptCount",
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "收款单原额",
                dataIndex: "grossAmount",
                align: "right",
                className: "ts-numeric",
              },
            ]}
          />
        )}
        <Typography.Text type="secondary">
          按发生日、收款方式、金额类型和单据状态分组；已撤销单据单独列示。金额为收款单原额，不含现金退款净额或财务确收口径。
        </Typography.Text>
      </Card>
      <Card
        title="每日运营概况（候选口径）"
        size="small"
        loading={dailyOverview.isFetching}
        style={{ marginTop: 12 }}
      >
        <Space className="toolbar" wrap>
          <label htmlFor="daily-overview-day">统计日期</label>
          <Input
            id="daily-overview-day"
            aria-label="每日概况统计日期"
            type="date"
            value={overviewDay}
            onChange={(event) => setOverviewDay(event.target.value)}
          />
        </Space>
        {dailyOverview.error ? (
          <Alert
            type="error"
            title={dailyOverview.error.message}
            action={
              <Button onClick={() => void dailyOverview.refetch()}>重试</Button>
            }
            showIcon
            style={{ marginTop: 12 }}
          />
        ) : dailyOverview.data === null ? (
          <Typography.Text type="secondary">
            该概况要求同时具备报名、资金和教务的学校读取权限
          </Typography.Text>
        ) : dailyOverview.data ? (
          <Descriptions
            style={{ marginTop: 12 }}
            size="small"
            column={{ xs: 1, sm: 2, lg: 3 }}
          >
            <Descriptions.Item label="新建报名数">
              {dailyOverview.data.enrollmentCount}
            </Descriptions.Item>
            <Descriptions.Item label="确认收款单数">
              {dailyOverview.data.confirmedReceiptCount}
            </Descriptions.Item>
            <Descriptions.Item label="确认收款原额">
              {dailyOverview.data.confirmedReceiptAmount}
            </Descriptions.Item>
            <Descriptions.Item label="作废收款单数">
              {dailyOverview.data.voidedReceiptCount}
            </Descriptions.Item>
            <Descriptions.Item label="作废收款原额">
              {dailyOverview.data.voidedReceiptAmount}
            </Descriptions.Item>
            <Descriptions.Item label="课次记录数">
              {dailyOverview.data.lessonCount}
            </Descriptions.Item>
            <Descriptions.Item label="已关课次数">
              {dailyOverview.data.closedLessonCount}
            </Descriptions.Item>
            <Descriptions.Item label="考勤记录数">
              {dailyOverview.data.attendanceRecordCount}
            </Descriptions.Item>
          </Descriptions>
        ) : null}
        <Typography.Text type="secondary">
          报名按创建日期、收款按发生日期、教务按课次日期统计；收款原额按单据状态分列，不扣退款。统计时区和指标口径尚未确定，数据仅供参考。
        </Typography.Text>
      </Card>
      <Card
        title="按班级课次消费对账（消费额，不是实收）"
        size="small"
        loading={classConsumption.isFetching}
        extra={
          <Button
            size="small"
            disabled={!classConsumption.isSuccess || !classConsumption.data}
            onClick={() =>
              downloadFinanceReportCsv(
                `班级课次消费-${receiptRange.from}-${receiptRange.to}.csv`,
                ["班级", "已消费课次数", "已入账课时", "已入账消费金额"],
                (classConsumption.data?.classes ?? []).map((row) => [
                  row.className,
                  row.lessonCount,
                  row.consumedHours,
                  row.consumedAmount,
                ]),
              )
            }
          >
            下载 CSV
          </Button>
        }
        style={{ marginTop: 12 }}
      >
        {!validRange ||
        Date.parse(`${receiptRange.to}T00:00:00Z`) -
          Date.parse(`${receiptRange.from}T00:00:00Z`) >
          30 * 24 * 60 * 60 * 1000 ? (
          <Alert
            type="warning"
            title="班级消费对账日期范围最多 31 天"
            showIcon
          />
        ) : null}
        {classConsumption.error ? (
          <Alert
            type="error"
            title={classConsumption.error.message}
            action={
              <Button onClick={() => void classConsumption.refetch()}>
                重试
              </Button>
            }
            showIcon
            style={{ marginTop: 12 }}
          />
        ) : classConsumption.data === null ? (
          <Typography.Text type="secondary">
            当前账号需要报名、教务和资金三个数据域的读取权限
          </Typography.Text>
        ) : (
          <Table
            style={{ marginTop: 12 }}
            size="small"
            rowKey="classId"
            pagination={false}
            dataSource={classConsumption.data?.classes ?? []}
            scroll={{ x: 520 }}
            columns={[
              { title: "班级", dataIndex: "className" },
              {
                title: "已消费课次数",
                dataIndex: "lessonCount",
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "已入账课时",
                dataIndex: "consumedHours",
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "已入账消费金额",
                dataIndex: "consumedAmount",
                align: "right",
                className: "ts-numeric",
              },
            ]}
          />
        )}
        <Typography.Text type="secondary">
          按课次日期汇总已固化的课次消费，不含期初已消耗，也不等同于班级收入、确收或现金实收；收入归属尚未确定。
        </Typography.Text>
      </Card>
      {target && current ? (
        <PeriodActionModal
          schoolName={school?.name}
          schoolId={current}
          period={target.period}
          lock={target.lock}
          onUnauthorized={onUnauthorized}
          onCancel={() => setTarget(null)}
          onDone={() => {
            setTarget(null);
            void periods.refetch();
          }}
          onError={setError}
        />
      ) : null}
      {batchOpen ? (
        <PeriodBatchDialog
          schools={schools}
          initialSchoolId={current}
          onUnauthorized={onUnauthorized}
          onClose={() => setBatchOpen(false)}
          onDone={() => void periods.refetch()}
        />
      ) : null}
    </Page>
  );
}

export function PeriodActionModal({
  schoolName,
  schoolId,
  period,
  lock,
  onUnauthorized,
  onCancel,
  onDone,
  onError,
}: {
  schoolId: string;
  schoolName?: string;
  period: PeriodView;
  lock: boolean;
  onUnauthorized: () => void;
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm();
  const preview = useQuery<PeriodLockPreview>({
    queryKey: ["finance-period-lock-preview", schoolId, period.period],
    enabled: lock,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/finance/periods/{period}/preview",
        {
          params: {
            path: { period: period.period! },
            query: { schoolId },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取锁月前待办");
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
    setBusy(true);
    try {
      const token = await csrf();
      const path = lock
        ? "/api/finance/periods/{period}/lock"
        : "/api/finance/periods/{period}/unlock";
      const request = lock
        ? api.POST("/api/finance/periods/{period}/lock", {
            params: { path: { period: period.period! } },
            headers: { [token.headerName!]: token.token! },
            body: {
              schoolId,
              period: period.period!,
              reason: values.reason || undefined,
            },
          })
        : api.POST("/api/finance/periods/{period}/unlock", {
            params: { path: { period: period.period! } },
            headers: { [token.headerName!]: token.token! },
            body: {
              schoolId,
              period: period.period!,
              reason: values.reason || undefined,
              expectedVersion: period.version,
            },
          });
      const { response } = await request;
      if (response.status === 409) {
        onError(
          lock
            ? "锁定失败：该期间状态已变化，请刷新后重试。"
            : "解锁失败：版本已变化或该期间并未锁定，请刷新后重试。",
        );
        return;
      }
      if (!response.ok) {
        onError(`操作失败（${path}），请核对锁月权限。`);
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
      title={`${lock ? "锁定" : "解锁"} ${period.period}`}
      open
      onCancel={onCancel}
      keyboard={!busy}
      closable={!busy}
      mask={{ closable: !busy }}
      footer={null}
    >
      <p>归属学校 · {schoolName}</p>
      <Alert
        type={lock ? "warning" : "info"}
        showIcon
        title={lock ? "锁定后该月不可再写入" : "解锁会重新允许写入该月"}
        description={
          lock
            ? "收款、分配、释放、退课时、现金退款与课次关闭都会被拒绝；解锁需要重新确认。"
            : "请确认已核对账目；解锁操作会记录审计。"
        }
      />
      {lock ? (
        <Card
          size="small"
          title="锁定前待办预览"
          loading={preview.isPending || preview.isFetching}
          style={{ marginTop: 12 }}
        >
          {preview.error ? (
            <Space direction="vertical">
              <Alert
                type="error"
                showIcon
                title="待办预览暂不可用，当前不能锁月"
                description="请重新读取锁月前待办，确认预览成功后再提交。"
              />
              <Button
                size="small"
                onClick={() => void preview.refetch()}
                loading={preview.isFetching}
              >
                重新读取待办
              </Button>
            </Space>
          ) : (
            <Descriptions size="small" column={1}>
              {(preview.data?.pendingWork ?? []).map((item) => (
                <Descriptions.Item key={item.code} label={item.label}>
                  {item.count}
                </Descriptions.Item>
              ))}
              {preview.data?.pendingWork?.length === 0 ? (
                <Descriptions.Item label="待办">
                  未发现当前账号可查看的待办
                </Descriptions.Item>
              ) : null}
            </Descriptions>
          )}
          <Typography.Text type="secondary">
            预览仅汇总当前账号有权读取的收款和教务事项；它们会保留，锁月也不会自动处理。
          </Typography.Text>
        </Card>
      ) : null}
      <Form form={form} layout="vertical" style={{ marginTop: 12 }}>
        <Form.Item
          label="原因"
          name="reason"
          rules={[{ required: true, whitespace: true, message: "请填写原因" }]}
        >
          <Input maxLength={200} disabled={busy} />
        </Form.Item>
        <Button
          type="primary"
          danger={lock}
          onClick={() => void save()}
          loading={busy}
          disabled={
            busy ||
            (lock && (!preview.data || preview.isFetching || preview.isError))
          }
        >
          {lock ? "确认锁定" : "确认解锁"}
        </Button>
      </Form>
    </Modal>
  );
}
