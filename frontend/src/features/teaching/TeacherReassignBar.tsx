import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Popconfirm,
  Select,
  Space,
  Typography,
} from "antd";
import { businessError } from "../shared/commercial";
import { api, csrfHeaders } from "../../shared/http";
/** 教师模式批量改派：把某教师一周内的课次整体交给另一位教师。 */
export function TeacherReassignBar({
  schoolId,
  from,
  to,
  onDone,
}: {
  schoolId?: string;
  from: string;
  to: string;
  onDone: () => void;
}) {
  const { message } = AntApp.useApp();
  const [source, setSource] = useState<string>();
  const [target, setTarget] = useState<string>();
  const [busy, setBusy] = useState(false);
  const teachers = useQuery({
    queryKey: ["teaching-teachers", schoolId],
    enabled: Boolean(schoolId),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/teachers",
        {
          params: { path: { schoolId: schoolId! } },
          signal,
        },
      );
      if (!response.ok || !data) throw new Error("无法读取教师");
      return data;
    },
  });
  const options = (teachers.data ?? []).map((item) => ({
    value: item.id!,
    label: item.name,
  }));
  const run = async () => {
    if (!source || !target || !schoolId) {
      message.warning("请选择原教师与新教师");
      return;
    }
    if (source === target) {
      message.warning("请选择不同的教师");
      return;
    }
    setBusy(true);
    try {
      const { data, response } = await api.POST(
        "/api/teaching/teachers/{teacherId}/lessons/reassign",
        {
          headers: await csrfHeaders(),
          params: { path: { teacherId: source } },
          body: {
            requestId: crypto.randomUUID(),
            from,
            to,
            newTeacherId: target,
          },
        },
      );
      if (!response.ok || !data) throw new Error("改派失败");
      const skipped = data.skipped ?? [];
      const warned = data.warnings ?? [];
      const summary = `成功 ${data.done ?? 0} 节，跳过 ${skipped.length} 节，警告 ${warned.length} 节`;
      if (skipped.length || warned.length) {
        const reasons = new Set(
          skipped.map((item) => businessError(item, "课次不满足改派条件。")),
        );
        for (const warning of warned)
          if (warning.message) reasons.add(warning.message);
        message.warning([summary, ...reasons].join(" "), 8);
      } else message.success(summary);
      onDone();
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setBusy(false);
    }
  };
  if (teachers.error)
    return (
      <Alert
        type="warning"
        title="教师列表加载失败"
        action={<Button onClick={() => void teachers.refetch()}>重试</Button>}
      />
    );
  return (
    <Space wrap style={{ marginBottom: 8 }}>
      <Typography.Text type="secondary">批量改派：</Typography.Text>
      <Select
        style={{ width: 160 }}
        aria-label="原教师"
        disabled={busy}
        placeholder="原教师"
        options={options}
        value={source}
        onChange={setSource}
        showSearch
        optionFilterProp="label"
      />
      <Typography.Text type="secondary">→</Typography.Text>
      <Select
        style={{ width: 160 }}
        aria-label="新教师"
        disabled={busy}
        placeholder="新教师"
        options={options}
        value={target}
        onChange={setTarget}
        showSearch
        optionFilterProp="label"
      />
      <Popconfirm
        title="确认批量改派课次？"
        description={`${from} 至 ${to}，将原教师 ${options.find((item) => item.value === source)?.label} 的课次改派给 ${options.find((item) => item.value === target)?.label}。通勤不足时可能清空教师。`}
        okText="确认改派"
        cancelText="取消"
        onConfirm={run}
        disabled={busy || !source || !target || source === target}
      >
        <Button
          loading={busy}
          disabled={!source || !target || source === target}
        >
          改派所选周课次
        </Button>
      </Popconfirm>
    </Space>
  );
}
