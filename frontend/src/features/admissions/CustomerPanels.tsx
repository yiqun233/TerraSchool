import { Alert, Button, Card, Input, Modal, Space, Table } from "antd";
import { useState } from "react";
import type { components } from "../../shared/generated/api";
import { SimplePager } from "../../shared/ui/Page";

type Customer = components["schemas"]["Customer"];
type CustomerReminder = NonNullable<
  NonNullable<components["schemas"]["ReminderPage"]["items"]>[number]
>;
type CustomerClaimRequest = {
  id?: string;
  customerId?: string;
  customerName?: string;
  maskedPhone?: string;
  claimantLogin?: string;
  createdAt?: string;
  version?: number;
};

/**
 * 待回访提醒（本人客户）。
 *
 * 纯展示：提醒只读，点“查看跟进”把客户交给主组件打开跟进抽屉；
 * 主组件在无完整电话权限时不渲染本面板。
 */
export function CustomerRemindersCard({
  items,
  error,
  fetching,
  onRefresh,
  onOpenFollowup,
}: {
  items: CustomerReminder[];
  error: Error | null;
  fetching: boolean;
  onRefresh: () => void;
  onOpenFollowup: (customerId: string) => void;
}) {
  return (
    <Card
      title="待回访提醒（本人客户）"
      size="small"
      style={{ marginTop: 12 }}
      extra={
        <Button size="small" onClick={onRefresh} loading={fetching}>
          刷新
        </Button>
      }
    >
      {error ? <Alert type="error" title={error.message} showIcon /> : null}
      <Table
        rowKey={(row) => row.id!}
        size="small"
        loading={fetching}
        dataSource={items}
        pagination={false}
        locale={{ emptyText: "当前没有到期提醒" }}
        columns={[
          { title: "客户", dataIndex: "customerName" },
          { title: "下次联系", dataIndex: "nextContactOn" },
          { title: "最近跟进", dataIndex: "occurredOn" },
          { title: "跟进摘要", dataIndex: "content", ellipsis: true },
          {
            title: "操作",
            render: (_, row) =>
              row.customerId ? (
                <Button
                  size="small"
                  onClick={() => onOpenFollowup(row.customerId!)}
                >
                  查看跟进
                </Button>
              ) : null,
          },
        ]}
      />
    </Card>
  );
}

/**
 * 学校公海。
 *
 * 纯展示：认领动作由主组件执行并负责版本校验与审计；分页状态也由主组件持有。
 */
export function CustomerPoolCard({
  items,
  error,
  fetching,
  busy,
  maintainable,
  hasMore,
  page,
  onPrev,
  onNext,
  onClaim,
  onTransfer,
}: {
  items: Customer[];
  error: Error | null;
  fetching: boolean;
  busy: boolean;
  maintainable: boolean;
  hasMore: boolean;
  page: number;
  onPrev: () => void;
  onNext: () => void;
  onClaim: (customer: Customer) => void;
  /** 公海客户申请归到本人名下；没有申请权限时不传，按钮不显示。 */
  onTransfer?: (customer: Customer) => void;
}) {
  return (
    <Card title="学校公海" size="small" style={{ marginTop: 20 }}>
      {error ? <Alert type="error" title={error.message} showIcon /> : null}
      <Table<Customer>
        rowKey={(row) => row.id!}
        loading={fetching}
        dataSource={items}
        pagination={false}
        locale={{ emptyText: "当前学校公海暂无客户" }}
        columns={[
          { title: "客户姓名", dataIndex: "name" },
          { title: "联系电话", dataIndex: "maskedPhone" },
          {
            title: "来源",
            dataIndex: "sourceCategoryName",
            render: (value: string | null | undefined) => value ?? "未填写",
          },
          {
            title: "操作",
            render: (_, row) =>
              row.id ? (
                <Space>
                  <Button
                    disabled={busy || !maintainable}
                    onClick={() => onClaim(row)}
                  >
                    认领
                  </Button>
                  {onTransfer ? (
                    <Button disabled={busy} onClick={() => onTransfer(row)}>
                      申请公转私
                    </Button>
                  ) : null}
                </Space>
              ) : null,
          },
        ]}
      />
      <Space style={{ marginTop: 8 }}>
        <SimplePager
          page={page}
          hasMore={hasMore}
          onPrev={onPrev}
          onNext={onNext}
          disabled={busy}
        />
      </Space>
    </Card>
  );
}

export function CustomerClaimRequestsCard({
  items,
  error,
  fetching,
  busy,
  onRefresh,
  onDecide,
}: {
  items: CustomerClaimRequest[];
  error: Error | null;
  fetching: boolean;
  busy: boolean;
  onRefresh: () => void;
  onDecide: (
    request: CustomerClaimRequest,
    approve: boolean,
    reason: string,
  ) => void;
}) {
  const [target, setTarget] = useState<CustomerClaimRequest | null>(null);
  const [approve, setApprove] = useState(true);
  const [reason, setReason] = useState("");
  return (
    <>
      <Card
        title="待审批的公海认领"
        size="small"
        style={{ marginTop: 12 }}
        extra={
          <Button size="small" onClick={onRefresh} loading={fetching}>
            刷新
          </Button>
        }
      >
        {error ? <Alert type="error" title={error.message} showIcon /> : null}
        <Table<CustomerClaimRequest>
          rowKey={(row) => row.id!}
          size="small"
          loading={fetching}
          dataSource={items}
          pagination={false}
          locale={{ emptyText: "当前没有待审批申请" }}
          columns={[
            { title: "客户", dataIndex: "customerName" },
            { title: "联系电话", dataIndex: "maskedPhone" },
            { title: "申请人", dataIndex: "claimantLogin" },
            { title: "申请时间", dataIndex: "createdAt" },
            {
              title: "操作",
              render: (_, row) => (
                <Space>
                  <Button
                    size="small"
                    disabled={busy}
                    onClick={() => {
                      setTarget(row);
                      setApprove(true);
                      setReason("");
                    }}
                  >
                    批准
                  </Button>
                  <Button
                    size="small"
                    danger
                    disabled={busy}
                    onClick={() => {
                      setTarget(row);
                      setApprove(false);
                      setReason("");
                    }}
                  >
                    驳回
                  </Button>
                </Space>
              ),
            },
          ]}
        />
      </Card>
      <Modal
        title={approve ? "批准认领申请" : "驳回认领申请"}
        open={!!target}
        okText={approve ? "确认批准" : "确认驳回"}
        cancelText="取消"
        confirmLoading={busy}
        okButtonProps={{ disabled: !approve && !reason.trim() }}
        onCancel={() => setTarget(null)}
        onOk={() => {
          if (!target) return;
          onDecide(target, approve, reason.trim());
          setTarget(null);
        }}
      >
        <Input.TextArea
          aria-label="审批原因"
          maxLength={240}
          placeholder={approve ? "审批说明（可选）" : "请填写驳回原因"}
          value={reason}
          onChange={(event) => setReason(event.target.value)}
        />
      </Modal>
    </>
  );
}
