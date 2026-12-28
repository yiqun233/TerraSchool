import { useSchoolId } from "../../app/school";
import {
  Alert,
  Button,
  Input,
  Modal,
  Radio,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { useState, useEffect } from "react";
import { useQuery } from "@tanstack/react-query";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { Page, PageHeader, Panel, StateBlock } from "../../shared/ui/Page";
import { useSession } from "../../app/session";
import { CustomerSchoolSelect, useCustomerSchools } from "./customerSchools";

type Request = components["schemas"]["CustomerAccessRequest"];
type Kind = "transfer" | "share";

const STATUS_LABEL: Record<string, string> = {
  PENDING: "待审批",
  APPROVED: "已通过",
  REJECTED: "已驳回",
  WITHDRAWN: "已撤回",
  EXPIRED: "已过期",
};

/**
 * 公转私与共享申请的统一办理页。
 *
 * 列表口径由接口决定：审核人看全校，申请人只看本人提交；因此前端不额外过滤，
 * 只在「待审批」行显示审批按钮、在本人待审批行显示撤回按钮。
 */
export function CustomerAccessRequestsWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { session } = useSession();
  const schools = useCustomerSchools(onUnauthorized);
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const current = schoolId ?? schools.schools[0]?.id;
  const [kind, setKind] = useState<Kind>("transfer");
  const [status, setStatus] = useState<string | undefined>("PENDING");
  const [page, setPage] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [decisionTarget, setDecisionTarget] = useState<{
    request: Request;
    approve: boolean;
  } | null>(null);
  const [decisionReason, setDecisionReason] = useState("");

  useEffect(() => {
    setDecisionTarget(null);
    setDecisionReason("");
    setError("");
    setPage(0);
  }, [current, kind]);

  const list = useQuery({
    queryKey: ["customer-access-requests", current, kind, status, page],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const path =
        kind === "transfer"
          ? "/api/admissions/customers/transfer-requests"
          : "/api/admissions/customers/share-requests";
      const { data, response } = await api.GET(path, {
        params: {
          query: {
            schoolId: current!,
            status: status || undefined,
            page,
            size: 20,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (
        !response.ok ||
        !data ||
        data.items?.some((row) => row.kind?.toLowerCase() !== kind)
      )
        throw new Error("无法读取申请列表，请核对权限。");
      return data;
    },
  });

  async function decide() {
    if (!decisionTarget) return;
    if (!decisionTarget.approve && !decisionReason.trim()) {
      setError("驳回必须写明原因。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const path =
        decisionTarget.request.kind?.toUpperCase() === "TRANSFER"
          ? "/api/admissions/customers/transfer-requests/{id}/decision"
          : "/api/admissions/customers/share-requests/{id}/decision";
      const { response } = await api.POST(path, {
        params: { path: { id: decisionTarget.request.id! } },
        headers: { [token.headerName!]: token.token! },
        body: {
          expectedVersion: decisionTarget.request.version ?? 0,
          approve: decisionTarget.approve,
          reason: decisionReason.trim() || undefined,
        },
      });
      if (!response.ok) {
        setError(
          response.status === 409
            ? "申请状态已变化，请刷新后重新处理。"
            : "审批失败，请核对权限与申请状态。",
        );
        return;
      }
      setDecisionTarget(null);
      setDecisionReason("");
      void list.refetch();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "审批失败");
    } finally {
      setBusy(false);
    }
  }

  async function withdraw(request: Request) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const path =
        request.kind?.toUpperCase() === "TRANSFER"
          ? "/api/admissions/customers/transfer-requests/{id}/withdraw"
          : "/api/admissions/customers/share-requests/{id}/withdraw";
      const { response } = await api.POST(path, {
        params: { path: { id: request.id! } },
        headers: { [token.headerName!]: token.token! },
        body: { expectedVersion: request.version ?? 0 },
      });
      if (!response.ok) {
        setError("撤回失败，申请可能已处理。");
        return;
      }
      void list.refetch();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "撤回失败");
    } finally {
      setBusy(false);
    }
  }

  const items = list.error ? [] : (list.data?.items ?? []);

  return (
    <Page>
      <PageHeader
        title="公转私与共享申请"
        description="公转私是把公海客户转到本人名下；共享是把本人客户限时共享给同事。审批通过后立即生效，申请人可撤回待审批申请。"
      />
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Panel ariaLabel="申请筛选">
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
          <Radio.Group
            value={kind}
            onChange={(event) => {
              setKind(event.target.value as Kind);
              setPage(0);
            }}
            options={[
              { value: "transfer", label: "公转私" },
              { value: "share", label: "共享" },
            ]}
            optionType="button"
          />
          <Select
            aria-label="状态"
            allowClear
            style={{ width: 140 }}
            placeholder="全部状态"
            value={status}
            options={Object.entries(STATUS_LABEL).map(([value, label]) => ({
              value,
              label,
            }))}
            onChange={(value) => {
              setStatus(value);
              setPage(0);
            }}
          />
          <Button onClick={() => void list.refetch()} loading={list.isFetching}>
            刷新
          </Button>
        </Space>
      </Panel>
      <Panel ariaLabel="申请列表">
        {schools.error || list.error ? (
          <StateBlock
            title="申请列表加载失败"
            hint={(schools.error ?? list.error)?.message}
            action={<Button onClick={() => void list.refetch()}>重试</Button>}
          />
        ) : (
          <Table<Request>
            scroll={{ x: 980 }}
            rowKey={(row) => row.id!}
            loading={list.isFetching}
            dataSource={items}
            pagination={false}
            locale={{ emptyText: "当前筛选下没有申请" }}
            columns={[
              { title: "客户", dataIndex: "customerName" },
              { title: "联系电话", dataIndex: "maskedPhone" },
              { title: "申请人", dataIndex: "applicantName" },
              {
                title: "目标",
                render: (_, row) =>
                  row.kind?.toUpperCase() === "TRANSFER"
                    ? (row.targetOwnerName ?? "—")
                    : (row.shareTargets ?? [])
                        .map((target) => target.name)
                        .filter(Boolean)
                        .join("、") || "—",
              },
              { title: "事由", dataIndex: "reason", ellipsis: true },
              {
                title: "状态",
                dataIndex: "status",
                render: (value: string | undefined) => (
                  <Tag color={value === "PENDING" ? "processing" : undefined}>
                    {STATUS_LABEL[value ?? ""] ?? value ?? "—"}
                  </Tag>
                ),
              },
              { title: "申请时间", dataIndex: "createdAt" },
              {
                title: "有效期至",
                dataIndex: "requestedUntil",
                render: (value: string | null | undefined) => value ?? "—",
              },
              {
                title: "操作",
                render: (_, row) => {
                  const pending = row.status === "PENDING";
                  const mine = row.applicantId === session.accountId;
                  return pending ? (
                    <Space>
                      <Button
                        size="small"
                        type="primary"
                        disabled={busy || mine}
                        onClick={() => {
                          setDecisionTarget({ request: row, approve: true });
                          setDecisionReason("");
                        }}
                      >
                        批准
                      </Button>
                      <Button
                        size="small"
                        danger
                        disabled={busy || mine}
                        onClick={() => {
                          setDecisionTarget({ request: row, approve: false });
                          setDecisionReason("");
                        }}
                      >
                        驳回
                      </Button>
                      {mine ? (
                        <Button
                          size="small"
                          disabled={busy}
                          onClick={() => void withdraw(row)}
                        >
                          撤回
                        </Button>
                      ) : null}
                    </Space>
                  ) : (
                    <Typography.Text type="secondary">—</Typography.Text>
                  );
                },
              },
            ]}
          />
        )}
        <Space style={{ marginTop: 8 }}>
          <Button
            disabled={busy || page === 0}
            onClick={() => setPage(page - 1)}
          >
            上一页
          </Button>
          <Typography.Text type="secondary">第 {page + 1} 页</Typography.Text>
          <Button
            disabled={busy || !list.data?.hasMore}
            onClick={() => setPage(page + 1)}
          >
            下一页
          </Button>
        </Space>
      </Panel>
      <Modal
        open={!!decisionTarget}
        title={decisionTarget?.approve ? "批准申请" : "驳回申请"}
        onCancel={() => setDecisionTarget(null)}
        onOk={() => void decide()}
        okText={decisionTarget?.approve ? "确认批准" : "确认驳回"}
        okButtonProps={{ loading: busy }}
      >
        <Space direction="vertical" style={{ width: "100%" }}>
          <Typography.Text>
            客户：{decisionTarget?.request.customerName}（
            {decisionTarget?.request.maskedPhone}）
          </Typography.Text>
          <Input.TextArea
            aria-label="审批意见"
            rows={3}
            maxLength={200}
            placeholder={
              decisionTarget?.approve ? "审批意见（可选）" : "请写明驳回原因"
            }
            value={decisionReason}
            onChange={(event) => setDecisionReason(event.target.value)}
          />
        </Space>
      </Modal>
    </Page>
  );
}
