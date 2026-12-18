import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  Panel,
  StatStrip,
  StateBlock,
  StatusTag,
} from "../../shared/ui/Page";
import { newRequestId } from "../../shared/ids";
import { CustomerSchoolSelect, useCustomerSchools } from "./customerSchools";

type Campaign = components["schemas"]["Campaign"];
type CampaignSummary = components["schemas"]["CampaignSummary"];

const STATUS_LABEL: Record<string, string> = {
  PLANNED: "计划中",
  ACTIVE: "进行中",
  CLOSED: "已结束",
};

const STATUS_TONE: Record<string, "ok" | "warn" | "neutral"> = {
  PLANNED: "warn",
  ACTIVE: "ok",
  CLOSED: "neutral",
};

function amount(value: number | undefined | null) {
  if (value === undefined || value === null) return "—";
  return Number(value).toFixed(2);
}

function percent(value: number | undefined | null) {
  if (value === undefined || value === null) return "—";
  return `${(Number(value) * 100).toFixed(2)}%`;
}

/**
 * 市场活动与成本核算：活动只记预算与实际两列，转化与单客成本点开活动时实时汇总。
 * 编辑一律带 expectedVersion，页面被别人改过时提示重新读取而不是覆盖。
 */
export function CampaignWorkspace({
  onUnauthorized,
  grantedActions,
}: {
  onUnauthorized: () => void;
  grantedActions?: string[];
}) {
  const client = useQueryClient();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [statusFilter, setStatusFilter] = useState<string>("ALL");
  const [createOpen, setCreateOpen] = useState(false);
  const [editTarget, setEditTarget] = useState<Campaign | null>(null);
  const [detailId, setDetailId] = useState<string | null>(null);
  const [notice, setNotice] = useState("");
  const schools = useCustomerSchools(onUnauthorized);
  const current = schoolId ?? schools.schools[0]?.id;
  const canMaintain = grantedActions
    ? grantedActions.includes("CAMPAIGN_MAINTAIN")
    : true;

  const list = useQuery({
    queryKey: ["campaigns", current, statusFilter],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/admissions/campaigns", {
        params: {
          query: {
            schoolId: current!,
            status: statusFilter === "ALL" ? undefined : statusFilter,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (response.status === 403)
        throw new Error("当前账号没有该学校的市场活动查看权限。");
      if (!response.ok || !data)
        throw new Error("无法读取市场活动，请稍后重试。");
      return data;
    },
  });

  const summary = useQuery({
    queryKey: ["campaign-summary", detailId],
    enabled: !!detailId,
    queryFn: async ({ signal }): Promise<CampaignSummary> => {
      const { data, response } = await api.GET(
        "/api/admissions/campaigns/{id}/summary",
        { params: { path: { id: detailId! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取活动汇总，请稍后重试。");
      return data;
    },
  });

  const columns = [
    {
      title: "活动",
      dataIndex: "name",
      render: (value: string, row: Campaign) => (
        <Button
          type="link"
          style={{ padding: 0 }}
          onClick={() => setDetailId(row.id!)}
        >
          {value}
        </Button>
      ),
    },
    {
      title: "渠道",
      dataIndex: "channelName",
      render: (value: string | undefined | null) => value ?? "未登记渠道",
    },
    {
      title: "起止",
      dataIndex: "startDate",
      render: (_: string, row: Campaign) =>
        `${row.startDate} 至 ${row.endDate}`,
    },
    {
      title: "状态",
      dataIndex: "status",
      render: (value: string) => (
        <StatusTag tone={STATUS_TONE[value] ?? "neutral"}>
          {STATUS_LABEL[value] ?? value}
        </StatusTag>
      ),
    },
    {
      title: "预算",
      dataIndex: "budgetAmount",
      align: "right" as const,
      render: (value: number) => amount(value),
    },
    {
      title: "实际成本",
      dataIndex: "actualAmount",
      align: "right" as const,
      render: (value: number) => amount(value),
    },
    {
      title: "参与人数",
      dataIndex: "participantCount",
      align: "right" as const,
    },
    {
      title: "负责人",
      dataIndex: "ownerName",
      render: (value: string | undefined | null) => value ?? "—",
    },
    {
      title: "操作",
      key: "actions",
      render: (_: unknown, row: Campaign) => (
        <Space size="small">
          <Button type="link" size="small" onClick={() => setDetailId(row.id!)}>
            转化汇总
          </Button>
          {canMaintain ? (
            <Button type="link" size="small" onClick={() => setEditTarget(row)}>
              编辑
            </Button>
          ) : null}
        </Space>
      ),
    },
  ];

  if (schools.isLoading) {
    return (
      <Page>
        <PageHeader
          title="市场活动"
          description="活动预算、实际成本与转化回看"
        />
        <Panel>
          <StateBlock title="正在读取学校范围…" />
        </Panel>
      </Page>
    );
  }
  if (schools.error) {
    return (
      <Page>
        <PageHeader
          title="市场活动"
          description="活动预算、实际成本与转化回看"
        />
        <Panel>
          <StateBlock
            title="无法读取学校范围"
            hint="请确认账号已被授权到学校，或联系管理员处理。根据权限不同，这里可能只显示部分学校。"
          />
        </Panel>
      </Page>
    );
  }

  return (
    <Page>
      <PageHeader
        title="市场活动"
        description="按活动记录预算与实际成本，点开活动查看登记、有效咨询、转学员与单客成本。"
        actions={
          canMaintain ? (
            <Button type="primary" onClick={() => setCreateOpen(true)}>
              新建活动
            </Button>
          ) : null
        }
      />
      <Panel ariaLabel="筛选条件">
        <Space wrap>
          {!globalSchool && (
            <CustomerSchoolSelect
              schools={schools.schools}
              value={current}
              onChange={setSchoolId}
            />
          )}
          <Select
            aria-label="活动状态"
            style={{ minWidth: 160 }}
            value={statusFilter}
            onChange={setStatusFilter}
            options={[
              { value: "ALL", label: "全部状态" },
              { value: "PLANNED", label: "计划中" },
              { value: "ACTIVE", label: "进行中" },
              { value: "CLOSED", label: "已结束" },
            ]}
          />
        </Space>
      </Panel>
      {notice ? <Alert type="success" title={notice} showIcon /> : null}
      {detailId ? (
        <Panel
          ariaLabel="活动转化汇总"
          head={
            <Typography.Text strong>
              {summary.data?.name ?? "活动"} · 转化汇总
            </Typography.Text>
          }
          headEnd={
            <Button size="small" onClick={() => setDetailId(null)}>
              收起
            </Button>
          }
        >
          {summary.isError ? (
            <StateBlock
              title="无法读取活动汇总"
              hint="可能没有该活动的查看权限，请先切换学校或稍后重试。"
            />
          ) : summary.data ? (
            <Space direction="vertical" style={{ width: "100%" }} size="middle">
              <StatStrip
                items={[
                  {
                    label: "登记客户数",
                    value: summary.data.registeredCustomers ?? 0,
                  },
                  {
                    label: "有效咨询数",
                    value: summary.data.effectiveConsultCustomers ?? 0,
                  },
                  {
                    label: "转学员数",
                    value: summary.data.convertedCustomers ?? 0,
                  },
                  {
                    label: "转化率",
                    value: percent(summary.data.conversionRate),
                  },
                ]}
              />
              <StatStrip
                items={[
                  { label: "预算", value: amount(summary.data.budgetAmount) },
                  {
                    label: "实际成本",
                    value: amount(summary.data.actualAmount),
                  },
                  {
                    label: "单客成本",
                    value: amount(summary.data.costPerCustomer),
                    detail: "实际成本 ÷ 登记客户数",
                  },
                ]}
              />
            </Space>
          ) : (
            <StateBlock title="正在汇总活动数据…" />
          )}
        </Panel>
      ) : null}
      <Panel ariaLabel="活动列表">
        {list.isError ? (
          <StateBlock
            title="无法读取市场活动"
            hint={(list.error as Error).message}
          />
        ) : (
          <Table<Campaign>
            scroll={{ x: 960 }}
            rowKey={(row) => row.id!}
            loading={list.isLoading}
            dataSource={list.data ?? []}
            columns={columns}
            pagination={false}
            locale={{ emptyText: "该范围还没有市场活动。" }}
          />
        )}
      </Panel>
      {createOpen && current ? (
        <CampaignForm
          schoolId={current}
          onClose={() => setCreateOpen(false)}
          onSaved={(campaign) => {
            setCreateOpen(false);
            setNotice(`已创建活动「${campaign.name}」。`);
            void client.invalidateQueries({ queryKey: ["campaigns"] });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {editTarget ? (
        <CampaignEditForm
          campaign={editTarget}
          onClose={() => setEditTarget(null)}
          onSaved={(campaign) => {
            setEditTarget(null);
            setNotice(`已更新活动「${campaign.name}」。`);
            void client.invalidateQueries({ queryKey: ["campaigns"] });
            void client.invalidateQueries({ queryKey: ["campaign-summary"] });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}

/** 新建活动：请求号在弹窗打开时固定，失败重试不会重复建活动。 */
function CampaignForm({
  schoolId,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  schoolId: string;
  onClose: () => void;
  onSaved: (campaign: Campaign) => void;
  onUnauthorized: () => void;
}) {
  const [requestId] = useState(() => newRequestId());
  const [name, setName] = useState("");
  const [channelId, setChannelId] = useState<string | undefined>();
  const [startDate, setStartDate] = useState("");
  const [endDate, setEndDate] = useState("");
  const [budget, setBudget] = useState<number | null>(null);
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const channels = useQuery({
    queryKey: ["campaign-channel-options", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/admissions/channels", {
        params: { query: { schoolId, page: 0, size: 100 } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data) return null;
      return data;
    },
  });

  async function save() {
    if (!name.trim()) {
      setError("请填写活动名称。");
      return;
    }
    if (!startDate || !endDate) {
      setError("请填写活动开始与结束日期。");
      return;
    }
    if (budget === null) {
      setError("请填写活动预算。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST("/api/admissions/campaigns", {
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId,
          schoolId,
          name: name.trim(),
          channelId,
          startDate,
          endDate,
          budgetAmount: budget,
          note: note.trim() || undefined,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setError(
          response.status === 403
            ? "当前账号没有该学校的市场活动维护权限。"
            : response.status === 409
              ? "活动名称在本校重复，或请求内容与上次不一致，请调整后重试。"
              : "创建失败，请核对填写内容。",
        );
        return;
      }
      onSaved(data);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "创建失败");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title="新建市场活动"
      onCancel={onClose}
      width={560}
      footer={[
        <Button key="cancel" onClick={onClose} disabled={busy}>
          取消
        </Button>,
        <Button
          key="save"
          type="primary"
          loading={busy}
          onClick={() => void save()}
        >
          创建
        </Button>,
      ]}
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Space direction="vertical" style={{ width: "100%" }} size="middle">
        <div>
          <Typography.Text type="secondary">活动名称</Typography.Text>
          <Input
            aria-label="活动名称"
            style={{ marginTop: 4 }}
            maxLength={120}
            value={name}
            placeholder="例如：暑期地推"
            onChange={(event) => setName(event.target.value)}
          />
        </div>
        <div>
          <Typography.Text type="secondary">投放渠道（可选）</Typography.Text>
          <Select
            aria-label="投放渠道"
            style={{ width: "100%", marginTop: 4 }}
            allowClear
            loading={channels.isLoading}
            value={channelId}
            placeholder="未指定渠道"
            options={(channels.data?.items ?? []).map((item) => ({
              value: item.id!,
              label: item.name ?? "未命名渠道",
            }))}
            onChange={setChannelId}
          />
        </div>
        <Space>
          <div>
            <Typography.Text type="secondary">开始日期</Typography.Text>
            <Input
              aria-label="开始日期"
              type="date"
              style={{ marginTop: 4 }}
              value={startDate}
              onChange={(event) => setStartDate(event.target.value)}
            />
          </div>
          <div>
            <Typography.Text type="secondary">结束日期</Typography.Text>
            <Input
              aria-label="结束日期"
              type="date"
              style={{ marginTop: 4 }}
              value={endDate}
              onChange={(event) => setEndDate(event.target.value)}
            />
          </div>
        </Space>
        <div>
          <Typography.Text type="secondary">预算（元）</Typography.Text>
          <InputNumber
            aria-label="预算"
            style={{ width: "100%", marginTop: 4 }}
            min={0}
            precision={2}
            value={budget}
            onChange={(value) => setBudget(value)}
          />
        </div>
        <div>
          <Typography.Text type="secondary">备注（可选）</Typography.Text>
          <Input.TextArea
            aria-label="备注"
            style={{ marginTop: 4 }}
            rows={2}
            maxLength={500}
            value={note}
            onChange={(event) => setNote(event.target.value)}
          />
        </div>
      </Space>
    </Modal>
  );
}

/** 编辑活动：只允许改实际成本、状态、参与人数、备注与名称；版本号取打开时的快照。 */
function CampaignEditForm({
  campaign,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  campaign: Campaign;
  onClose: () => void;
  onSaved: (campaign: Campaign) => void;
  onUnauthorized: () => void;
}) {
  const [requestId] = useState(() => newRequestId());
  const [name, setName] = useState(campaign.name ?? "");
  const [actualAmount, setActualAmount] = useState<number | null>(
    campaign.actualAmount === undefined || campaign.actualAmount === null
      ? null
      : Number(campaign.actualAmount),
  );
  const [status, setStatus] = useState(campaign.status ?? "PLANNED");
  const [participantCount, setParticipantCount] = useState<number | null>(
    campaign.participantCount ?? 0,
  );
  const [note, setNote] = useState(campaign.note ?? "");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function save() {
    if (!name.trim()) {
      setError("请填写活动名称。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.PUT(
        "/api/admissions/campaigns/{id}",
        {
          params: { path: { id: campaign.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            expectedVersion: campaign.version ?? 0,
            actualAmount: actualAmount ?? undefined,
            status,
            participantCount: participantCount ?? undefined,
            note,
            name: name.trim(),
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setError(
          response.status === 409
            ? "活动已被他人修改，请关闭后重新打开再保存。"
            : "保存失败，请核对填写内容。",
        );
        return;
      }
      onSaved(data);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "保存失败");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={`编辑活动 · ${campaign.name}`}
      onCancel={onClose}
      width={560}
      footer={[
        <Button key="cancel" onClick={onClose} disabled={busy}>
          取消
        </Button>,
        <Button
          key="save"
          type="primary"
          loading={busy}
          onClick={() => void save()}
        >
          保存
        </Button>,
      ]}
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Space direction="vertical" style={{ width: "100%" }} size="middle">
        <div>
          <Typography.Text type="secondary">活动名称</Typography.Text>
          <Input
            aria-label="活动名称"
            style={{ marginTop: 4 }}
            maxLength={120}
            value={name}
            onChange={(event) => setName(event.target.value)}
          />
        </div>
        <div>
          <Typography.Text type="secondary">状态</Typography.Text>
          <Select
            aria-label="活动状态"
            style={{ width: "100%", marginTop: 4 }}
            value={status}
            options={[
              { value: "PLANNED", label: "计划中" },
              { value: "ACTIVE", label: "进行中" },
              { value: "CLOSED", label: "已结束" },
            ]}
            onChange={setStatus}
          />
        </div>
        <div>
          <Typography.Text type="secondary">实际成本（元）</Typography.Text>
          <InputNumber
            aria-label="实际成本"
            style={{ width: "100%", marginTop: 4 }}
            min={0}
            precision={2}
            value={actualAmount}
            onChange={(value) => setActualAmount(value)}
          />
        </div>
        <div>
          <Typography.Text type="secondary">参与人数</Typography.Text>
          <InputNumber
            aria-label="参与人数"
            style={{ width: "100%", marginTop: 4 }}
            min={0}
            precision={0}
            value={participantCount}
            onChange={(value) => setParticipantCount(value)}
          />
        </div>
        <div>
          <Typography.Text type="secondary">备注（清空即删除）</Typography.Text>
          <Input.TextArea
            aria-label="备注"
            style={{ marginTop: 4 }}
            rows={2}
            maxLength={500}
            value={note}
            onChange={(event) => setNote(event.target.value)}
          />
        </div>
      </Space>
    </Modal>
  );
}
