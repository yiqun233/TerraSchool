import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Form, Input, Space, Typography } from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

/** 学校上课时段模板：接口返回整表、说明与版本号（生成契约尚未包含该对象）。 */
type MinuteSpaceSetting = { beginMinute: number; endMinute: number };
type MinuteSpaceTemplateView = {
  items: MinuteSpaceSetting[];
  note?: string | null;
  version?: number;
};
type MinuteSpaceRow = { key: number; begin: string; end: string };

/** 分钟数转 HH:mm，供原生时间输入框显示。 */
function minuteText(minute: number) {
  const hours = Math.floor(minute / 60);
  const minutes = minute % 60;
  return `${String(hours).padStart(2, "0")}:${String(minutes).padStart(2, "0")}`;
}

/** HH:mm 转当天分钟数；空值或非法值返回 NaN，交给保存前校验。 */
function minuteValue(text: string) {
  const [hours, minutes] = text.split(":");
  if (hours === undefined || minutes === undefined) return Number.NaN;
  const value = Number(hours) * 60 + Number(minutes);
  return Number.isInteger(value) && value >= 0 && value <= 1440
    ? value
    : Number.NaN;
}

/**
 * 学校上课时段模板：整表替换，模板为空表示不限制。
 *
 * 保存前先在本地拦住重叠与起止倒置，再交给服务端复核；保存成功后重新拉取版本号，
 * 并让课表页的模板缓存失效，避免继续按旧模板分组。
 */
export function MinuteSpaceTab({
  schoolId,
  canMaintain,
  minutesPerHour,
  onError,
  onMessage,
  onUnauthorized,
}: {
  schoolId: string;
  canMaintain: boolean;
  minutesPerHour: number | undefined;
  onError: (message: string) => void;
  onMessage: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [rows, setRows] = useState<MinuteSpaceRow[]>([]);
  const [note, setNote] = useState("");
  const [version, setVersion] = useState(0);
  const [busy, setBusy] = useState(false);
  const nextKey = useRef(0);

  const template = useQuery({
    queryKey: ["minute-spaces", schoolId],
    queryFn: async ({ signal }): Promise<MinuteSpaceTemplateView> => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/minute-spaces",
        { params: { path: { schoolId } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取学校上课时段模板");
      return data as unknown as MinuteSpaceTemplateView;
    },
  });

  useEffect(() => {
    if (!template.data) return;
    nextKey.current = 0;
    setRows(
      template.data.items.map((item) => ({
        key: nextKey.current++,
        begin: minuteText(item.beginMinute),
        end: minuteText(item.endMinute),
      })),
    );
    setNote(template.data.note ?? "");
    setVersion(template.data.version ?? 0);
  }, [template.data]);

  function addRow() {
    const last = rows[rows.length - 1];
    const raw = last ? minuteValue(last.end) : 480;
    // 新段默认 45 分钟；起始最晚留在 23:15，保证结束时间不超过 24:00。
    const begin = Number.isNaN(raw) ? 480 : Math.min(raw, 1395);
    setRows([
      ...rows,
      {
        key: nextKey.current++,
        begin: minuteText(begin),
        end: minuteText(begin + 45),
      },
    ]);
  }

  async function save() {
    if (busy || !canMaintain) return;
    const items = rows.map((row) => ({
      beginMinute: minuteValue(row.begin),
      endMinute: minuteValue(row.end),
    }));
    if (
      items.some(
        (item) =>
          Number.isNaN(item.beginMinute) || Number.isNaN(item.endMinute),
      )
    ) {
      onError("请填写完整的开始时间与结束时间。");
      return;
    }
    const sorted = [...items].sort(
      (left, right) => left.beginMinute - right.beginMinute,
    );
    for (let index = 0; index < sorted.length; index += 1) {
      if (sorted[index].beginMinute >= sorted[index].endMinute) {
        onError("每段的结束时间必须晚于开始时间。");
        return;
      }
      if (
        index > 0 &&
        sorted[index].beginMinute < sorted[index - 1].endMinute
      ) {
        onError("时段之间不能重叠；首尾相接是允许的。");
        return;
      }
    }
    setBusy(true);
    onError("");
    try {
      const token = await csrf();
      const response = await fetch(
        `/api/teaching/schools/${schoolId}/minute-spaces`,
        {
          method: "PUT",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({
            requestId: newRequestId(),
            items: sorted,
            note: note.trim() ? note.trim() : null,
          }),
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 400) {
        onError("时段填写有误：请核对开始/结束时间、段数与是否重叠。");
        return;
      }
      if (response.status === 409) {
        onError("模板已被他人修改，请刷新后重试。");
        return;
      }
      if (!response.ok) {
        onError("保存失败：请核对课次维护权限。");
        return;
      }
      onMessage("学校上课时段模板已保存");
      await queryClient.invalidateQueries({
        queryKey: ["timetable-minute-spaces"],
      });
      await template.refetch();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  const minutes = minutesPerHour ?? 60;

  return (
    <div style={{ display: "grid", gap: 12 }}>
      <Alert
        type="info"
        showIcon
        title="模板为空表示不限制"
        description="设置后，新建、批量、平移、调课与补课的课次时间必须完整落在某一段模板内；自动排课会把模板外的时段标为不可用。"
      />
      <Typography.Text type="secondary">
        每课时折算 {minutes} 分钟，课次课时数 = 课次时长 ÷ {minutes}
        。折算规则在「排课策略」中调整，只影响之后新建的课次。当前模板版本：
        {version}。
      </Typography.Text>
      {template.isPending ? (
        <Typography.Text>正在读取学校上课时段模板…</Typography.Text>
      ) : template.isError ? (
        <Alert
          type="error"
          showIcon
          title={(template.error as Error).message}
        />
      ) : (
        <>
          {rows.length === 0 ? (
            <Typography.Text type="secondary">
              尚未设置任何时段：当前不限制上课时间。
            </Typography.Text>
          ) : null}
          {rows.map((row, index) => (
            <Space key={row.key} align="center" wrap>
              <Typography.Text>{`第 ${index + 1} 段`}</Typography.Text>
              <Input
                type="time"
                step={300}
                value={row.begin}
                style={{ width: 120 }}
                disabled={!canMaintain || busy}
                onChange={(event) =>
                  setRows(
                    rows.map((item) =>
                      item.key === row.key
                        ? { ...item, begin: event.target.value }
                        : item,
                    ),
                  )
                }
              />
              <Typography.Text>–</Typography.Text>
              <Input
                type="time"
                step={300}
                value={row.end}
                style={{ width: 120 }}
                disabled={!canMaintain || busy}
                onChange={(event) =>
                  setRows(
                    rows.map((item) =>
                      item.key === row.key
                        ? { ...item, end: event.target.value }
                        : item,
                    ),
                  )
                }
              />
              {canMaintain ? (
                <Button
                  danger
                  size="small"
                  disabled={busy}
                  onClick={() =>
                    setRows(rows.filter((item) => item.key !== row.key))
                  }
                >
                  删除
                </Button>
              ) : null}
            </Space>
          ))}
          {canMaintain ? (
            <Space wrap>
              <Button
                onClick={addRow}
                disabled={busy || rows.length >= 50}
                title="时间输入框按 5 分钟步进"
              >
                添加时段
              </Button>
              <Button type="primary" loading={busy} onClick={() => void save()}>
                保存模板
              </Button>
            </Space>
          ) : (
            <Typography.Text type="secondary">
              当前账号只能查看模板；修改需要该学校的课次维护权限。
            </Typography.Text>
          )}
          <Form layout="vertical">
            <Form.Item
              label="模板说明（可选，最多 200 字）"
              style={{ marginBottom: 0 }}
            >
              <Input.TextArea
                value={note}
                maxLength={200}
                rows={2}
                disabled={!canMaintain || busy}
                onChange={(event) => setNote(event.target.value)}
              />
            </Form.Item>
          </Form>
        </>
      )}
    </div>
  );
}
