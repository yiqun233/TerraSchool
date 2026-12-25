import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Drawer, Input, Space, Table, Tag } from "antd";
import { api, csrf } from "../../shared/http";

const labels: Record<string, string> = {
  PENDING: "待审批",
  APPROVED: "已通过，待申请人建档",
  REJECTED: "已拒绝",
  CANCELLED: "已撤回",
  CREATED: "已建档",
};
export function DuplicateReviews({
  schoolId,
  onUnauthorized,
  onChange,
}: {
  schoolId: string;
  onUnauthorized: () => void;
  onChange?: () => Promise<void>;
}) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notes, setNotes] = useState<Record<string, string>>({});
  const client = useQueryClient();
  const list = useQuery({
    queryKey: ["duplicate-reviews", schoolId],
    enabled: open,
    retry: false,
    gcTime: 0,
    queryFn: async () => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/duplicate-reviews",
        { params: { query: { schoolId } } },
      );
      if (response.status === 401) onUnauthorized();
      if (!data) throw new Error("审批列表加载失败");
      return data;
    },
  });
  async function act(id: string, action: string) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/customers/duplicate-reviews/{id}",
        {
          params: { path: { id } },
          headers: { [token.headerName!]: token.token! },
          body: { action, note: notes[id]?.trim() },
        },
      );
      if (response.status === 401) return onUnauthorized();
      if (!response.ok) {
        setError(
          response.status === 403
            ? "当前没有操作权限"
            : "操作未成功，请核实审批状态和重复记录。",
        );
        return;
      }
      setNotes((prev) => ({ ...prev, [id]: "" }));
      await client.invalidateQueries({ queryKey: ["customers", schoolId] });
      await onChange?.();
    } catch {
      setError("结果未确认，请刷新核实后再操作。");
    } finally {
      await list.refetch();
      setBusy(false);
    }
  }
  return (
    <>
      <Button onClick={() => setOpen(true)}>重复登记审批</Button>
      <Drawer
        title="重复登记审批"
        open={open}
        onClose={() => setOpen(false)}
        size={960}
        extra={
          <Button disabled={busy} onClick={() => void list.refetch()}>
            刷新
          </Button>
        }
      >
        <p>
          同校主管独立复核，审批通过后由原申请人完成建档。拒绝或撤回后需重新申请。
        </p>
        {(error || list.isError) && (
          <Alert type="error" title={error || "审批列表加载失败"} />
        )}
        <Table
          rowKey="id"
          loading={list.isFetching}
          dataSource={list.data ?? []}
          scroll={{ x: 820 }}
          columns={[
            {
              title: "客户",
              render: (_, r) => (
                <>
                  {r.name} · {r.maskedPhone}
                  <br />
                  {r.batchId ? "导入第" + r.rowNo + "行" : "单笔登记"}
                </>
              ),
            },
            {
              title: "申请",
              width: 220,
              render: (_, r) => (
                <>
                  {r.reason}
                  <br />
                  {r.mine ? "本人" : r.applicant}
                  <br />
                  {r.createdAt}
                </>
              ),
            },
            {
              title: "审批结果",
              width: 220,
              render: (_, r) => (
                <>
                  <Tag>{labels[r.status ?? ""] ?? r.status}</Tag>
                  <div>{r.decisionNote}</div>
                  {r.reviewer}
                  <br />
                  {r.decidedAt}
                </>
              ),
            },
            {
              title: "操作",
              width: 220,
              render: (_, r) => {
                const id = r.id!;
                if (r.canDecide && r.status === "PENDING")
                  return (
                    <Space orientation="vertical">
                      <Input
                        aria-label="审批意见"
                        placeholder="填写审批意见"
                        maxLength={300}
                        value={notes[id] ?? ""}
                        onChange={(e) =>
                          setNotes({ ...notes, [id]: e.target.value })
                        }
                      />
                      <Space>
                        {["APPROVE", "REJECT"].map((a) => (
                          <Button
                            key={a}
                            disabled={busy || !notes[id]?.trim()}
                            onClick={() => void act(id, a)}
                          >
                            {a === "APPROVE" ? "通过" : "拒绝"}
                          </Button>
                        ))}
                      </Space>
                    </Space>
                  );
                return r.mine &&
                  (r.status === "APPROVED" || r.status === "PENDING") ? (
                  <Space>
                    {r.status === "APPROVED" && (
                      <Button
                        type="primary"
                        disabled={busy}
                        onClick={() => void act(id, "EXECUTE")}
                      >
                        完成建档
                      </Button>
                    )}
                    <Button
                      disabled={busy}
                      onClick={() => void act(id, "WITHDRAW")}
                    >
                      撤回
                    </Button>
                  </Space>
                ) : (
                  "—"
                );
              },
            },
          ]}
        />
      </Drawer>
    </>
  );
}
