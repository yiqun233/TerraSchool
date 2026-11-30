import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Form, Input, Modal, Select, Space, Table } from "antd";
import { api, csrf, SessionExpired } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { businessError, checked, errorMessage } from "../shared/commercial";

type Seat = components["schemas"]["Seat"];

export function SeatHoldsDialog({
  classId,
  schoolId,
  curriculumId,
  onClose,
  onChanged,
  onUnauthorized,
}: {
  classId: string;
  schoolId: string;
  curriculumId?: string;
  onClose: () => void;
  onChanged: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const seats = useQuery({
    queryKey: ["class-seat-holds", classId],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/classes/{classId}/seat-holds", {
          params: { path: { classId } },
          signal,
        }),
        "无法读取留位",
      ),
  });
  const candidates = useQuery({
    queryKey: ["seat-hold-candidates", schoolId, curriculumId],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/enrollments", {
          params: { query: { schoolId, page: 0, size: 100 } },
          signal,
        }),
        "无法读取本校报名",
      ),
  });
  const options = (candidates.data?.items ?? [])
    .filter(
      (item) =>
        !curriculumId ||
        item.courses?.some((course) => course.curriculumId === curriculumId),
    )
    .map((item) => ({
      value: item.id,
      label: `${item.studentName} · ${item.productName}`,
    }));

  async function hold(body: { enrollmentId: string; expiresOn: string }) {
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/teaching/classes/{classId}/seat-holds", {
          params: { path: { classId } },
          body,
          headers: { [token.headerName!]: token.token! },
        }),
        "留位失败，请核对班型与报名课程",
      );
      form.resetFields();
      await seats.refetch();
      onChanged();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function release(id: string) {
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      const result = await api.DELETE(
        "/api/teaching/classes/{classId}/seat-holds/{id}",
        {
          params: { path: { classId, id } },
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (result.response.status === 401) throw new SessionExpired();
      if (!result.response.ok)
        throw new Error(businessError(result.error, "释放留位失败"));
      await seats.refetch();
      onChanged();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal open title="班级留位" onCancel={onClose} footer={null}>
      {error || seats.error || candidates.error ? (
        <Alert
          type="error"
          title={error || seats.error?.message || candidates.error?.message}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        onFinish={(input) => void hold(input)}
      >
        <Form.Item
          name="enrollmentId"
          label="报名"
          rules={[{ required: true }]}
        >
          <Select
            options={options}
            showSearch
            optionFilterProp="label"
            loading={candidates.isFetching}
          />
        </Form.Item>
        <Space align="end">
          <Form.Item
            name="expiresOn"
            label="留位截止日"
            rules={[{ required: true }]}
          >
            <Input type="date" />
          </Form.Item>
          <Form.Item>
            <Button type="primary" htmlType="submit" loading={busy}>
              确认留位
            </Button>
          </Form.Item>
        </Space>
      </Form>
      <Table<Seat>
        rowKey="id"
        size="small"
        pagination={false}
        loading={seats.isPending}
        dataSource={seats.data ?? []}
        locale={{ emptyText: "没有有效留位" }}
        columns={[
          {
            title: "报名",
            render: (_, row) =>
              options.find((item) => item.value === row.enrollmentId)?.label ??
              row.enrollmentId,
          },
          { title: "截止日", dataIndex: "expiresOn" },
          {
            title: "操作",
            render: (_, row) => (
              <Button
                size="small"
                disabled={busy}
                onClick={() => void release(row.id!)}
              >
                释放留位
              </Button>
            ),
          },
        ]}
      />
    </Modal>
  );
}
