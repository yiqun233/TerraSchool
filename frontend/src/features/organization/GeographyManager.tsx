import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Form,
  Input,
  Modal,
  Space,
  Switch,
  Table,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";

type CityView = components["schemas"]["CityView"];
type Draft = {
  code: string;
  name: string;
  provinceCode: string;
  provinceName: string;
  largeZoneCode: string;
  largeZoneName: string;
  active: boolean;
};

/**
 * 租户城市/大区最小字典维护。
 *
 * <p>城市 code 是稳定业务代码，创建后不可改；停用后历史学校仍显示原城市和大区，但不再作为新关联的默认选项。
 * 这里不提供通用配置平台或省市区层级导入，避免扩大本批范围。
 */
export function GeographyManager({ onChanged }: { onChanged?: () => void }) {
  const { message } = AntApp.useApp();
  const [open, setOpen] = useState(false);
  const [editing, setEditing] = useState<CityView | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm<Draft>();
  const client = useQueryClient();
  const cities = useQuery({
    queryKey: ["organization-geo-cities"],
    enabled: open,
    retry: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/geography/cities",
        { signal, params: { query: { includeInactive: true } } },
      );
      if (!response.ok || !data) throw new Error("无法读取城市字典");
      return data;
    },
  });
  function begin(city?: CityView) {
    setEditing(city ?? null);
    setError("");
    form.setFieldsValue({
      code: city?.code ?? "",
      name: city?.name ?? "",
      provinceCode: city?.provinceCode ?? "",
      provinceName: city?.provinceName ?? "",
      largeZoneCode: city?.largeZoneCode ?? "",
      largeZoneName: city?.largeZoneName ?? "",
      active: city?.active ?? true,
    });
  }
  function close() {
    if (busy) return;
    setOpen(false);
    setEditing(null);
    form.resetFields();
    setError("");
  }
  async function save(values: Draft) {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/organization/geography/cities",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: editing?.version,
            ...values,
          },
        },
      );
      if (!response.ok) {
        setError(
          response.status === 409
            ? "城市编码已存在或版本已变化，请刷新后核对。"
            : response.status === 403
              ? "只有租户管理员可以维护城市字典。"
              : "保存失败，请核对城市编码和名称。",
        );
        return;
      }
      message.success(editing ? "城市已更新" : "城市已新增");
      setEditing(null);
      form.resetFields();
      await client.invalidateQueries({ queryKey: ["organization-geo-cities"] });
      await client.invalidateQueries({ queryKey: ["school-details"] });
      onChanged?.();
    } catch {
      setError("无法获取安全令牌，请重试。");
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <Button
        size="small"
        onClick={() => {
          setOpen(true);
          setError("");
        }}
      >
        城市/大区
      </Button>
      <Modal
        title="城市与大区字典"
        open={open}
        onCancel={close}
        closable={!busy}
        mask={{ closable: !busy }}
        footer={null}
        width={760}
        destroyOnHidden
      >
        <p>
          大区只从城市字典派生，用于学校档案展示，不会混入校区分组。停用城市仍在历史学校中显示。
        </p>
        {error ? <Alert type="error" title={error} showIcon /> : null}
        {cities.error ? (
          <Alert type="error" title="城市字典读取失败" />
        ) : (
          <Table<CityView>
            rowKey="code"
            size="small"
            loading={cities.isFetching}
            dataSource={cities.data ?? []}
            pagination={false}
            scroll={{ x: 640, y: 260 }}
            columns={[
              { title: "编码", dataIndex: "code", width: 110 },
              { title: "城市", dataIndex: "name", width: 120 },
              {
                title: "大区",
                key: "zone",
                width: 140,
                render: (_: unknown, row: CityView) =>
                  row.largeZoneName || row.largeZoneCode || "未维护",
              },
              {
                title: "状态",
                dataIndex: "active",
                width: 80,
                render: (active: boolean | undefined) =>
                  active === false ? "已停用" : "可用",
              },
              {
                title: "操作",
                key: "action",
                width: 80,
                render: (_: unknown, row: CityView) => (
                  <Button size="small" onClick={() => begin(row)}>
                    编辑
                  </Button>
                ),
              },
            ]}
          />
        )}
        <Form
          form={form}
          layout="vertical"
          style={{ marginTop: 16 }}
          onFinish={save}
          disabled={busy}
        >
          <Space wrap align="start" size="middle">
            <Form.Item
              name="code"
              label="城市编码"
              rules={[{ required: true, message: "请输入城市编码" }]}
            >
              <Input maxLength={50} disabled={!!editing} />
            </Form.Item>
            <Form.Item
              name="name"
              label="城市名称"
              rules={[{ required: true, message: "请输入城市名称" }]}
            >
              <Input maxLength={100} />
            </Form.Item>
            <Form.Item name="largeZoneCode" label="大区编码">
              <Input maxLength={50} />
            </Form.Item>
            <Form.Item name="largeZoneName" label="大区名称">
              <Input maxLength={100} />
            </Form.Item>
            <Form.Item name="provinceCode" label="省份编码">
              <Input maxLength={50} />
            </Form.Item>
            <Form.Item name="provinceName" label="省份名称">
              <Input maxLength={100} />
            </Form.Item>
            <Form.Item name="active" label="启用" valuePropName="checked">
              <Switch />
            </Form.Item>
          </Space>
          <Space>
            <Button type="primary" htmlType="submit" loading={busy}>
              {editing ? "保存城市" : "新增城市"}
            </Button>
            {editing ? <Button onClick={() => begin()}>取消编辑</Button> : null}
          </Space>
        </Form>
      </Modal>
    </>
  );
}
