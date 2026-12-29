import { Card, Descriptions, Table } from "antd";
import { STATUS_LABEL, type EnrollmentView } from "./enrollmentShared";
export function EnrollmentSnapshot({
  record,
  unpaid,
}: {
  record: EnrollmentView;
  unpaid?: string | null;
}) {
  return (
    <>
      <Descriptions column={{ xs: 1, sm: 2 }} size="small" bordered>
        <Descriptions.Item label="报名号">
          {record.enrollmentNo ?? "历史记录未分配"}
        </Descriptions.Item>
        <Descriptions.Item label="学员">{record.studentName}</Descriptions.Item>
        <Descriptions.Item label="状态">
          {STATUS_LABEL[record.status ?? ""] ?? record.status}
        </Descriptions.Item>
        <Descriptions.Item label="产品">{record.productName}</Descriptions.Item>
        <Descriptions.Item label="课程">
          {Number(record.hours) === 0 && Number(record.serviceFee) > 0
            ? "仅服务费"
            : record.curriculumName}
        </Descriptions.Item>
        <Descriptions.Item label="冻结价格">{record.price}</Descriptions.Item>
        {Number(record.serviceFee) > 0 && (
          <Descriptions.Item label="服务费">
            {record.serviceFee}
          </Descriptions.Item>
        )}
        <Descriptions.Item label="冻结课时">{record.hours}</Descriptions.Item>
        <Descriptions.Item label="有效截止日">
          {record.validUntil ?? "未设置截止日"}
        </Descriptions.Item>
        <Descriptions.Item label="净应收">{record.netAmount}</Descriptions.Item>
        <Descriptions.Item label="未收金额">{unpaid ?? "—"}</Descriptions.Item>
      </Descriptions>
      <Card size="small" title="课程明细" style={{ marginTop: 16 }}>
        <Table
          scroll={{ x: 560 }}
          rowKey="curriculumId"
          size="small"
          pagination={false}
          dataSource={record.courses ?? []}
          columns={[
            { title: "课程", dataIndex: "curriculumName" },
            { title: "课时", dataIndex: "hours" },
            { title: "费用", align: "right", dataIndex: "amount" },
            { title: "已退课时", dataIndex: "cancelledHours" },
            { title: "已退费用", align: "right", dataIndex: "cancelledAmount" },
          ]}
          locale={{ emptyText: "暂无课程明细" }}
        />
      </Card>
    </>
  );
}
