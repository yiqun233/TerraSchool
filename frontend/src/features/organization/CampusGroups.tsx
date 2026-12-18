import { useEffect, useMemo, useRef, useState } from "react";
import {
  Alert,
  App as AntApp,
  Button,
  Input,
  Modal,
  Select,
  Space,
  Table,
} from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { StatusTag } from "../../shared/ui/Page";
import styles from "./OrganizationPage.module.css";

/** 后端 CampusGroupView 的前端收窄；生成器把 record 字段标成可选，实际接口全部返回。 */
export type CampusGroupView = {
  id: string;
  schoolId: string;
  name: string;
  active: boolean;
  version: number;
  campusIds: string[];
};

/** 批量归组时页面已确认的校区身份与版本。 */
export type CampusGroupMemberInput = {
  id: string;
  name: string;
  version?: number;
  groupId?: string | null;
};

type AssignmentResult = {
  total?: number;
  succeeded?: number;
  failed?: number;
  groupId?: string | null;
  items?: Array<{
    campusId?: string;
    ok?: boolean;
    code?: string;
    version?: number;
    groupId?: string | null;
  }>;
};

const REMOVE_TARGET = "__NONE__";

function responseError(response: Response, action: string) {
  if (response.status === 403) return `当前权限不足，不能${action}。`;
  if (response.status === 409)
    return "版本或请求发生冲突，请关闭后刷新核对再试。";
  if (response.status === 400) return "输入不合法，请检查分组名称或目标。";
  return `${action}失败，请稍后重试。`;
}

function failureText(code?: string) {
  switch (code) {
    case "VERSION_CONFLICT":
      return "校区资料已变化，请关闭后刷新并重新选择确认";
    case "GROUP_INACTIVE":
      return "目标分组已停用，不能加入";
    case "GROUP_NOT_FOUND":
      return "目标分组不存在或不属于本校";
    case "ACCESS_DENIED":
      return "权限或学校范围不足";
    case "INVALID_INPUT":
      return "输入不合法";
    default:
      return code || "未返回原因";
  }
}

/**
 * 分组维护入口：列表、创建、改名、停用/恢复。
 *
 * <p>停用只改分组自身状态；页面明确提示校区状态、已有成员和历史价格关联都不会被改写。
 */
export function CampusGroupManager({
  schoolId,
  groups,
  canManage,
  onChanged,
}: {
  schoolId: string;
  groups: CampusGroupView[];
  canManage: boolean;
  onChanged: () => void;
}) {
  const { message, modal } = AntApp.useApp();
  const [open, setOpen] = useState(false);
  const [createName, setCreateName] = useState("");
  const [createBusy, setCreateBusy] = useState(false);
  const [createError, setCreateError] = useState("");
  const [editing, setEditing] = useState<CampusGroupView | null>(null);
  const [editName, setEditName] = useState("");
  const [editBusy, setEditBusy] = useState(false);
  const [editError, setEditError] = useState("");
  const createInFlight = useRef(false);
  const pendingCreate = useRef<{ requestId: string; name: string } | null>(
    null,
  );
  const editInFlight = useRef(false);

  async function create() {
    if (createInFlight.current) return;
    const name = createName.trim();
    if (!name) {
      setCreateError("请输入分组名称。");
      return;
    }
    // 同一名称在结果未确认时复用请求身份；网络异常后重试不会多建一个分组。
    const requestId =
      pendingCreate.current?.name === name
        ? pendingCreate.current.requestId
        : newRequestId();
    pendingCreate.current = { requestId, name };
    createInFlight.current = true;
    setCreateBusy(true);
    setCreateError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/organization/schools/{schoolId}/campus-groups",
        {
          params: { path: { schoolId } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId, name },
        },
      );
      if (!response.ok || !data) {
        // 网关错误、超时或服务器失败不能证明事务未提交，必须保留同一请求身份；
        // 明确的输入/权限拒绝已经确认没有创建，可以清掉身份让下一次输入重新发起。
        if (response.status < 500 && response.status !== 408)
          pendingCreate.current = null;
        setCreateError(
          pendingCreate.current
            ? "提交结果尚未确认，输入已保留，请重试同一请求。"
            : responseError(response, "创建分组"),
        );
        return;
      }
      pendingCreate.current = null;
      setCreateName("");
      message.success(`已创建分组“${data.name}”`);
      onChanged();
    } catch {
      setCreateError("提交结果尚未确认，输入已保留，请重试同一请求。");
    } finally {
      createInFlight.current = false;
      setCreateBusy(false);
    }
  }

  function beginEdit(group: CampusGroupView) {
    setEditing(group);
    setEditName(group.name);
    setEditError("");
  }

  async function saveEdit() {
    if (!editing || editInFlight.current) return;
    const name = editName.trim();
    if (!name) {
      setEditError("请输入分组名称。");
      return;
    }
    editInFlight.current = true;
    setEditBusy(true);
    setEditError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/organization/campus-groups/{id}/update",
        {
          params: { path: { id: editing.id } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: editing.version, name },
        },
      );
      if (!response.ok || !data) {
        setEditError(responseError(response, "修改分组"));
        return;
      }
      setEditing(null);
      message.success("分组名称已更新。");
      onChanged();
    } catch {
      setEditError("修改结果尚未确认，请刷新后核对。");
    } finally {
      editInFlight.current = false;
      setEditBusy(false);
    }
  }

  function askStatus(group: CampusGroupView) {
    modal.confirm({
      title: `${group.active ? "停用" : "恢复"}分组“${group.name}”`,
      content: group.active ? (
        <div>
          <p>
            停用只改变分组自身状态，不会改变校区自身启停状态，也不会清空已有成员或历史价格关联。
          </p>
          <p>停用后不能把更多校区加入该组；已有成员仍可按组筛选和查看。</p>
        </div>
      ) : (
        <p>恢复后可以继续把校区加入该组；原有成员关系保持不变。</p>
      ),
      okText: group.active ? "确认停用" : "确认恢复",
      okButtonProps: { danger: group.active },
      cancelText: "取消",
      onOk: async () => {
        try {
          const token = await csrf();
          const { response } = await api.POST(
            "/api/organization/campus-groups/{id}/status",
            {
              params: { path: { id: group.id } },
              headers: { [token.headerName!]: token.token! },
              body: { expectedVersion: group.version, active: !group.active },
            },
          );
          if (!response.ok) {
            message.error(responseError(response, "修改分组状态"));
            return;
          }
          message.success(group.active ? "分组已停用。" : "分组已恢复。");
          onChanged();
        } catch {
          message.error("分组状态结果尚未确认，请刷新后核对。");
        }
      },
    });
  }

  return (
    <>
      <Button onClick={() => setOpen(true)}>
        {canManage ? "分组管理" : "查看分组"}
      </Button>
      <Modal
        open={open}
        title="校区分组"
        width={760}
        onCancel={() => setOpen(false)}
        footer={null}
      >
        <p className={styles.hint}>
          分组用于学校内组织校区，不是城市字典带出的地理大区。一个校区最多属于一个分组，也可以不归组。
        </p>
        {canManage ? (
          <Space.Compact style={{ width: "100%", marginBottom: 12 }}>
            <Input
              aria-label="新分组名称"
              placeholder="输入新分组名称"
              value={createName}
              maxLength={100}
              onChange={(event) => setCreateName(event.target.value)}
              onPressEnter={() => void create()}
            />
            <Button
              type="primary"
              loading={createBusy}
              onClick={() => void create()}
            >
              新建分组
            </Button>
          </Space.Compact>
        ) : null}
        {createError ? (
          <Alert
            type="error"
            showIcon
            title={createError}
            style={{ marginBottom: 12 }}
          />
        ) : null}
        <Table<CampusGroupView>
          rowKey="id"
          dataSource={groups}
          pagination={false}
          size="small"
          locale={{ emptyText: "还没有分组；可以先创建一个，再把校区归组。" }}
          columns={[
            { title: "名称", dataIndex: "name", width: 220 },
            {
              title: "成员",
              key: "members",
              width: 90,
              render: (_: unknown, group) => `校区 ${group.campusIds.length}`,
            },
            {
              title: "状态",
              dataIndex: "active",
              width: 90,
              render: (active: boolean) =>
                active ? (
                  <StatusTag tone="ok">可用</StatusTag>
                ) : (
                  <StatusTag tone="neutral">停用</StatusTag>
                ),
            },
            {
              title: "操作",
              key: "actions",
              render: (_: unknown, group) =>
                canManage ? (
                  <Space size="small">
                    <Button size="small" onClick={() => beginEdit(group)}>
                      改名
                    </Button>
                    <Button
                      size="small"
                      danger={group.active}
                      onClick={() => askStatus(group)}
                    >
                      {group.active ? "停用" : "恢复"}
                    </Button>
                  </Space>
                ) : (
                  "—"
                ),
            },
          ]}
        />
      </Modal>
      <Modal
        open={!!editing}
        title="修改分组名称"
        okText="保存"
        cancelText="取消"
        confirmLoading={editBusy}
        onOk={() => void saveEdit()}
        onCancel={() => setEditing(null)}
      >
        <p className={styles.hint}>
          改名不改变分组身份、成员关系或历史价格关联。
        </p>
        <Input
          aria-label="分组新名称"
          value={editName}
          maxLength={100}
          onChange={(event) => setEditName(event.target.value)}
          onPressEnter={() => void saveEdit()}
        />
        {editError ? (
          <Alert
            type="error"
            showIcon
            title={editError}
            style={{ marginTop: 12 }}
          />
        ) : null}
      </Modal>
    </>
  );
}

/**
 * 勾选校区后的批量归组弹窗。
 *
 * <p>目标是“设置到某个分组”或“移出分组”，不是分组价格；每个校区带自己的版本提交，逐项显示结果。
 * 第一次提交时冻结成员身份、版本、目标与动作，后续重试只复用这份已确认输入，不能拿父页刷新后的新版本
 * 静默覆盖用户没有确认的并发归组。版本冲突要求关闭后刷新重新选择，不走快捷重试；网络结果不明时原样重试
 * 同一请求。移出分组不会停用校区。
 */
type FrozenMember = {
  id: string;
  name: string;
  version: number;
  groupId: string | null;
};

type FrozenBatch = {
  target: string;
  action: string;
  members: FrozenMember[];
};

function assignmentAction(
  members: Array<{ groupId?: string | null }>,
  target?: string,
) {
  if (target === REMOVE_TARGET) return "REMOVE";
  return members.every((member) => !member.groupId) ? "JOIN" : "ADJUST";
}

function assignmentLabel(action: string) {
  if (action === "REMOVE") return "移出分组";
  if (action === "JOIN") return "加入分组";
  return "调整分组";
}

export function CampusGroupAssign({
  open,
  schoolId,
  groups,
  members,
  onClose,
  onChanged,
}: {
  open: boolean;
  schoolId: string;
  groups: CampusGroupView[];
  members: CampusGroupMemberInput[];
  onClose: () => void;
  onChanged: () => void;
}) {
  const [target, setTarget] = useState<string | undefined>(undefined);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [result, setResult] = useState<AssignmentResult | null>(null);
  // 首次确认的成员/版本/目标/动作；重试只读这份快照，不跟随父页 refetch 变化。
  const [frozen, setFrozen] = useState<FrozenBatch | null>(null);
  const pending = useRef<FrozenMember[]>([]);
  const inFlight = useRef(false);

  useEffect(() => {
    if (!open) return;
    setTarget(undefined);
    setBusy(false);
    setError("");
    setResult(null);
    setFrozen(null);
    pending.current = [];
  }, [open]);

  const activeGroups = useMemo(
    () => groups.filter((group) => group.active),
    [groups],
  );
  const groupName = (groupId?: string | null) =>
    groups.find((group) => group.id === groupId)?.name ?? "未分组";
  const displayMembers: CampusGroupMemberInput[] = frozen
    ? frozen.members
    : members;
  const action = frozen?.action ?? assignmentAction(members, target);
  const actionLabel = assignmentLabel(action);
  const versionConflict = (result?.items ?? []).some(
    (item) => !item.ok && item.code === "VERSION_CONFLICT",
  );

  function close() {
    if (busy) return;
    onClose();
  }

  /** 版本缺失时不能默认成 0；否则会把未加载的资料当成用户已确认的版本提交。 */
  function snapshot(list: CampusGroupMemberInput[]): FrozenMember[] | null {
    if (list.length === 0) return null;
    const missingVersion = list.some(
      (member) => typeof member.version !== "number",
    );
    if (missingVersion) {
      setError("部分校区版本尚未加载，请关闭后刷新再试。");
      return null;
    }
    return list.map((member) => ({
      id: member.id,
      name: member.name,
      version: member.version as number,
      groupId: member.groupId ?? null,
    }));
  }

  async function send(batch: FrozenBatch, list: FrozenMember[]) {
    if (inFlight.current || list.length === 0) return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/organization/schools/{schoolId}/campus-groups/assign",
        {
          params: { path: { schoolId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            action: batch.action,
            members: list.map((member) => ({
              campusId: member.id,
              expectedVersion: member.version,
            })),
            groupId: batch.target === REMOVE_TARGET ? undefined : batch.target,
          },
        },
      );
      if (!response.ok || !data) {
        setError(responseError(response, assignmentLabel(batch.action)));
        return;
      }
      setResult(data);
      if ((data.succeeded ?? 0) > 0) onChanged();
    } catch {
      setError("提交结果尚未确认，输入和目标已保留，可重试同一提交。");
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  async function submit() {
    if (inFlight.current || frozen) return;
    if (!target) {
      setError("请选择目标分组或“移出分组”。");
      return;
    }
    if (members.length === 0) return;
    const snapshotMembers = snapshot(members);
    if (!snapshotMembers) return;
    const batch: FrozenBatch = {
      target,
      action: assignmentAction(members, target),
      members: snapshotMembers,
    };
    setFrozen(batch);
    pending.current = snapshotMembers;
    await send(batch, snapshotMembers);
  }

  /** 网络或 5xx 导致结果不明时，原样重试已确认的同一成员集合与目标。 */
  function retrySame() {
    if (!frozen || pending.current.length === 0) return;
    void send(frozen, pending.current);
  }

  /** 只续办上次结果里失败的成员；版本冲突不在快捷重试范围。 */
  function retryFailed() {
    if (!frozen || !result || versionConflict) return;
    const failedIds = new Set(
      (result.items ?? [])
        .filter((item) => !item.ok)
        .map((item) => item.campusId)
        .filter(Boolean),
    );
    const failed = frozen.members.filter((member) => failedIds.has(member.id));
    if (failed.length === 0) return;
    pending.current = failed;
    void send(frozen, failed);
  }

  return (
    <Modal
      open={open}
      title={`设置 ${displayMembers.length} 个校区的分组`}
      width={760}
      onCancel={close}
      closable={!busy}
      mask={{ closable: !busy }}
      keyboard={!busy}
      footer={[
        <Button key="close" onClick={close} disabled={busy}>
          关闭
        </Button>,
        ...(!frozen
          ? [
              <Button
                key="submit"
                type="primary"
                loading={busy}
                disabled={!target || members.length === 0}
                onClick={() => void submit()}
              >
                {actionLabel}
              </Button>,
            ]
          : []),
      ]}
    >
      <p className={styles.hint}>
        分组是学校内业务分组，不是地理大区。移出分组只清空归组关系，不会停用校区。
      </p>
      <Space style={{ marginBottom: 12 }} wrap>
        <Select
          aria-label="目标分组"
          placeholder="选择目标分组"
          style={{ minWidth: 220 }}
          value={target}
          onChange={setTarget}
          disabled={busy || !!frozen}
          options={[
            { value: REMOVE_TARGET, label: "移出分组（不归组）" },
            ...activeGroups.map((group) => ({
              value: group.id,
              label: `${group.name}（可用）`,
            })),
          ]}
        />
        <span className={styles.treeMeta}>将执行：{actionLabel}</span>
      </Space>
      {activeGroups.length === 0 ? (
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 12 }}
          title="当前没有可用分组；可以先创建或恢复分组，或把所选校区移出分组。"
        />
      ) : null}
      {frozen ? (
        <p className={styles.hint}>
          已冻结本次确认的校区、版本和目标；关闭后重新选择才能更改目标。
        </p>
      ) : null}
      {error ? (
        <Alert
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
          title={error}
          description={
            frozen && !result ? (
              <Button size="small" onClick={retrySame}>
                重试同一提交
              </Button>
            ) : undefined
          }
        />
      ) : null}
      {result ? (
        <Alert
          type={(result.failed ?? 0) > 0 ? "warning" : "success"}
          showIcon
          style={{ marginBottom: 12 }}
          title={`成功 ${result.succeeded ?? 0} 个，失败 ${result.failed ?? 0} 个`}
          description={
            (result.failed ?? 0) > 0 ? (
              <div>
                <ul style={{ margin: 0, paddingLeft: 18 }}>
                  {(result.items ?? [])
                    .filter((item) => !item.ok)
                    .map((item) => {
                      const member = displayMembers.find(
                        (entry) => entry.id === item.campusId,
                      );
                      return (
                        <li key={item.campusId}>
                          {member?.name ?? item.campusId}：
                          {failureText(item.code)}
                        </li>
                      );
                    })}
                </ul>
                {versionConflict ? (
                  <p style={{ margin: "8px 0 0" }}>
                    有校区资料已变化。请关闭窗口、刷新核对后重新选择校区和目标；系统不会用旧确认自动覆盖并发修改。
                  </p>
                ) : (
                  <Button
                    size="small"
                    style={{ marginTop: 8 }}
                    onClick={retryFailed}
                  >
                    重试失败项
                  </Button>
                )}
              </div>
            ) : undefined
          }
        />
      ) : null}
      <Table<CampusGroupMemberInput>
        rowKey="id"
        dataSource={displayMembers}
        pagination={false}
        size="small"
        scroll={{ y: 320 }}
        columns={[
          { title: "校区", dataIndex: "name", width: 220 },
          {
            title: "当前分组",
            key: "currentGroup",
            width: 180,
            render: (_: unknown, member) => groupName(member.groupId),
          },
          {
            title: "版本",
            dataIndex: "version",
            width: 80,
            render: (version: number | undefined) =>
              version === undefined ? "—" : version,
          },
        ]}
      />
    </Modal>
  );
}
