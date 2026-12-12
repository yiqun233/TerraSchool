import { useQuery } from "@tanstack/react-query";
import { Table, Typography } from "antd";
import { StatusTag } from "../../shared/ui/Page";

interface ServiceFeeRow {
  id: string;
  itemName?: string | null;
  amount: string;
  consumedOn: string;
  status: string;
  memo?: string | null;
  reviewReason?: string | null;
}

interface ExtraRow {
  id: string;
  category: string;
  amount: string;
  occurredOn: string;
  status: string;
  memo?: string | null;
  reviewReason?: string | null;
}

const STATUS_LABEL: Record<string, string> = {
  PENDING: "待审核",
  APPROVED: "已通过",
  REJECTED: "已驳回",
};

const CATEGORY_LABEL: Record<string, string> = {
  MATERIAL: "教材材料",
  ACTIVITY: "活动费用",
  OTHER: "其他",
};

/**
 * 报名详情的只读结算区块：服务费消费与额外消费都按报名查询。
 *
 * <p>没有权限或没有记录时整块不出现，避免在详情页留一张空表制造“数据丢了”的错觉。
 */
async function loadRows<T>(
  path: string,
  onUnauthorized?: () => void,
): Promise<T[]> {
  if (typeof fetch !== "function") return [];
  const response = await fetch(path, { credentials: "include" });
  if (response.status === 401) {
    onUnauthorized?.();
    return [];
  }
  if (!response.ok) return [];
  const data: unknown = await response.json();
  return Array.isArray(data) ? (data as T[]) : [];
}

export function SettlementDetailPanels({
  enrollmentId,
  onUnauthorized,
}: {
  enrollmentId: string;
  onUnauthorized?: () => void;
}) {
  const serviceFees = useQuery({
    queryKey: ["enrollment-service-fee-consumptions", enrollmentId],
    queryFn: () =>
      loadRows<ServiceFeeRow>(
        "/api/enrollment/enrollments/" +
          enrollmentId +
          "/service-fee-consumptions",
        onUnauthorized,
      ),
    retry: false,
  });
  const extras = useQuery({
    queryKey: ["enrollment-extra-consumptions", enrollmentId],
    queryFn: () =>
      loadRows<ExtraRow>(
        "/api/enrollment/enrollments/" + enrollmentId + "/extra-consumptions",
        onUnauthorized,
      ),
    retry: false,
  });

  const feeRows = serviceFees.data ?? [];
  const extraRows = extras.data ?? [];

  return (
    <>
      {feeRows.length ? (
        <Table<ServiceFeeRow>
          rowKey="id"
          size="small"
          style={{ marginTop: 12 }}
          dataSource={feeRows}
          pagination={false}
          title={() => "服务费消费记录"}
          columns={[
            {
              title: "项目",
              dataIndex: "itemName",
              render: (value: string | null | undefined) => value || "服务费",
            },
            {
              title: "金额",
              dataIndex: "amount",
              align: "right",
              className: "ts-numeric",
            },
            { title: "消费日期", dataIndex: "consumedOn" },
            {
              title: "状态",
              dataIndex: "status",
              render: (value: string) => (
                <StatusTag
                  tone={
                    value === "APPROVED"
                      ? "ok"
                      : value === "REJECTED"
                        ? "danger"
                        : "warn"
                  }
                >
                  {STATUS_LABEL[value] ?? value}
                </StatusTag>
              ),
            },
            {
              title: "说明",
              dataIndex: "memo",
              render: (value: string | null | undefined) => value || "—",
            },
            {
              title: "审核原因",
              dataIndex: "reviewReason",
              render: (value: string | null | undefined) => value || "—",
            },
          ]}
          locale={{ emptyText: "还没有服务费消费记录" }}
        />
      ) : null}
      {extraRows.length ? (
        <Table<ExtraRow>
          rowKey="id"
          size="small"
          style={{ marginTop: 12 }}
          dataSource={extraRows}
          pagination={false}
          title={() => "额外消费记录"}
          columns={[
            {
              title: "类别",
              dataIndex: "category",
              render: (value: string) => CATEGORY_LABEL[value] ?? value,
            },
            {
              title: "金额",
              dataIndex: "amount",
              align: "right",
              className: "ts-numeric",
            },
            { title: "发生日期", dataIndex: "occurredOn" },
            {
              title: "状态",
              dataIndex: "status",
              render: (value: string) => (
                <StatusTag
                  tone={
                    value === "APPROVED"
                      ? "ok"
                      : value === "REJECTED"
                        ? "danger"
                        : "warn"
                  }
                >
                  {STATUS_LABEL[value] ?? value}
                </StatusTag>
              ),
            },
            {
              title: "说明",
              dataIndex: "memo",
              render: (value: string | null | undefined) => value || "—",
            },
            {
              title: "审核原因",
              dataIndex: "reviewReason",
              render: (value: string | null | undefined) => value || "—",
            },
          ]}
          locale={{ emptyText: "还没有额外消费记录" }}
        />
      ) : null}
      {feeRows.length === 0 && extraRows.length === 0 ? (
        <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>
          该报名暂无服务费消费或额外消费记录。
        </Typography.Paragraph>
      ) : null}
    </>
  );
}
