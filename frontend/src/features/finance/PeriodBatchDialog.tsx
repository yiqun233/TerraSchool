import { useState } from "react";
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
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";

type FinanceSchool = components["schemas"]["FinanceSchoolOption"];
type PeriodPreview = components["schemas"]["PeriodLockPreview"];
type PeriodResult = components["schemas"]["PeriodBatchResult"];
type PeriodBatchItem = NonNullable<PeriodResult["items"]>[number];
type PeriodTarget = components["schemas"]["PeriodTarget"];
const MAX_BATCH_TARGETS = 100;

function statusLabel(status?: string) {
  return status === "LOCKED" ? "已锁定" : status === "OPEN" ? "开放" : "未知";
}

function codeLabel(code?: string) {
  switch (code) {
    case "FORBIDDEN":
      return "无该校权限";
    case "PERIOD_NOT_LOCKED":
      return "期间已开放";
    case "VERSION_CONFLICT":
      return "期间状态已变化，请重新预览";
    case "PERIOD_LOCKED":
      return "期间已锁定";
    case "INVALID_REQUEST":
      return "输入无效";
    default:
      return code ?? "操作失败";
  }
}

/** 批量处理多个学校月份，并逐项展示预览及最终结果。 */
export function PeriodBatchDialog({
  schools,
  initialSchoolId,
  onUnauthorized,
  onClose,
  onDone,
}: {
  schools: FinanceSchool[];
  initialSchoolId?: string;
  onUnauthorized: () => void;
  onClose: () => void;
  onDone: () => void;
}) {
  const preferredSchool =
    schools.find((school) => school.id === initialSchoolId && school.canLock) ??
    schools.find((school) => school.canLock);
  const [operation, setOperation] = useState<"LOCK" | "UNLOCK">("LOCK");
  const [schoolIds, setSchoolIds] = useState<string[]>(
    preferredSchool ? [preferredSchool.id!] : [],
  );
  const [year, setYear] = useState(String(new Date().getFullYear()));
  const [periods, setPeriods] = useState<string[]>([]);
  const [reason, setReason] = useState("");
  const [preview, setPreview] = useState<PeriodPreview[] | null>(null);
  const [result, setResult] = useState<PeriodResult | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const selectableSchools = schools.filter((school) =>
    operation === "LOCK" ? school.canLock : school.canUnlock,
  );
  const targets: PeriodTarget[] = (preview ?? []).flatMap((item) => {
    const current = item.period;
    if (!current?.schoolId || !current.period) return [];
    return [
      {
        schoolId: current.schoolId,
        period: current.period,
        expectedVersion: current.version ?? 0,
      },
    ];
  });
  const targetCount = schoolIds.length * periods.length;
  const targetLimitExceeded = targetCount > MAX_BATCH_TARGETS;
  const monthOptions = Array.from({ length: 12 }, (_, index) => {
    const month = String(index + 1).padStart(2, "0");
    return { value: `${year}-${month}`, label: `${year}-${month}` };
  });

  async function loadPreview() {
    if (!schoolIds.length || !periods.length) {
      setError("请选择学校和月份后再预览。");
      return;
    }
    if (targetLimitExceeded) {
      setError(
        `一次最多处理 ${MAX_BATCH_TARGETS} 个学校月份，请缩小选择范围。`,
      );
      return;
    }
    if (!/^\d{4}$/.test(year)) {
      setError("年份须为四位数字。");
      return;
    }
    setBusy(true);
    setError("");
    setResult(null);
    try {
      const { data, response } = await api.POST(
        "/api/finance/periods/batch-preview",
        { body: { schoolIds, periods } },
      );
      if (response.status === 401) {
        onUnauthorized();
        setError("登录已失效，请重新登录。");
        return;
      }
      if (!response.ok || !data) throw new Error("无法读取批量锁月预览。");
      setPreview(data);
    } catch (cause) {
      setPreview(null);
      setError(cause instanceof Error ? cause.message : "预览失败，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function apply() {
    if (!preview || !targets.length) return;
    if (!reason.trim()) {
      setError("请填写本次批量操作原因。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const path =
        operation === "LOCK"
          ? "/api/finance/periods/batch-lock"
          : "/api/finance/periods/batch-unlock";
      const { data, response } = await api.POST(path, {
        headers: { [token.headerName!]: token.token! },
        body: { reason: reason.trim(), items: targets },
      });
      if (response.status === 401) {
        onUnauthorized();
        setError("登录已失效，请重新登录。");
        return;
      }
      if (!response.ok || !data)
        throw new Error("批量操作未完成，请检查权限后重试。");
      setResult(data);
      onDone();
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="批量锁定 / 解锁财务月份"
      open
      width={820}
      onCancel={onClose}
      keyboard={!busy}
      closable={!busy}
      mask={{ closable: !busy }}
      footer={null}
    >
      <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
        <Radio.Group
          value={operation}
          onChange={(event) => {
            setOperation(event.target.value);
            setSchoolIds([]);
            setPreview(null);
            setResult(null);
          }}
          optionType="button"
          buttonStyle="solid"
        >
          <Radio.Button value="LOCK">批量锁定</Radio.Button>
          <Radio.Button value="UNLOCK">批量解锁</Radio.Button>
        </Radio.Group>
        <Select
          mode="multiple"
          aria-label="批量处理学校"
          placeholder="选择一个或多个学校"
          value={schoolIds}
          options={selectableSchools.map((school) => ({
            value: school.id,
            label: school.name,
          }))}
          onChange={(value) => {
            setSchoolIds(value);
            setPreview(null);
            setResult(null);
          }}
        />
        <Input
          aria-label="批量处理年份"
          type="number"
          min={1900}
          max={2100}
          value={year}
          onChange={(event) => {
            setYear(event.target.value);
            setPeriods([]);
            setPreview(null);
            setResult(null);
          }}
          prefix="年份"
        />
        <Select
          mode="multiple"
          aria-label="批量处理月份"
          placeholder="选择月份，可跨多个月"
          value={periods}
          options={monthOptions}
          onChange={(value) => {
            setPeriods(value);
            setPreview(null);
            setResult(null);
          }}
        />
        <Input
          aria-label="批量操作原因"
          maxLength={200}
          value={reason}
          onChange={(event) => setReason(event.target.value)}
          placeholder="填写本次操作原因"
        />
        <Space>
          <Button
            onClick={() => void loadPreview()}
            loading={busy}
            disabled={targetLimitExceeded}
          >
            生成预览
          </Button>
          <Button
            type="primary"
            danger={operation === "LOCK"}
            disabled={!preview || !preview.length || busy}
            loading={busy}
            onClick={() => void apply()}
          >
            确认{operation === "LOCK" ? "批量锁定" : "批量解锁"}
          </Button>
        </Space>
        {targetLimitExceeded ? (
          <Alert
            type="warning"
            showIcon
            title={`当前选择 ${targetCount} 个学校月份，单次最多 ${MAX_BATCH_TARGETS} 个。`}
          />
        ) : null}
        {error ? <Alert type="error" showIcon title={error} /> : null}
        {preview ? (
          <>
            <Typography.Text strong>逐校逐月预览</Typography.Text>
            <Table
              size="small"
              rowKey={(item) =>
                `${item.period?.schoolId}-${item.period?.period}`
              }
              pagination={false}
              dataSource={preview}
              columns={[
                {
                  title: "学校",
                  dataIndex: ["period", "schoolId"],
                  render: (id: string) =>
                    schools.find((school) => school.id === id)?.name ?? id,
                },
                { title: "月份", dataIndex: ["period", "period"] },
                {
                  title: "当前状态",
                  dataIndex: ["period", "status"],
                  render: (status: string) => statusLabel(status),
                },
                {
                  title: "锁前待办",
                  dataIndex: "pendingWork",
                  render: (items: PeriodPreview["pendingWork"]) => {
                    const pending = (items ?? []).filter(
                      (item) => (item.count ?? 0) > 0,
                    );
                    return pending.length
                      ? pending
                          .map(
                            (item) =>
                              `${item.label ?? item.code ?? "待办"} ${item.count ?? 0} 项`,
                          )
                          .join("；")
                      : "无可见待办";
                  },
                },
              ]}
            />
          </>
        ) : null}
        {result ? (
          <>
            <Alert
              type={result.failed ? "warning" : "success"}
              showIcon
              title={`已完成 ${result.succeeded} 项，失败 ${result.failed} 项`}
              description="每个学校月份独立处理，可按结果修正权限或重新预览后操作。"
            />
            <Table
              size="small"
              rowKey={(item) => `${item.schoolId}-${item.period}`}
              pagination={false}
              dataSource={result.items ?? []}
              columns={[
                {
                  title: "学校",
                  dataIndex: "schoolId",
                  render: (id: string) =>
                    schools.find((school) => school.id === id)?.name ?? id,
                },
                { title: "月份", dataIndex: "period" },
                {
                  title: "结果",
                  dataIndex: "success",
                  render: (success: boolean) =>
                    success ? (
                      <Tag color="green">成功</Tag>
                    ) : (
                      <Tag color="red">失败</Tag>
                    ),
                },
                {
                  title: "说明",
                  render: (_: unknown, item: PeriodBatchItem) =>
                    item.success ? "已完成" : codeLabel(item.code),
                },
              ]}
            />
          </>
        ) : null}
        <Button onClick={onClose} disabled={busy}>
          关闭
        </Button>
      </Space>
    </Modal>
  );
}
