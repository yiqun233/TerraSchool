import { useState, useRef } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Button,
  Drawer,
  Alert,
  Input,
  Select,
  Space,
  Card,
  Typography,
  Checkbox,
  Form,
  Modal,
} from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

const states: Record<string, string> = {
  READY: "待教务执行",
  REVIEW: "待财务复核",
  REJECTED: "已驳回或撤销",
  POSTED: "已转入",
  SETTLED: "已对账",
};
function issue(problem: unknown) {
  const code = (problem as { code?: string })?.code;
  const messages: Record<string, string> = {
    TRANSFER_DEBT_OUTSTANDING:
      "跨校前请先清欠，例外请提交专项审批、欠费责任与结算金额。",
    GROUP_CONTRACT_REQUIRED: "请填写团培换人合同依据。",
    GROUP_REPLACEMENT_AMOUNT_MISMATCH: "请核对剩余课时、合同金额及付款分摊。",
    TRANSFER_STUDENT_MISMATCH: "两校学员身份无法核对，请先核实证件或共享档案。",
    TRANSFER_TARGET_PRICE_MISMATCH: "请核对目标报名的冻结价格、优惠和课时。",
    TRANSFER_REVIEW_REQUIRED: "请先由财务独立复核。",
    TRANSFER_TARGET_UNAVAILABLE:
      "请使用同一学员尚未入班、收款或消课的有效目标报名。",
    TRANSFER_PLAN_CHANGED: "权益或班级条件已变，请撤销后重新申请。",
    TRANSFER_SPECIAL_TERMS_REQUIRED: "请补充专项审批、身份及结算依据。",
    TRANSFER_EFFECTIVE_DATE: "请核对生效日期，未到期不能执行。",
    TRANSFER_SCHEDULE_CONFLICT: "目标课表与现有课次冲突。",
    APPROVAL_REQUIRED: "请填写已批准的转班审批单号。",
  };
  return (
    messages[code ?? ""] ??
    "未完成办理，请核对权限、审批和报名信息。" + (code ?? "")
  );
}
type Options = {
  schoolId: string;
  finance?: boolean;
  source?: {
    id: string;
    classId: string;
    group?: boolean;
    to?: string;
    price?: string;
    approval?: string;
  };
};
type Fields = {
  to: string;
  reason: string;
  date: string;
  strategy: string;
  approval?: string;
  price?: string;
  target?: string;
  other?: string;
  hours?: string;
  terms?: string;
  special?: string;
  debtTerms?: string;
  settlement?: string;
  independent?: boolean;
};
export function TransferPlans({ schoolId, finance = false, source }: Options) {
  const [open, show] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm<Fields>();
  const strategy = Form.useWatch("strategy", form);
  const request = useRef<{ key: string; id: string } | null>(null);
  const client = useQueryClient();
  const [confirm, setConfirm] = useState<{
    id: string;
    action: string;
    label: string;
  }>();
  const [ref, setRef] = useState("");
  const list = useQuery({
    queryKey: ["transfer-plans", schoolId, finance],
    enabled: open && !source,
    queryFn: async () => {
      const { data, error } = await api.GET("/api/teaching/transfer-plans", {
        params: { query: { schoolId, finance } },
      });
      if (!data) throw new Error(issue(error));
      return data;
    },
  });
  async function submit(fields?: Fields) {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      if (source && fields) {
        const key = JSON.stringify([source, fields]);
        if (request.current?.key !== key)
          request.current = { key, id: newRequestId() };
        const move = fields.strategy === "MOVE";
        const { error, response } = await api.POST(
          "/api/teaching/enrollments/{id}/transfer-plans",
          {
            params: { path: { id: source.id } },
            headers,
            body: {
              transfer: {
                requestId: request.current.id,
                expectedFromClassId: source.classId,
                toClassId:
                  fields.strategy === "REPLACE"
                    ? source.classId
                    : fields.to.trim(),
                toPriceVersionId: move ? undefined : fields.price?.trim(),
                approvalId: fields.approval?.trim() || undefined,
                reason: fields.reason,
              },
              targetEnrollmentId: move ? undefined : fields.target?.trim(),
              targetApprovalId: move
                ? undefined
                : fields.other?.trim() || undefined,
              effectiveOn: fields.date,
              strategy: fields.strategy,
              hours: !move && fields.hours ? Number(fields.hours) : undefined,
              terms: move ? undefined : fields.terms,
              specialApprovalId: move
                ? undefined
                : fields.special?.trim() || undefined,
              debtTerms: move
                ? undefined
                : fields.debtTerms?.trim() || undefined,
              settlement:
                !move && fields.settlement
                  ? Number(fields.settlement)
                  : undefined,
              independent: !move && !!fields.independent,
            },
          },
        );
        if (!response.ok) {
          setError(issue(error));
          return;
        }
        request.current = null;
        form.resetFields();
        show(false);
      } else if (confirm) {
        const { error, response } = await api.POST(
          "/api/teaching/transfer-plans/{id}",
          {
            params: { path: { id: confirm.id } },
            headers,
            body: { action: confirm.action, reference: ref },
          },
        );
        if (!response.ok) {
          setError(issue(error));
          setConfirm(undefined);
          return;
        }
        setConfirm(undefined);
        setRef("");
      }
      await client.invalidateQueries({ queryKey: ["transfer-plans"] });
      await client.invalidateQueries({
        predicate: (q) => String(q.queryKey[0]).startsWith("teaching-"),
      });
    } catch {
      setError("结果未确认，请先刷新台账核对。");
      setConfirm(undefined);
    } finally {
      setBusy(false);
    }
  }
  const action = (id: string, action: string, label: string) => (
    <Button
      size="small"
      onClick={() => {
        setRef("");
        setConfirm({ id, action, label });
      }}
    >
      {label}
    </Button>
  );
  const title = source
    ? "预约或权益转班"
    : finance
      ? "转班财务复核"
      : "转班计划";
  return (
    <>
      <Button
        size={source ? "small" : "middle"}
        onClick={() => {
          show(true);
          setError("");
        }}
      >
        {title}
      </Button>
      {open && (
        <Drawer
          title={title}
          open={open}
          onClose={() => !busy && show(false)}
          size="large"
        >
          {error && <Alert type="error" title={error} />}
          {source ? (
            <Form
              form={form}
              layout="vertical"
              onFinish={submit}
              initialValues={{
                strategy: source.price ? "PACKAGE" : "MOVE",
                to: source.to,
                price: source.price,
                approval: source.approval,
              }}
            >
              <Typography.Paragraph>
                提交后在“转班计划”查看并于到期后执行。涉及权益时须先由财务复核，原班在执行前保持不变。
              </Typography.Paragraph>
              <Form.Item name="strategy" label="办理方式">
                <Select
                  options={[
                    ["MOVE", "仅调整班级"],
                    ["PACKAGE", "按目标整包核价"],
                    ...(source.group ? [["REPLACE", "团培原班换人"]] : []),
                    ["GIFT", "赠课按原活动转入（不折现）"],
                    ["HOURS", "保课时补退差价"],
                    ["VALUE", "保金额折算课时"],
                  ].map(([value, label]) => ({ value, label }))}
                />
              </Form.Item>
              {strategy === "REPLACE" ? (
                <Alert
                  type="info"
                  title="请核实合同并填写批准单，关联新学员未使用的报名。原班只结转未消权益，不新增收款。"
                />
              ) : (
                <Form.Item
                  name="to"
                  label="目标班级 ID"
                  rules={[{ required: true }]}
                >
                  <Input />
                </Form.Item>
              )}
              <Form.Item
                name="date"
                label="生效日期"
                rules={[{ required: true }]}
              >
                <Input type="date" />
              </Form.Item>
              <Form.Item name="approval" label="原校审批单号">
                <Input />
              </Form.Item>
              {strategy && strategy !== "MOVE" && (
                <>
                  <Form.Item
                    name="target"
                    label="目标报名 ID"
                    rules={[{ required: true }]}
                  >
                    <Input />
                  </Form.Item>
                  <Form.Item
                    name="price"
                    label="目标价格版本 ID"
                    rules={[{ required: true }]}
                  >
                    <Input />
                  </Form.Item>
                  <Form.Item name="hours" label="转出课时（留空全转）">
                    <Input type="number" min="0.01" step="0.01" />
                  </Form.Item>
                  <Form.Item name="other" label="跨校转入方审批单号">
                    <Input />
                  </Form.Item>
                  <Form.Item
                    name="terms"
                    label="学员身份核验、合同与开票、结算模式及优惠审批依据"
                  >
                    <Input.TextArea maxLength={500} />
                  </Form.Item>
                  <Form.Item
                    name="special"
                    label="专项转班审批单号"
                    extra="赠课、变更结算模式、延续优惠须另批。跨校特批金额填原欠费，其他专项填零。"
                  >
                    <Input />
                  </Form.Item>
                  <Form.Item
                    name="debtTerms"
                    label="欠费例外的催收方、收款方与欠费责任"
                  >
                    <Input maxLength={500} />
                  </Form.Item>
                  <Form.Item
                    name="settlement"
                    label="约定结算金额（默认按内部抵扣额）"
                  >
                    <Input type="number" min="0" step="0.01" />
                  </Form.Item>
                  <Form.Item name="independent" valuePropName="checked">
                    <Checkbox>独立核算，转入后需人工对账</Checkbox>
                  </Form.Item>
                </>
              )}
              <Form.Item
                name="reason"
                label="原因"
                rules={[{ required: true }]}
              >
                <Input maxLength={200} />
              </Form.Item>
              <Button type="primary" loading={busy} htmlType="submit">
                提交计划
              </Button>
            </Form>
          ) : (
            <>
              <Button
                onClick={() => void list.refetch()}
                loading={list.isFetching}
              >
                刷新台账
              </Button>
              {list.isError && (
                <Alert type="error" title={list.error.message} />
              )}
              {list.data?.length === 0 && <p>暂无转班计划</p>}
              {list.data?.map((v) => (
                <Card
                  key={v.id}
                  title={v.effectiveOn + " · " + states[v.state!]}
                  style={{ marginTop: 12 }}
                >
                  <p>
                    {v.reason} · {v.id}
                  </p>
                  <p>
                    原报名 {v.enrollmentId}
                    <br />
                    目标报名 {v.targetEnrollmentId ?? "沿用原报名"}
                  </p>
                  <p>
                    课时 {v.outHours} → {v.inHours} · 权益 ¥{v.credit} · 差额 ¥
                    {v.delta}
                  </p>
                  <p>
                    原欠费 ¥{v.debt} · 可转实付 ¥{v.paidCredit} · 可释放 ¥
                    {v.releasable}
                  </p>
                  <p>
                    内部抵扣 ¥{v.internalAmount} ·{" "}
                    {v.independent ? "独立核算" : "统一核算"} {v.reference}
                  </p>
                  <p>
                    约定结算 ¥{v.settlement} · {v.debtTerms}
                  </p>
                  <p>
                    原校审批 {v.approvalId ?? "按免批规则核验"}
                    <br />
                    转入审批 {v.targetApprovalId ?? "—"}
                    <br />
                    专项审批 {v.specialApprovalId ?? "—"}
                  </p>
                  <p>{v.terms}</p>
                  <Space>
                    {finance ? (
                      v.state === "REVIEW" ? (
                        <>
                          {action(v.id!, "APPROVE", "复核通过")}
                          {action(v.id!, "REJECT", "驳回")}
                        </>
                      ) : (
                        v.state === "POSTED" &&
                        v.independent &&
                        action(v.id!, "SETTLE", "确认对账")
                      )
                    ) : (
                      <>
                        {v.state === "READY" &&
                          action(v.id!, "EXECUTE", "执行转班")}
                        {["READY", "REVIEW"].includes(v.state!) &&
                          action(v.id!, "CANCEL", "撤销")}
                      </>
                    )}
                  </Space>
                </Card>
              ))}
            </>
          )}
        </Drawer>
      )}
      <Modal
        open={!!confirm}
        title={confirm?.label}
        onCancel={() => setConfirm(undefined)}
        onOk={() => void submit()}
        confirmLoading={busy}
      >
        <p>确认对计划 {confirm?.id} 执行此操作？</p>
        {confirm?.action === "SETTLE" && (
          <Input
            placeholder="结算凭证号"
            value={ref}
            onChange={(e) => setRef(e.target.value)}
          />
        )}
      </Modal>
    </>
  );
}
