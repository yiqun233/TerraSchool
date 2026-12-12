import { useEffect, useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Button, InputNumber, Modal, Table } from "antd";
import type { components } from "../../shared/generated/api";
import { api, csrf } from "../../shared/http";
import { LoadingBlock } from "../../shared/ui/Page";
import styles from "./OrganizationPage.module.css";

type Unit = components["schemas"]["OrganizationUnit"];
type DistanceRow = components["schemas"]["CampusDistance"];
type Matrix = components["schemas"]["CampusDistanceMatrix"];
type MatrixCampus = NonNullable<Matrix["campuses"]>[number];

/** 通勤分钟上限：一天。旧系统的“超过一天”不再保留。 */
const MAX_MINUTES = 1440;

/** 库里一行表示一对校区，读取时按字典序拼 key，保证 a→b 与 b→a 是同一格。 */
function pairKey(left: string, right: string) {
  return left < right ? `${left}|${right}` : `${right}|${left}`;
}

/**
 * 单校区入口：保留行内「通勤设置」，讲清单位与留空的含义。
 *
 * <p>覆盖式保存到同校其他校区，0 或留空表示未配置（未配置 = 不校验）。
 */
export function CampusDistanceEditor({
  campus,
  onSaved,
}: {
  campus: Unit;
  onSaved: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [rows, setRows] = useState<DistanceRow[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const detail = useQuery({
    queryKey: ["campus-distances", campus.id],
    enabled: open,
    queryFn: async () => {
      const { data, response } = await api.GET(
        "/api/organization/campuses/{campusId}/distances",
        { params: { path: { campusId: campus.id! } } },
      );
      if (!response.ok || !data) throw new Error("读取通勤距离失败");
      return data;
    },
  });
  useEffect(() => {
    if (detail.data)
      setRows(
        detail.data.map((row) => ({ ...row, minutes: row.minutes ?? 0 })),
      );
  }, [detail.data]);
  async function save() {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/organization/campuses/{campusId}/distances",
        {
          params: { path: { campusId: campus.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: crypto.randomUUID(),
            items: rows.map((row) => ({
              campusId: row.campusId!,
              minutes: row.minutes ?? 0,
            })),
          },
        },
      );
      if (!response.ok) {
        setError(
          response.status === 403 ? "当前权限不足。" : "保存失败，请稍后重试。",
        );
        return;
      }
      setOpen(false);
      onSaved();
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <Button size="small" onClick={() => setOpen(true)}>
        通勤设置
      </Button>
      <Modal
        open={open}
        title={`${campus.name} · 到同校其他校区的通勤时间`}
        onCancel={() => setOpen(false)}
        onOk={() => void save()}
        okText="保存"
        confirmLoading={busy}
        destroyOnHidden
      >
        <p className={styles.hint}>
          单位是分钟，指两个校区之间通勤要花的时间。留空或填 0
          表示未配置，排课时不参与通勤判断；上限是 1440 分钟（一天）。
        </p>
        <p className={styles.hint}>
          教师同一天在两个校区上课，两节课之间的空档小于这里填的分钟数，就记为通勤冲突。该设置对两个方向同时生效。
        </p>
        <p className={styles.hint}>
          这里填的是同校往返分钟，保存后对新排课生效；已经排好的课次不会因为修改这里而自动改动。
        </p>
        {error ? <p style={{ color: "#cf1322" }}>{error}</p> : null}
        {detail.isLoading ? (
          <LoadingBlock>正在读取…</LoadingBlock>
        ) : (
          <Table
            rowKey="campusId"
            dataSource={rows}
            pagination={false}
            size="small"
            columns={[
              { title: "校区", dataIndex: "campusName" },
              {
                title: "分钟",
                dataIndex: "minutes",
                width: 140,
                render: (minutes: number | undefined, row) => (
                  <InputNumber
                    min={0}
                    max={MAX_MINUTES}
                    value={minutes || undefined}
                    placeholder="未配置"
                    onChange={(value) =>
                      setRows((current) =>
                        current.map((item) =>
                          item.campusId === row.campusId
                            ? { ...item, minutes: value ?? 0 }
                            : item,
                        ),
                      )
                    }
                  />
                ),
              },
            ]}
          />
        )}
      </Modal>
    </>
  );
}

/**
 * 全校矩阵：行与列都是同校校区，点一格改一格，改完立即保存。
 *
 * <p>与旧系统「距离关系」页一致的整校视角：不用为了看全貌逐个校区点弹窗。
 */
export function CampusDistanceMatrixModal({
  schoolId,
  schoolName,
  open,
  onClose,
  onSaved,
}: {
  schoolId: string;
  schoolName: string;
  open: boolean;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [draft, setDraft] = useState<Record<string, number>>({});
  const [initial, setInitial] = useState<Record<string, number>>({});
  const [saving, setSaving] = useState("");
  const [error, setError] = useState("");
  const matrix = useQuery({
    queryKey: ["campus-distance-matrix", schoolId],
    enabled: open,
    queryFn: async () => {
      const { data, response } = await api.GET(
        "/api/organization/schools/{schoolId}/campus-distances",
        { params: { path: { schoolId } } },
      );
      if (!response.ok || !data) throw new Error("读取通勤距离失败");
      return data;
    },
  });
  useEffect(() => {
    const next: Record<string, number> = {};
    for (const entry of matrix.data?.entries ?? []) {
      if (entry.fromCampusId && entry.toCampusId && entry.minutes)
        next[pairKey(entry.fromCampusId, entry.toCampusId)] = entry.minutes;
    }
    setDraft(next);
    setInitial(next);
  }, [matrix.data]);
  const campuses = useMemo(
    () => (matrix.data?.campuses ?? []) as NonNullable<Matrix["campuses"]>,
    [matrix.data],
  );
  const campusLabel = (campus: MatrixCampus) =>
    campus.schoolId === schoolId
      ? campus.shortName || campus.name
      : `${campus.schoolName} · ${campus.shortName || campus.name}`;
  async function save(from: string, to: string, minutes: number) {
    const key = pairKey(from, to);
    // 没有改动就不写；避免每次失焦都产生一条审计记录。
    if ((initial[key] ?? 0) === minutes) return;
    setError("");
    setSaving(pairKey(from, to));
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/organization/campus-distances",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: crypto.randomUUID(),
            fromCampusId: from,
            toCampusId: to,
            minutes,
          },
        },
      );
      if (!response.ok) {
        setError(
          response.status === 403 ? "当前权限不足。" : "保存失败，请稍后重试。",
        );
        // 保存没成，把这一格退回上一次读到的值，避免界面显示一个没落库的数字。
        setDraft((current) => {
          const next = { ...current };
          if (initial[key]) next[key] = initial[key];
          else delete next[key];
          return next;
        });
        return;
      }
      setInitial((current) => ({ ...current, [key]: minutes }));
      onSaved();
    } finally {
      setSaving("");
    }
  }
  return (
    <Modal
      open={open}
      title={`${schoolName} · 校区通勤时间（分钟）`}
      onCancel={onClose}
      footer={<Button onClick={onClose}>关闭</Button>}
      width={960}
      destroyOnHidden
    >
      <p className={styles.hint}>
        本校校区与有共享教师关系的其他学校校区都可设置通勤时间。保存跨校距离需要同时拥有两所学校的组织维护权限。点格子直接改，改完立即保存，两个方向同时生效；上限
        1440 分钟（一天）。
      </p>
      <p className={styles.hint}>
        留空表示未配置。跨校教师排课时会提示通勤时间未配置；保存后，系统按两节课间隔检查通勤是否充足。
      </p>
      <p className={styles.hint}>对角线是同一校区，不需要填。</p>
      {error ? <p style={{ color: "#cf1322" }}>{error}</p> : null}
      {matrix.isLoading ? (
        <LoadingBlock>正在读取…</LoadingBlock>
      ) : campuses.length < 2 ? (
        <p className={styles.hint}>
          这所学校只有一个校区，暂不需要配置校区之间通勤。
        </p>
      ) : (
        <div className={styles.matrixWrap}>
          <table className={styles.matrixTable}>
            <thead>
              <tr>
                <th />
                {campuses.map((campus) => (
                  <th key={campus.id}>{campusLabel(campus)}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {campuses.map((row) => (
                <tr key={row.id}>
                  <th>{campusLabel(row)}</th>
                  {campuses.map((column) => {
                    if (row.id === column.id)
                      return (
                        <td key={column.id} className={styles.matrixSelf}>
                          —
                        </td>
                      );
                    const key = pairKey(row.id!, column.id!);
                    return (
                      <td key={column.id}>
                        <InputNumber
                          size="small"
                          min={0}
                          max={MAX_MINUTES}
                          value={draft[key] || undefined}
                          placeholder="未配置"
                          disabled={saving === key}
                          onChange={(value) =>
                            setDraft((current) => {
                              const next = { ...current };
                              if (value) next[key] = value;
                              else delete next[key];
                              return next;
                            })
                          }
                          onBlur={() =>
                            void save(row.id!, column.id!, draft[key] ?? 0)
                          }
                        />
                      </td>
                    );
                  })}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Modal>
  );
}
