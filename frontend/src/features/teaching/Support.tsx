import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Drawer,
  Input,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

type Person = { id: string; name: string };
type School = Person & { manage: boolean };
type Ticket = {
  id: string;
  author: string;
  mine: boolean;
  assigned: boolean;
  state: string;
  version: number;
  events: {
    actor: string;
    handler?: string;
    state: string;
    note: string;
    time: string;
  }[];
};
type Item = {
  changeId: string;
  teacher?: string;
  beforeTime: string;
  afterTime: string;
  status: string;
};
const states: Record<string, string> = {
  OPEN: "待指派",
  ASSIGNED: "处理中",
  RESOLVED: "待确认",
  CLOSED: "已关闭",
  READY: "可生成批次",
  EXPIRED: "已过期",
  BLOCKED: "通道未接入，未发送",
  NO_TEACHER: "教师不可用",
};
async function call<T>(path: string, data?: object): Promise<T> {
  const token = data ? await csrf() : undefined;
  const response = await fetch(
    "/api/teaching/support" + path,
    data && token
      ? {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify(data),
        }
      : {},
  );
  if (!response.ok)
    throw new Error(
      response.status === 403
        ? "没有当前学校或工单的操作权限"
        : response.status === 409
          ? "记录已变化，请刷新后核对"
          : "请求未确认，请刷新后核对",
    );
  return data && path === "" ? (undefined as T) : response.json();
}
export function Support({
  schoolId,
  sms = false,
}: {
  schoolId?: string;
  sms?: boolean;
}) {
  const [open, setOpen] = useState(false);
  const [chosen, setChosen] = useState<string>();
  const schools = useQuery({
    queryKey: ["support-schools"],
    enabled: open,
    queryFn: () => call<School[]>("/schools"),
  });
  const school =
    schools.data?.find((s) => s.id === (schoolId ?? chosen)) ??
    (!schoolId ? schools.data?.[0] : undefined);
  const title = sms ? "教师调课短信" : "问题求助";
  return (
    <>
      <Button onClick={() => setOpen(true)}>{title}</Button>
      <Drawer
        title={title}
        open={open}
        onClose={() => setOpen(false)}
        size="large"
        destroyOnHidden
      >
        {open &&
          (!school ? (
            schools.isLoading ? (
              "加载中…"
            ) : (
              <Alert type="warning" title="当前学校不可用，请核对权限" />
            )
          ) : (
            <Space orientation="vertical" style={{ width: "100%" }}>
              {!schoolId && (
                <Select
                  aria-label="求助学校"
                  value={school.id}
                  options={schools.data?.map((s) => ({
                    value: s.id,
                    label: s.name,
                  }))}
                  onChange={setChosen}
                />
              )}
              {sms ? (
                <Sms key={school.id} school={school} />
              ) : (
                <Help key={school.id} school={school} />
              )}
            </Space>
          ))}
      </Drawer>
    </>
  );
}
function Help({ school }: { school: School }) {
  const board = useQuery({
    queryKey: ["school-help", school.id],
    queryFn: () =>
      call<{ tickets: Ticket[]; handlers: Person[] }>("?schoolId=" + school.id),
  });
  const [note, setNote] = useState("");
  const [id, setId] = useState(() => newRequestId());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  async function send(
    action: string,
    text: string,
    ticket?: Ticket,
    handler?: string,
  ) {
    setBusy(true);
    setError("");
    try {
      await call("", {
        action,
        schoolId: school.id,
        ticketId: ticket?.id ?? id,
        version: ticket?.version,
        note: text,
        handler,
      });
      if (!ticket) {
        setNote("");
        setId(newRequestId());
      }
      await board.refetch();
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <Space orientation="vertical" style={{ width: "100%" }}>
      <Typography.Text>
        {school.name} · 校内教务处理，请勿填写密码和敏感信息。
      </Typography.Text>
      <Input.TextArea
        aria-label="问题说明"
        value={note}
        maxLength={1000}
        placeholder="请描述遇到的问题"
        onChange={(e) => setNote(e.target.value)}
      />
      <Space>
        <Button
          type="primary"
          disabled={busy || !note.trim()}
          onClick={() => void send("CREATE", note)}
        >
          提交求助
        </Button>
        <Button onClick={() => void board.refetch()}>刷新进度</Button>
      </Space>
      {error && <Alert type="error" title={error} />}
      {board.isError ? (
        <Alert type="error" title="工单读取失败" />
      ) : (
        board.data?.tickets.map((t) => (
          <Thread
            key={t.id + t.version}
            t={t}
            handlers={board.data?.handlers ?? []}
            manage={school.manage}
            busy={busy}
            send={send}
          />
        ))
      )}
      {board.data?.tickets.length === 0 && "暂无求助记录"}
    </Space>
  );
}
function Thread({
  t,
  handlers,
  manage,
  busy,
  send,
}: {
  t: Ticket;
  handlers: Person[];
  manage: boolean;
  busy: boolean;
  send: (
    action: string,
    note: string,
    t: Ticket,
    handler?: string,
  ) => Promise<void>;
}) {
  const [note, setNote] = useState("");
  const [handler, setHandler] = useState<string>();
  const assign = manage && ["OPEN", "ASSIGNED"].includes(t.state);
  const resolve = manage && t.assigned && t.state === "ASSIGNED";
  const confirm = t.mine && t.state === "RESOLVED";
  return (
    <Card
      size="small"
      title={t.author + " · " + t.id.slice(-8)}
      extra={<Tag>{states[t.state]}</Tag>}
    >
      {t.events.map((e, i) => (
        <p key={i}>
          <Typography.Text type="secondary">
            {new Date(e.time).toLocaleString()} · {e.actor} · {states[e.state]}{" "}
            {e.handler && " · 经办 " + e.handler}
          </Typography.Text>
          <br />
          {e.note}
        </p>
      ))}
      {(assign || resolve || confirm) && (
        <Space orientation="vertical" style={{ width: "100%" }}>
          <Input
            aria-label="处理说明"
            value={note}
            maxLength={1000}
            onChange={(e) => setNote(e.target.value)}
            placeholder="指派、答复或确认说明"
          />
          <Space wrap>
            {assign && (
              <>
                <Select
                  aria-label="选择经办人"
                  placeholder="选择经办人"
                  style={{ width: 180 }}
                  value={handler}
                  onChange={setHandler}
                  options={handlers.map((h) => ({
                    value: h.id,
                    label: h.name,
                  }))}
                />
                <Button
                  disabled={busy || !handler || !note.trim()}
                  onClick={() => void send("ASSIGN", note, t, handler)}
                >
                  指派
                </Button>
              </>
            )}
            {resolve && (
              <Button
                disabled={busy || !note.trim()}
                onClick={() => void send("RESOLVE", note, t)}
              >
                提交答复
              </Button>
            )}
            {confirm && (
              <>
                <Button
                  disabled={busy || !note.trim()}
                  onClick={() => void send("CLOSE", note, t)}
                >
                  确认解决
                </Button>
                <Button
                  disabled={busy || !note.trim()}
                  onClick={() => void send("REOPEN", note, t)}
                >
                  重新打开
                </Button>
              </>
            )}
          </Space>
        </Space>
      )}
    </Card>
  );
}
function Sms({ school }: { school: School }) {
  const items = useQuery({
    queryKey: ["reschedule-sms", school.id],
    queryFn: () => call<Item[]>("/sms?schoolId=" + school.id),
  });
  const [selected, setSelected] = useState<React.Key[]>([]);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  async function batch() {
    setBusy(true);
    setError("");
    try {
      await call("/sms", { schoolId: school.id, changes: selected });
      setSelected([]);
      await items.refetch();
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <Space orientation="vertical" style={{ width: "100%" }}>
      <Alert
        type="warning"
        title="短信通道未接入，生成批次不会发送或扣费"
        description="按学校业务日列出今天调整且仍已发布的最新排课。批次仅供核对，不会自动补发。"
      />
      <Space>
        <Button
          onClick={() => void batch()}
          loading={busy}
          disabled={!selected.length || selected.length > 500 || items.isError}
        >
          生成短信批次
        </Button>
        <Button
          onClick={() => {
            setSelected([]);
            void items.refetch();
          }}
        >
          刷新清单
        </Button>
      </Space>
      {(items.isError || error) && (
        <Alert type="error" title={error || "无法查询本校调课记录"} />
      )}
      <Table
        rowKey="changeId"
        dataSource={items.data ?? []}
        loading={items.isFetching}
        rowSelection={{
          selectedRowKeys: selected,
          onChange: setSelected,
          getCheckboxProps: (r) => ({ disabled: r.status !== "READY" }),
        }}
        columns={[
          { title: "教师", dataIndex: "teacher" },
          { title: "原时间", dataIndex: "beforeTime" },
          { title: "新时间", dataIndex: "afterTime" },
          { title: "状态", render: (_, r) => states[r.status] },
        ]}
      />
    </Space>
  );
}
