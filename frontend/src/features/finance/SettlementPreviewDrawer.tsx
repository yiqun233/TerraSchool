import { QueryContent } from "../../shared/ui/Page";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Descriptions,
  Drawer,
  Segmented,
  Table,
  Tag,
  Typography,
} from "antd";
import type { TableColumnsType } from "antd";
import { SessionExpired } from "../../shared/http";
import { StatStrip } from "../../shared/ui/Page";
import {
  getJson,
  type SettlementAdjustmentView,
  type SettlementCourseBasis,
  type SettlementPreview,
  type SettlementRefundBasis,
} from "./financeReportApi";

const MODES = [
  { value: "4", label: "模式 4（报名级平均价）" },
  { value: "5", label: "模式 5（课程行折算）" },
] as const;

/**
 * 结算试算抽屉：只读，不写任何账。
 * 同一算法与退课时金额规则一致，用来在退费前核对实际单价、实际费用与尾差。
 */
export function SettlementPreviewDrawer({
  enrollmentId,
  initialMode,
  onClose,
  onUnauthorized,
}: {
  enrollmentId: string;
  initialMode?: string;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const [mode, setMode] = useState<string>(initialMode ?? "4");

  const preview = useQuery({
    queryKey: ["settlement-preview", enrollmentId, mode],
    queryFn: async () => {
      try {
        return await getJson<SettlementPreview>(
          "/api/enrollment/enrollments/" +
            encodeURIComponent(enrollmentId) +
            "/settlement-preview?mode=" +
            mode,
        );
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const adjustments = useQuery({
    queryKey: ["settlement-adjustments", enrollmentId],
    queryFn: async () => {
      try {
        return await getJson<SettlementAdjustmentView[]>(
          "/api/enrollment/enrollments/" +
            encodeURIComponent(enrollmentId) +
            "/settlement-adjustments",
        );
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const courseColumns: TableColumnsType<SettlementCourseBasis> = [
    {
      title: "课程",
      dataIndex: "curriculumName",
      render: (value: string) => value || "—",
    },
    {
      title: "课时",
      dataIndex: "hours",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "已退课时",
      dataIndex: "cancelledHours",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "净课时",
      dataIndex: "netHours",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "课程金额",
      dataIndex: "amount",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "已退金额",
      dataIndex: "cancelledAmount",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "净金额",
      dataIndex: "netAmount",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "单价",
      dataIndex: "unitPrice",
      align: "right",
      className: "ts-numeric",
    },
  ];

  const refundColumns: TableColumnsType<SettlementRefundBasis> = [
    { title: "退款时间", dataIndex: "appliedOn", width: 168 },
    {
      title: "退课时",
      dataIndex: "hours",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "退款金额",
      dataIndex: "amount",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "当时单价",
      dataIndex: "unitPrice",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "退前 / 退后金额",
      align: "right",
      className: "ts-numeric",
      render: (_: unknown, row: SettlementRefundBasis) =>
        row.amountBefore + " / " + row.amountAfter,
    },
    { title: "计算依据", dataIndex: "basis" },
    {
      title: "退费原因",
      dataIndex: "reason",
      render: (value: string) => value || "—",
    },
  ];

  const adjustmentColumns: TableColumnsType<SettlementAdjustmentView> = [
    { title: "财务月", dataIndex: "financePeriod", width: 92 },
    { title: "模式", dataIndex: "modeLabel", width: 140 },
    {
      title: "退课时",
      dataIndex: "cancelledHours",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "退款金额",
      dataIndex: "refundAmount",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "单价（前 → 后）",
      align: "right",
      className: "ts-numeric",
      render: (_: unknown, row: SettlementAdjustmentView) =>
        row.unitPriceBefore + " → " + row.unitPriceAfter,
    },
    {
      title: "调整后金额",
      dataIndex: "amountAfter",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "尾差",
      dataIndex: "difference",
      align: "right",
      className: "ts-numeric",
    },
    { title: "创建时间", dataIndex: "createdAt", width: 168 },
  ];

  return (
    <Drawer open size={800} title="结算试算" onClose={onClose}>
      <Segmented
        block
        value={mode}
        options={MODES.map((item) => ({
          value: item.value,
          label: item.label,
        }))}
        onChange={(value) => setMode(value as string)}
      />
      <QueryContent
        embedded
        errorTitle="结算试算失败"
        loading={preview.isLoading}
        error={preview.error}
        onRetry={() => void preview.refetch()}
      >
        {" "}
        {preview.data ? (
          <>
            <Typography.Paragraph type="secondary">
              {preview.data.modeLabel +
                "：实际单价按剩余应收口径折算，尾差 = 实际单价 × 剩余可消费课时 − 剩余应收。"}
            </Typography.Paragraph>
            {preview.data.periodLocked ? (
              <Alert
                type="warning"
                showIcon
                title="当前财务月已锁定：预览不受影响，但锁定月内不能再写结算调整记录。"
              />
            ) : null}
            <StatStrip
              items={[
                { label: "实际费用", value: preview.data.actualFee },
                { label: "剩余应收", value: preview.data.receivable },
                { label: "尾差", value: preview.data.difference },
                { label: "实际单价", value: preview.data.unitPrice },
              ]}
            />
            <Descriptions
              size="small"
              column={2}
              items={[
                {
                  key: "price",
                  label: "报名原价",
                  children: preview.data.originalPrice,
                },
                {
                  key: "discount",
                  label: "报名优惠",
                  children: preview.data.discount,
                },
                { key: "net", label: "净价", children: preview.data.netPrice },
                {
                  key: "fee",
                  label: "服务费",
                  children: preview.data.serviceFee,
                },
                {
                  key: "hours",
                  label: "购买课时",
                  children: preview.data.purchasedHours,
                },
                {
                  key: "cancelled",
                  label: "已退课时",
                  children: preview.data.cancelledHours,
                },
                {
                  key: "consumed",
                  label: "已消费课时",
                  children: preview.data.consumedHours,
                },
                {
                  key: "remaining",
                  label: "剩余可消费课时",
                  children: preview.data.remainingHours,
                },
                {
                  key: "consumedAmount",
                  label: "已消费金额",
                  children: preview.data.consumedAmount,
                },
                {
                  key: "refunded",
                  label: "已退金额",
                  children: preview.data.refundedAmount,
                },
                {
                  key: "serviceRefunded",
                  label: "服务费已退",
                  children: preview.data.serviceFeeRefunded,
                },
                {
                  key: "period",
                  label: "财务月",
                  children: preview.data.financePeriod ?? "—",
                },
              ]}
            />
            <Typography.Title level={5}>课程折算依据</Typography.Title>
            <Table<SettlementCourseBasis>
              rowKey={(row) => row.curriculumId ?? row.curriculumName ?? "none"}
              size="small"
              pagination={false}
              dataSource={preview.data.courses}
              columns={courseColumns}
              scroll={{ x: 720 }}
            />
            <Typography.Title level={5}>退款来源与计算依据</Typography.Title>
            <Table<SettlementRefundBasis>
              rowKey={(row) => row.cancellationId}
              size="small"
              pagination={false}
              dataSource={preview.data.refunds}
              columns={refundColumns}
              scroll={{ x: 960 }}
              locale={{ emptyText: "该报名还没有退课时记录" }}
            />
          </>
        ) : null}
      </QueryContent>{" "}
      <Typography.Title level={5}>结算调整记录</Typography.Title>
      <QueryContent
        embedded
        errorTitle="结算调整记录读取失败"
        error={adjustments.error}
        loading={adjustments.isLoading}
        onRetry={() => void adjustments.refetch()}
      >
        {" "}
        <Table<SettlementAdjustmentView>
          rowKey={(row) => row.id}
          size="small"
          loading={adjustments.isFetching}
          pagination={false}
          dataSource={adjustments.data ?? []}
          columns={adjustmentColumns}
          scroll={{ x: 900 }}
          locale={{ emptyText: "退课时后会自动留一条 4/5 模式的结算调整记录" }}
        />
      </QueryContent>{" "}
      <Typography.Paragraph type="secondary">
        <Tag>口径说明</Tag>
        模式 4 用「（原价 − 优惠 − 已退金额）÷（总课时 − 已退课时）」；模式 5
        用「（课程行金额 − 该行已退金额）÷（课程课时 −
        该行已退课时）」。计算过程保留 6 位小数，金额最终四舍五入到两位。
      </Typography.Paragraph>
    </Drawer>
  );
}
