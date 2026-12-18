import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Input, Select, Space, Table, Typography } from "antd";
import type { ColumnsType } from "antd/es/table";
import { api, downloadCsv } from "../../shared/http";
import {
  LoadingBlock,
  Page,
  PageHeader,
  PageState,
  Panel,
  StateBlock,
  StatusTag,
  Toolbar,
} from "../../shared/ui/Page";

interface MergeRecord {
  mergeId: string;
  sourceStudentId: string;
  sourceStudentNo?: string;
  sourceName?: string;
  sourceVersion?: number;
  primaryStudentId?: string;
  primaryStudentNo?: string;
  primaryName?: string;
  operatorName?: string;
  reason?: string;
  mergedAt?: string;
  reversedAt?: string;
  reversedByName?: string;
  reverseReason?: string;
}

interface MergeRecordPage {
  items: MergeRecord[];
  page: number;
  size: number;
  total: number;
}

const PAGE_SIZE = 20;

const STATUS_OPTIONS = [
  { value: "", label: "全部" },
  { value: "ACTIVE", label: "有效" },
  { value: "REVERSED", label: "已撤销" },
];

async function getJson<T>(
  path: string,
  onUnauthorized: () => void,
): Promise<T> {
  const response = await fetch(path, { credentials: "same-origin" });
  if (response.status === 401) {
    onUnauthorized();
    throw new Error("登录已失效，请重新登录");
  }
  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as {
      code?: string;
      detail?: string;
    } | null;
    throw new Error(problem?.detail || problem?.code || "查询失败，请重试");
  }
  return (await response.json()) as T;
}

/**
 * 学员合并记录：原档-主档关系、操作人、时间与撤销留痕。
 *
 * 合并本身沿用既有“同校同负责人且无资金/教务事实”限制，这里只补记录查询与导出，
 * 不提供绕过限制的入口。
 */
export function MergeRecordsPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [from, setFrom] = useState("");
  const [to, setTo] = useState("");
  const [status, setStatus] = useState("");
  const [page, setPage] = useState(0);
  const [message, setMessage] = useState("");

  const capabilities = useQuery({
    queryKey: ["archive-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/archive/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取学员档案权限");
      return data;
    },
  });
  const schools = capabilities.data?.readableSchools ?? [];
  const current = schoolId ?? schools[0]?.id;

  const invalidRange = Boolean(from && to && from > to);
  const records = useQuery({
    queryKey: ["merge-records", current, from, to, status, page],
    enabled: Boolean(current) && !invalidRange,
    queryFn: () => {
      const query = new URLSearchParams({
        schoolId: current!,
        page: String(page),
        size: String(PAGE_SIZE),
      });
      if (from) query.set("from", from);
      if (to) query.set("to", to);
      if (status) query.set("status", status);
      return getJson<MergeRecordPage>(
        `/api/archive/merge-records?${query.toString()}`,
        onUnauthorized,
      );
    },
  });

  if (capabilities.isPending)
    return (
      <Page>
        <PageHeader title="学员合并记录" description="正在确认档案权限…" />
        <LoadingBlock>正在确认档案权限…</LoadingBlock>
      </Page>
    );
  if (capabilities.error)
    return (
      <PageState
        title="学员合并记录"
        description="原档与主档关系、操作人与撤销留痕。"
        stateTitle="无法读取学员档案权限"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="学员合并记录"
        description="原档与主档关系、操作人与撤销留痕。"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先给账号分配可读学校范围。"
      />
    );

  const columns: ColumnsType<MergeRecord> = [
    { title: "合并时间", dataIndex: "mergedAt", width: 190 },
    {
      title: "原档（被并入）",
      render: (_: unknown, row) =>
        `${row.sourceStudentNo ?? "—"} ${row.sourceName ?? ""}`.trim(),
    },
    {
      title: "主档（保留）",
      render: (_: unknown, row) =>
        `${row.primaryStudentNo ?? "—"} ${row.primaryName ?? ""}`.trim(),
    },
    { title: "操作人", dataIndex: "operatorName", width: 150 },
    { title: "合并原因", dataIndex: "reason" },
    {
      title: "状态",
      width: 100,
      render: (_: unknown, row) =>
        row.reversedAt ? (
          <StatusTag tone="neutral">已撤销</StatusTag>
        ) : (
          <StatusTag tone="ok">有效</StatusTag>
        ),
    },
    {
      title: "撤销留痕",
      render: (_: unknown, row) =>
        row.reversedAt ? (
          <Typography.Text type="secondary">
            {row.reversedAt} · {row.reversedByName ?? "—"} ·{" "}
            {row.reverseReason ?? "—"}
          </Typography.Text>
        ) : (
          "—"
        ),
    },
  ];

  return (
    <Page>
      <PageHeader
        title="学员合并记录"
        description="合并后的原档-主档关系、操作人与时间；撤销后保留撤销人、撤销时间与撤销原因，不物理删除记录。"
        actions={
          <Button
            disabled={invalidRange || !current}
            onClick={async () => {
              if (!current || invalidRange) return;
              const query = new URLSearchParams({ schoolId: current });
              if (from) query.set("from", from);
              if (to) query.set("to", to);
              if (status) query.set("status", status);
              const ok = await downloadCsv(
                `/api/archive/merge-records/export?${query.toString()}`,
                "student-merge-records.csv",
              );
              setMessage(ok ? "已导出合并记录" : "");
            }}
          >
            导出合并记录
          </Button>
        }
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 220 }}
            value={current}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => {
              setSchoolId(value);
              setPage(0);
            }}
          />
        )}
        <Space wrap>
          <Input
            aria-label="合并起始日期"
            type="date"
            value={from}
            onChange={(event) => {
              setFrom(event.target.value);
              setPage(0);
            }}
          />
          <Input
            aria-label="合并截止日期"
            type="date"
            value={to}
            onChange={(event) => {
              setTo(event.target.value);
              setPage(0);
            }}
          />
          <Select
            aria-label="合并状态"
            style={{ width: 120 }}
            value={status}
            options={STATUS_OPTIONS}
            onChange={(value) => {
              setStatus(value);
              setPage(0);
            }}
          />
          <Button
            disabled={invalidRange || !current}
            onClick={() => void records.refetch()}
          >
            筛选
          </Button>
        </Space>
      </Toolbar>
      {message ? <Alert type="success" showIcon title={message} /> : null}
      <Panel
        ariaLabel="合并记录列表"
        head={<Typography.Text strong>合并记录</Typography.Text>}
      >
        {invalidRange ? (
          <StateBlock title="结束日期不能早于开始日期" />
        ) : records.error ? (
          <StateBlock
            title="合并记录加载失败"
            hint={records.error.message}
            action={
              <Button
                disabled={invalidRange || !current}
                onClick={() => void records.refetch()}
              >
                重试
              </Button>
            }
          />
        ) : (
          <Table
            scroll={{ x: 1020 }}
            rowKey="mergeId"
            loading={records.isPending}
            dataSource={records.data?.items ?? []}
            columns={columns}
            locale={{ emptyText: "该条件下没有合并记录" }}
            size="middle"
            pagination={{
              current: page + 1,
              pageSize: PAGE_SIZE,
              total: records.data?.total ?? 0,
              showSizeChanger: false,
              onChange: (next) => setPage(next - 1),
            }}
          />
        )}
      </Panel>
    </Page>
  );
}
