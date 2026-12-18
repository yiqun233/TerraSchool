import { useSchoolId } from "../../app/school";
import { Alert, Button, Input, Select, Space, Table, Typography } from "antd";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { api, downloadCsv } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { Page, PageHeader, Panel, StateBlock } from "../../shared/ui/Page";
import { CustomerSchoolSelect, useCustomerSchools } from "./customerSchools";

type ExceptionPage = components["schemas"]["DuplicateExceptionPage"];
type ExceptionItem = NonNullable<ExceptionPage["items"]>[number];
type ExceptionOperator = NonNullable<ExceptionPage["operators"]>[number];

function isoDay(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function happenedAtText(value?: string) {
  if (!value) return "";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return value;
  const pad = (part: number) => String(part).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

/**
 * 重复录入例外审计：查「同校已有同号码但经例外继续建档」的审计事件。
 *
 * 手工建档与批量导入都会写成 DUPLICATE_OVERRIDE，表格按来源区分；页面只做筛选、
 * 查看与导出，不提供修改审计的入口。
 */
export function DuplicateExceptionWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const schools = useCustomerSchools(onUnauthorized);
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const current = schoolId ?? schools.schools[0]?.id;
  const today = new Date();
  const [from, setFrom] = useState(() =>
    isoDay(new Date(today.getFullYear(), today.getMonth(), 1)),
  );
  const [to, setTo] = useState(() => isoDay(today));
  const [operatorId, setOperatorId] = useState<string>();
  const [source, setSource] = useState<"MANUAL" | "IMPORT">();
  const [page, setPage] = useState(0);
  const [exporting, setExporting] = useState(false);
  const [notice, setNotice] = useState("");

  const rows = useQuery({
    queryKey: [
      "customer-duplicate-exceptions",
      current,
      from,
      to,
      operatorId,
      source,
      page,
    ],
    enabled: !!current && !!from && !!to,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/duplicate-exceptions",
        {
          params: {
            query: {
              schoolId: current!,
              from,
              to,
              ...(operatorId ? { operatorId } : {}),
              ...(source ? { source } : {}),
              page,
              size: 20,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取重复录入例外，请核对权限与日期范围。");
      return data;
    },
  });

  async function exportCsv() {
    if (!current) return;
    setExporting(true);
    setNotice("");
    try {
      const query = new URLSearchParams({ schoolId: current, from, to });
      if (operatorId) query.set("operatorId", operatorId);
      if (source) query.set("source", source);
      const ok = await downloadCsv(
        `/api/admissions/customers/duplicate-exceptions/export?${query.toString()}`,
        `重复客户例外-${from}-${to}.csv`,
      );
      if (ok) setNotice("导出完成，范围与当前筛选条件一致。");
    } finally {
      setExporting(false);
    }
  }

  const items = rows.data?.items ?? [];
  const operators: ExceptionOperator[] = rows.data?.operators ?? [];

  return (
    <Page>
      <PageHeader
        title="重复录入例外"
        description="查询同校已有相同手机号、经例外权限继续建档的审计记录，含手工建档与批量导入。只显示当前账号可读学校的数据。"
      />
      {schools.error || rows.error ? (
        <Alert
          type="error"
          title={(schools.error ?? rows.error)?.message}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Panel ariaLabel="例外筛选">
        <Space wrap>
          {!globalSchool && (
            <CustomerSchoolSelect
              schools={schools.schools}
              value={current}
              onChange={(value) => {
                setSchoolId(value);
                setPage(0);
              }}
            />
          )}
          <Input
            aria-label="开始日期"
            type="date"
            style={{ width: 150 }}
            value={from}
            onChange={(event) => {
              setFrom(event.target.value);
              setPage(0);
            }}
          />
          <Typography.Text type="secondary">至</Typography.Text>
          <Input
            aria-label="结束日期"
            type="date"
            style={{ width: 150 }}
            value={to}
            onChange={(event) => {
              setTo(event.target.value);
              setPage(0);
            }}
          />
          <Select
            aria-label="操作人"
            allowClear
            placeholder="全部操作人"
            style={{ width: 180 }}
            value={operatorId}
            onChange={(value) => {
              setOperatorId(value);
              setPage(0);
            }}
            options={operators.map((item) => ({
              value: item.id!,
              label: item.name ?? item.id!,
            }))}
          />
          <Select
            aria-label="来源"
            allowClear
            placeholder="全部来源"
            style={{ width: 150 }}
            value={source}
            onChange={(value) => {
              setSource(value);
              setPage(0);
            }}
            options={[
              { value: "MANUAL" as const, label: "手工建档" },
              { value: "IMPORT" as const, label: "批量导入" },
            ]}
          />
          <Button onClick={() => void rows.refetch()} loading={rows.isFetching}>
            刷新
          </Button>
          <Button
            disabled={!current}
            loading={exporting}
            onClick={() => void exportCsv()}
          >
            导出 CSV
          </Button>
        </Space>
        {notice ? (
          <Typography.Text
            type="secondary"
            style={{ display: "block", marginTop: 8 }}
          >
            {notice}
          </Typography.Text>
        ) : null}
      </Panel>
      <Panel ariaLabel="例外记录">
        {!current ? (
          <StateBlock
            title="没有可查询的学校"
            hint="请先在组织目录建校并授权。"
          />
        ) : rows.isPending ? (
          <Typography.Text type="secondary">正在查询…</Typography.Text>
        ) : (
          <Table<ExceptionItem>
            scroll={{ x: 900 }}
            rowKey={(row) => row.id ?? `${row.customerId}-${row.happenedAt}`}
            loading={rows.isFetching}
            dataSource={items}
            locale={{ emptyText: "该条件下没有重复录入例外" }}
            pagination={{
              current: page + 1,
              pageSize: 20,
              showSizeChanger: false,
              total: (page + (rows.data?.hasMore ? 1 : 0)) * 20,
              onChange: (next) => setPage(next - 1),
            }}
            columns={[
              {
                title: "时间",
                render: (_, row) => happenedAtText(row.happenedAt),
              },
              {
                title: "客户编号",
                render: (_, row) => row.customerId ?? "—",
              },
              {
                title: "客户姓名",
                render: (_, row) => row.customerName ?? "—",
              },
              {
                title: "操作人",
                render: (_, row) => row.operatorName ?? row.operatorId ?? "—",
              },
              {
                title: "原因",
                render: (_, row) => row.reason ?? "—",
              },
              {
                title: "来源",
                render: (_, row) =>
                  row.source === "IMPORT" ? "批量导入" : "手工建档",
              },
            ]}
          />
        )}
      </Panel>
    </Page>
  );
}
