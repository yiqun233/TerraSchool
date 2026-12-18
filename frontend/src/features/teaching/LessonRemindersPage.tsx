import { FilterErrors } from "./TeachingFilters";
import { useSchoolId } from "../../app/school";
import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  InputNumber,
  Modal,
  Select,
  Space,
  Switch,
  Table,
  Typography,
} from "antd";
import { api } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StatStrip,
  StateBlock,
  Toolbar,
} from "../../shared/ui/Page";
import { errorMessage } from "../shared/commercial";
import {
  listReminderSettings,
  listStudentGuardians,
  runReminders,
  saveReminderSetting,
  searchReminderStudents,
  updateReminderSetting,
  type GuardianOption,
  type ReminderSettingView,
  type ReminderStudentOption,
} from "./lessonRemindersApi";

const TARGET_LABEL: Record<string, string> = {
  STUDENT: "学员本人",
  GUARDIAN: "家长",
};

function leadText(minutes: number) {
  return minutes % 60 === 0
    ? `${minutes} 分钟（${minutes / 60} 小时）`
    : `${minutes} 分钟`;
}

/**
 * 逐人上课提醒（EX10-01）：按学员或家庭配置提前量与开关，定时扫描即将开始的课次发校内消息。
 *
 * 渠道按 DEC-047 先发校内消息；同一课次同一配置只提醒一次，取消的课次不提醒。
 */
export function LessonRemindersPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [keyword, setKeyword] = useState("");
  const [studentId, setStudentId] = useState<string>();
  const [targetKind, setTargetKind] = useState("STUDENT");
  const [guardianId, setGuardianId] = useState<string>();
  const [leadMinutes, setLeadMinutes] = useState<number>(60);
  const [enabled, setEnabled] = useState(true);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [saving, setSaving] = useState(false);
  const [running, setRunning] = useState(false);
  const [busyId, setBusyId] = useState<string>();
  const [editing, setEditing] = useState<ReminderSettingView>();
  const pending = useRef<{ key: string; id: string } | null>(null);

  const capabilities = useQuery({
    queryKey: ["teaching-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/teaching/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教务权限");
      return data;
    },
  });
  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;

  const settings = useQuery({
    queryKey: ["lesson-reminder-settings", current],
    enabled: Boolean(current),
    queryFn: () => listReminderSettings(current!),
  });

  const students = useQuery({
    queryKey: ["lesson-reminder-students", current, keyword],
    enabled: Boolean(current),
    queryFn: () => searchReminderStudents(current!, keyword.trim()),
  });

  const guardians = useQuery({
    queryKey: ["lesson-reminder-guardians", current, studentId],
    enabled: Boolean(current && studentId && targetKind === "GUARDIAN"),
    queryFn: () => listStudentGuardians(current!, studentId!),
  });

  function resetForm() {
    setStudentId(undefined);
    setTargetKind("STUDENT");
    setGuardianId(undefined);
    setLeadMinutes(60);
    setEnabled(true);
  }

  async function submit() {
    if (!current || !studentId || saving) return;
    if (targetKind === "GUARDIAN" && !guardianId) {
      setError("按家庭提醒需要先选择家长。");
      return;
    }
    setSaving(true);
    setError("");
    setNotice("");
    const key = JSON.stringify({
      current,
      studentId,
      targetKind,
      guardianId: guardianId ?? null,
      leadMinutes,
      enabled,
    });
    let requestId = pending.current?.key === key ? pending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      pending.current = { key, id: requestId };
    }
    try {
      const view = await saveReminderSetting({
        requestId,
        schoolId: current,
        targetKind,
        studentId,
        guardianId: guardianId ?? null,
        leadMinutes,
        enabled,
      });
      setNotice(
        `已保存：${view.studentName ?? "学员"} · ${TARGET_LABEL[view.targetKind] ?? view.targetKind}${view.guardianName ? ` ${view.guardianName}` : ""}，提前 ${leadText(view.leadMinutes)}。`,
      );
      resetForm();
      await settings.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setSaving(false);
    }
  }

  async function toggle(row: ReminderSettingView, next: boolean) {
    setBusyId(row.id);
    setError("");
    try {
      await updateReminderSetting(row.id, {
        requestId: newRequestId(),
        expectedVersion: row.version,
        leadMinutes: null,
        enabled: next,
      });
      await settings.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusyId(undefined);
    }
  }

  async function run() {
    if (!current || running) return;
    setRunning(true);
    setError("");
    setNotice("");
    try {
      const result = await runReminders(current, newRequestId());
      setNotice(
        `扫描完成：命中 ${result.lessons} 个课次配置，新增提醒 ${result.reminders} 条，站内消息 ${result.notifications} 条；重复执行不会重复发送。`,
      );
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setRunning(false);
    }
  }

  if (capabilities.isPending)
    return (
      <Page>
        <PageHeader title="上课提醒" description="正在确认教务权限…" />
        <LoadingBlock>正在确认教务权限…</LoadingBlock>
      </Page>
    );
  if (capabilities.error)
    return (
      <Page>
        <PageHeader
          title="上课提醒"
          description="按学员或家庭配置课前站内提醒。"
        />
        <Panel>
          <StateBlock
            title="无法读取教务权限"
            hint={capabilities.error.message}
            action={
              <Button onClick={() => void capabilities.refetch()}>重试</Button>
            }
          />
        </Panel>
      </Page>
    );
  if (schools.length === 0)
    return (
      <Page>
        <PageHeader
          title="上课提醒"
          description="按学员或家庭配置课前站内提醒。"
        />
        <Panel>
          <StateBlock
            title="当前范围内没有学校"
            hint="请先建校并给账号分配学校范围，提醒配置才有作用对象。"
          />
        </Panel>
      </Page>
    );

  const rows = settings.data ?? [];
  const enabledCount = rows.filter((row) => row.enabled).length;
  const lastUpdated =
    rows
      .map((row) => row.updatedAt ?? "")
      .sort()
      .at(-1) ?? "—";

  return (
    <Page>
      <PageHeader
        title="上课提醒"
        description="按学员或家庭维度配置提前量与开关；定时扫描即将开始的课次，只发校内消息。取消的课次不提醒，同一课次同一配置只发一次。"
        actions={
          <Button
            onClick={() => void settings.refetch()}
            loading={settings.isFetching}
          >
            刷新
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
            onChange={(value) => setSchoolId(value)}
          />
        )}
        <Button
          type="primary"
          loading={running}
          onClick={() => void run()}
          disabled={!current}
        >
          立即扫描
        </Button>
        <Typography.Text type="secondary">
          可提前 5 至 10080 分钟提醒，仅发送校内消息。
        </Typography.Text>
      </Toolbar>
      {settings.isSuccess && (
        <StatStrip
          items={[
            { label: "提醒配置", value: rows.length },
            { label: "已启用", value: enabledCount },
            { label: "最近更新", value: lastUpdated },
          ]}
        />
      )}
      {error ? <Alert type="error" title={error} /> : null}
      {notice ? <Alert type="success" title={notice} /> : null}
      <FilterErrors
        queries={{
          学员: students,
          ...(targetKind === "GUARDIAN" && studentId
            ? { 家长: guardians }
            : {}),
        }}
      />
      <Panel ariaLabel="新增提醒配置" head={<Toolbar>新增提醒配置</Toolbar>}>
        <Space wrap size="middle" align="end" style={{ padding: 16 }}>
          <Space direction="vertical" size={2}>
            <Typography.Text type="secondary">学员</Typography.Text>
            <Select
              aria-label="选择学员"
              showSearch
              style={{ width: 260 }}
              value={studentId}
              filterOption={false}
              placeholder="按姓名或学号搜索"
              loading={students.isFetching}
              onSearch={(value) => setKeyword(value)}
              onChange={(value) => {
                setStudentId(value);
                setGuardianId(undefined);
              }}
              options={(students.data ?? []).map(
                (item: ReminderStudentOption) => ({
                  value: item.id,
                  label: `${item.studentNo} ${item.name}`,
                }),
              )}
            />
          </Space>
          <Space direction="vertical" size={2}>
            <Typography.Text type="secondary">提醒对象</Typography.Text>
            <Select
              aria-label="提醒对象"
              style={{ width: 140 }}
              value={targetKind}
              onChange={(value) => {
                setTargetKind(value);
                setGuardianId(undefined);
              }}
              options={Object.entries(TARGET_LABEL).map(([value, label]) => ({
                value,
                label,
              }))}
            />
          </Space>
          {targetKind === "GUARDIAN" ? (
            <Space direction="vertical" size={2}>
              <Typography.Text type="secondary">家长</Typography.Text>
              <Select
                aria-label="选择家长"
                style={{ width: 180 }}
                value={guardianId}
                placeholder="选择家长"
                loading={guardians.isFetching}
                disabled={!studentId}
                onChange={(value) => setGuardianId(value)}
                options={(guardians.data ?? []).map((item: GuardianOption) => ({
                  value: item.id,
                  label: item.name,
                }))}
              />
            </Space>
          ) : null}
          <Space direction="vertical" size={2}>
            <Typography.Text type="secondary">提前量（分钟）</Typography.Text>
            <InputNumber
              aria-label="提前量分钟"
              min={5}
              max={10080}
              step={5}
              value={leadMinutes}
              onChange={(value) => setLeadMinutes(value ?? 60)}
            />
          </Space>
          <Space direction="vertical" size={2}>
            <Typography.Text type="secondary">启用</Typography.Text>
            <Switch checked={enabled} onChange={setEnabled} />
          </Space>
          <Button
            type="primary"
            loading={saving}
            disabled={
              !studentId ||
              !current ||
              students.isError ||
              (targetKind === "GUARDIAN" &&
                (!guardianId ||
                  !guardians.isSuccess ||
                  !guardians.data.some((g) => g.id === guardianId)))
            }
            onClick={() => void submit()}
          >
            保存配置
          </Button>
        </Space>
      </Panel>
      <Panel ariaLabel="提醒配置列表">
        {settings.error ? (
          <StateBlock
            title="提醒配置加载失败"
            hint={settings.error.message}
            action={
              <Button onClick={() => void settings.refetch()}>重试</Button>
            }
          />
        ) : (
          <Table
            rowKey="id"
            scroll={{ x: 800 }}
            loading={settings.isPending}
            dataSource={rows}
            pagination={false}
            size="middle"
            locale={{ emptyText: "该校还没有提醒配置；选择学员并保存后生效" }}
            columns={[
              {
                title: "学员",
                dataIndex: "studentName",
                render: (_: unknown, row: ReminderSettingView) => (
                  <div>
                    <div>{row.studentName ?? "—"}</div>
                    <Typography.Text type="secondary">
                      {row.studentNo ?? ""}
                    </Typography.Text>
                  </div>
                ),
              },
              {
                title: "提醒对象",
                dataIndex: "targetKind",
                render: (_: unknown, row: ReminderSettingView) =>
                  row.targetKind === "GUARDIAN"
                    ? `家长：${row.guardianName ?? "—"}`
                    : "学员本人",
              },
              {
                title: "提前量",
                dataIndex: "leadMinutes",
                render: (value: number) => leadText(value),
              },
              {
                title: "开关",
                dataIndex: "enabled",
                render: (value: boolean, row: ReminderSettingView) => (
                  <Switch
                    checked={value}
                    loading={busyId === row.id}
                    onChange={(next) => void toggle(row, next)}
                  />
                ),
              },
              {
                title: "操作",
                key: "actions",
                render: (_: unknown, row: ReminderSettingView) => (
                  <Button size="small" onClick={() => setEditing(row)}>
                    改提前量
                  </Button>
                ),
              },
            ]}
          />
        )}
      </Panel>
      {editing ? (
        <EditLeadModal
          setting={editing}
          onCancel={() => setEditing(undefined)}
          onSaved={async () => {
            setEditing(undefined);
            await settings.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}

/** 只改提前量；开关在列表里直接切换，两者都按版本号防并发覆盖。 */
function EditLeadModal({
  setting,
  onCancel,
  onSaved,
  onUnauthorized,
}: {
  setting: ReminderSettingView;
  onCancel: () => void;
  onSaved: () => Promise<void> | void;
  onUnauthorized: () => void;
}) {
  const [value, setValue] = useState<number>(setting.leadMinutes);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function submit() {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      await updateReminderSetting(setting.id, {
        requestId: newRequestId(),
        expectedVersion: setting.version,
        leadMinutes: value,
        enabled: null,
      });
      await onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`改提前量 · ${setting.studentName ?? ""}`}
      open
      onCancel={onCancel}
      onOk={() => void submit()}
      okText="保存"
      confirmLoading={busy}
      keyboard={!busy}
      closable={!busy}
      mask={{ closable: !busy }}
      cancelButtonProps={{ disabled: busy }}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Typography.Paragraph type="secondary">
        提前量范围 5–10080 分钟，当前为 {leadText(setting.leadMinutes)}。
      </Typography.Paragraph>
      <InputNumber
        aria-label="提前量分钟"
        min={5}
        max={10080}
        step={5}
        value={value}
        onChange={(next) => setValue(next ?? setting.leadMinutes)}
      />
    </Modal>
  );
}
