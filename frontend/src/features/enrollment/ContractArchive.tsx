import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Input, Select, Space, Table } from "antd";
import type { ColumnsType } from "antd/es/table";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";
import { checked, errorMessage } from "../shared/commercial";
import {
  LoadingBlock,
  Page,
  PageHeader,
  PageState,
  Panel,
  StateBlock,
  StatusTag,
  TableFooter,
  Toolbar,
} from "../../shared/ui/Page";

type ArchiveItem = components["schemas"]["ContractArchiveItem"];

const PAGE_SIZE = 20;

const KIND_LABEL: Record<string, string> = {
  PRE: "预合同",
  FORMAL: "正式合同",
};
const STATUS_LABEL: Record<string, string> = {
  DRAFT: "待签",
  SIGNED: "已签",
  CONVERTED: "已转正式",
};
const STATUS_TONE = {
  DRAFT: "warn",
  SIGNED: "info",
  CONVERTED: "ok",
} as const;

/**
 * 合同档案：跨学校的预合同与正式合同总账。
 *
 * 预合同不占正式号段，只有转正式后才生成正式编号；
 * 转换动作必须带 request_id，界面重复点击不会生成第二份正式合同。
 */
export function ContractArchive({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [kind, setKind] = useState<string>();
  const [status, setStatus] = useState<string>();
  const [keyword, setKeyword] = useState("");
  const [search, setSearch] = useState("");
  const [page, setPage] = useState(0);
  const [message, setMessage] = useState("");
  const [error, setError] = useState("");
  const [converting, setConverting] = useState<string>();

  const capabilities = useQuery({
    queryKey: ["enrollment-capabilities"],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/capabilities", { signal }),
        "无法读取合同档案权限",
      ),
  });

  const archives = useQuery({
    queryKey: ["contract-archive", schoolId, kind, status, search, page],
    enabled: Boolean(capabilities.data?.canArchive),
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/contracts", {
          params: {
            query: {
              school: schoolId,
              kind,
              status,
              search: search || undefined,
              page,
              size: PAGE_SIZE,
            },
          },
          signal,
        }),
        "无法读取合同档案",
      ),
  });

  async function convert(row: ArchiveItem) {
    if (!row.id) return;
    setConverting(row.id);
    setError("");
    setMessage("");
    try {
      const token = await csrf();
      const converted = checked(
        await api.POST("/api/enrollment/contracts/{id}/convert", {
          params: { path: { id: row.id } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId: newRequestId() },
        }),
        "预合同转正式失败",
      );
      setMessage(`已转为正式合同 ${converted.number ?? ""}`.trim());
      await archives.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setConverting(undefined);
    }
  }

  if (capabilities.isPending)
    return (
      <Page>
        <PageHeader
          title="合同档案"
          description="预合同与正式合同的跨校总账与转换记录。"
        />
        <LoadingBlock>正在确认合同档案权限…</LoadingBlock>
      </Page>
    );
  if (capabilities.error)
    return (
      <PageState
        title="合同档案"
        description="预合同与正式合同的跨校总账与转换记录。"
        stateTitle="无法读取合同档案权限"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (!capabilities.data?.canArchive)
    return (
      <PageState
        title="合同档案"
        description="预合同与正式合同的跨校总账与转换记录。"
        stateTitle="当前账号没有合同档案阅读权限"
        stateHint="合同档案需要单独授权（CONTRACT_ARCHIVE_READ），与报名管理权限相互独立。"
      />
    );

  const schools = capabilities.data.archiveSchools ?? [];
  const canPrecontract = Boolean(capabilities.data.canPrecontract);
  const items = archives.data?.items ?? [];
  const filtered = Boolean(
    (!globalSchool && schoolId) || kind || status || search,
  );

  const columns: ColumnsType<ArchiveItem> = [
    { title: "合同编号", dataIndex: "number" },
    {
      title: "类型",
      dataIndex: "kind",
      render: (value?: string, row?: ArchiveItem) => (
        <Space size={4}>
          <span>{KIND_LABEL[value ?? ""] ?? value ?? "—"}</span>
          {value === "PRE" && row?.convertedContractId ? (
            <StatusTag tone="ok">已转正式</StatusTag>
          ) : null}
        </Space>
      ),
    },
    {
      title: "状态",
      dataIndex: "status",
      render: (value?: string) => {
        const key = (value ?? "") as keyof typeof STATUS_TONE;
        return (
          <StatusTag tone={STATUS_TONE[key] ?? "neutral"}>
            {STATUS_LABEL[value ?? ""] ?? value ?? "—"}
          </StatusTag>
        );
      },
    },
    { title: "学校", dataIndex: "schoolName" },
    { title: "学员", dataIndex: "studentName" },
    {
      title: "校区",
      dataIndex: "campusName",
      render: (v?: string) => v || "—",
    },
    {
      title: "金额",
      dataIndex: "totalAmount",
      align: "right",
      render: (value?: number) =>
        value == null ? "—" : `${Number(value).toFixed(2)} 元`,
    },
    {
      title: "签署日期",
      dataIndex: "signedOn",
      render: (value?: string) => value ?? "待签",
    },
    {
      title: "打印次数",
      dataIndex: "printCount",
      align: "right",
      render: (value?: number) => value ?? 0,
    },
    {
      title: "创建时间",
      dataIndex: "createdAt",
      render: (value?: string) => value?.slice(0, 16).replace("T", " ") ?? "—",
    },
    {
      title: "操作",
      width: canPrecontract ? 110 : 70,
      render: (_: unknown, row: ArchiveItem) =>
        row.kind === "PRE" && !row.convertedContractId && canPrecontract ? (
          <Button
            size="small"
            loading={converting === row.id}
            onClick={() => void convert(row)}
          >
            转正式
          </Button>
        ) : (
          <span>—</span>
        ),
    },
  ];

  return (
    <Page>
      <PageHeader
        title="合同档案"
        description="预合同不占正式号段；转正式后生成正式合同与正式编号，一份预合同只能转换一次。"
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 220 }}
            allowClear
            placeholder="全部可读学校"
            value={schoolId}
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
        <Select
          aria-label="合同类型"
          style={{ width: 140 }}
          allowClear
          placeholder="全部类型"
          value={kind}
          options={[
            { value: "PRE", label: "预合同" },
            { value: "FORMAL", label: "正式合同" },
          ]}
          onChange={(value) => {
            setKind(value);
            setPage(0);
          }}
        />
        <Select
          aria-label="合同状态"
          style={{ width: 140 }}
          allowClear
          placeholder="全部状态"
          value={status}
          options={[
            { value: "DRAFT", label: "待签" },
            { value: "SIGNED", label: "已签" },
            { value: "CONVERTED", label: "已转正式" },
          ]}
          onChange={(value) => {
            setStatus(value);
            setPage(0);
          }}
        />
        <Input.Search
          aria-label="搜索合同"
          style={{ width: 260 }}
          allowClear
          placeholder="合同编号、外部编号或学员姓名"
          value={keyword}
          onChange={(event) => setKeyword(event.target.value)}
          onSearch={(value) => {
            setSearch(value.trim());
            setPage(0);
          }}
        />
        <Button
          onClick={() => {
            if (!globalSchool) setSchoolId(undefined);
            setKind(undefined);
            setStatus(undefined);
            setKeyword("");
            setSearch("");
            setPage(0);
          }}
        >
          重置
        </Button>
      </Toolbar>
      {message ? <Alert type="success" showIcon title={message} /> : null}
      {error ? <Alert type="error" showIcon title={error} /> : null}
      <Panel
        ariaLabel="合同档案"
        footer={
          archives.isSuccess && (
            <TableFooter
              total={archives.data?.total ?? 0}
              page={page}
              pageSize={PAGE_SIZE}
              onChange={setPage}
              noun="合同"
            />
          )
        }
      >
        {archives.error ? (
          <StateBlock
            title="合同档案加载失败"
            hint={archives.error.message}
            action={
              <Button onClick={() => void archives.refetch()}>重试</Button>
            }
          />
        ) : (
          <Table
            scroll={{ x: 1000 }}
            rowKey="id"
            size="middle"
            loading={archives.isPending}
            dataSource={items}
            columns={columns}
            pagination={false}
            locale={{
              emptyText: (
                <StateBlock
                  title={filtered ? "没有符合条件的合同" : "还没有合同档案"}
                  hint={
                    filtered
                      ? "调整学校、类型、状态或关键词后重试。"
                      : "在报名审核页生成合同或预合同后，这里会出现记录。"
                  }
                  action={
                    filtered ? (
                      <Button
                        onClick={() => {
                          if (!globalSchool) setSchoolId(undefined);
                          setKind(undefined);
                          setStatus(undefined);
                          setKeyword("");
                          setSearch("");
                          setPage(0);
                        }}
                      >
                        清空筛选
                      </Button>
                    ) : undefined
                  }
                />
              ),
            }}
          />
        )}
      </Panel>
    </Page>
  );
}
