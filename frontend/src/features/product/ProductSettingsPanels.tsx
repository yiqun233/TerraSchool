import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Switch,
  Table,
  Tag,
  Typography,
} from "antd";
import { Panel, StatusTag, QueryContent } from "../../shared/ui/Page";
import { csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

const MODE_LABEL: Record<number, string> = {
  0: "自动选择",
  1: "平均价格",
  2: "课程匹配",
  3: "完全匹配",
  4: "平均价格·退课时后实际费用",
  5: "完全匹配·退课时后实际费用",
};
const MODE_OPTIONS = Object.entries(MODE_LABEL).map(([value, label]) => ({
  value: Number(value),
  label,
}));

type ClassModel = {
  id: string;
  schoolId: string;
  code: string;
  name: string;
  defaultCapacity: number;
  settlementMode: number;
  active: boolean;
  memo?: string | null;
  version: number;
};
type Goods = {
  id: string;
  schoolId: string;
  code: string;
  name: string;
  kind: string;
  unitPrice: string;
  refundable: boolean;
  refundNote?: string | null;
  active: boolean;
  memo?: string | null;
  version: number;
};
type CampusPrice = {
  priceVersionId: string;
  campusId: string;
  campusName: string;
  price: string;
  hours: string;
  serviceFee?: string | null;
  courses: {
    curriculumId: string;
    curriculumName: string;
    hours: string;
    amount: string;
  }[];
};
type CampusOption = { id: string; name: string; active: boolean };
type PriceVersionView = {
  id: string;
  productId: string;
  versionNo: number;
  price: string;
  hours: string;
  serviceFee: string;
  status: string;
  version: number;
};
type ProductOption = {
  id: string;
  name: string;
  curricula?: {
    curriculumId?: string;
    curriculumName?: string;
    hours?: string;
    amount?: string | null;
  }[];
};
type CampusEdit = {
  price: string;
  hours: string;
  serviceFee: string;
  courses?: CampusPrice["courses"];
};

/**
 * 本域新增端点尚未进入 openapi 生成契约，直接用 fetch + CSRF 头调用。
 *
 * 失败一律抛出带服务端中文文案的 Error，由面板就地展示。
 */
async function send<T>(
  method: "GET" | "POST",
  path: string,
  body?: unknown,
): Promise<T> {
  const headers: Record<string, string> = {};
  if (body !== undefined) {
    const token = await csrf();
    headers["Content-Type"] = "application/json";
    headers[token.headerName!] = token.token!;
  }
  const response = await fetch(path, {
    method,
    credentials: "same-origin",
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!response.ok) {
    const problem = await response.json().catch(() => null);
    throw new Error(problem?.detail ?? problem?.code ?? "操作失败，请稍后重试");
  }
  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
}

function errorText(failure: unknown, onUnauthorized: () => void) {
  if (failure instanceof Error) {
    if (failure.message.includes("登录已失效")) onUnauthorized();
    return failure.message;
  }
  return "操作失败，请稍后重试";
}

const LEGACY_CLASS_MODELS = [
  { code: "VIP", name: "VIP 班", defaultCapacity: 0, settlementMode: 1 },
  { code: "LARGE", name: "大班", defaultCapacity: 0, settlementMode: 2 },
  { code: "NORMAL", name: "普通班", defaultCapacity: 0, settlementMode: 2 },
  { code: "ONE_ON_ONE", name: "一对一", defaultCapacity: 1, settlementMode: 1 },
  {
    code: "ONE_TO_FOUR",
    name: "一对四",
    defaultCapacity: 4,
    settlementMode: 2,
  },
  {
    code: "ONE_TO_EIGHT",
    name: "一对八",
    defaultCapacity: 8,
    settlementMode: 2,
  },
];

/** 班型目录：名称、默认容量、结算模式映射与状态；被班级引用后不可删。 */
export function ClassModelPanel({
  schoolId,
  canMaintain,
  onUnauthorized,
}: {
  schoolId: string;
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [editing, setEditing] = useState<ClassModel | null>(null);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const models = useQuery({
    queryKey: ["class-models", schoolId],
    enabled: !!schoolId,
    queryFn: () =>
      send<ClassModel[]>(
        "GET",
        `/api/product/class-models?schoolId=${schoolId}`,
      ),
  });

  async function remove(model: ClassModel) {
    if (
      !window.confirm(`确认删除班型「${model.name}」？被班级引用时会被拒绝。`)
    )
      return;
    setError("");
    setNotice("");
    try {
      await send<void>("POST", `/api/product/class-models/${model.id}/delete`, {
        expectedVersion: model.version,
      });
      setNotice("已删除班型。");
      await queryClient.invalidateQueries({ queryKey: ["class-models"] });
    } catch (failure) {
      setError(errorText(failure, onUnauthorized));
    }
  }

  async function importLegacy() {
    setError("");
    setNotice("");
    try {
      await send<ClassModel[]>("POST", "/api/product/class-models/import", {
        requestId: newRequestId(),
        schoolId,
        rows: LEGACY_CLASS_MODELS,
      });
      setNotice("已按旧系统班型补齐缺失项，已有编码不覆盖。");
      await queryClient.invalidateQueries({ queryKey: ["class-models"] });
    } catch (failure) {
      setError(errorText(failure, onUnauthorized));
    }
  }

  return (
    <Panel
      head={
        <Space wrap>
          <span style={{ fontSize: "var(--ts-font-section)", fontWeight: 600 }}>
            班型目录
          </span>
          <Typography.Text type="secondary">
            默认容量与结算模式按班型映射；停用后不可再建班
          </Typography.Text>
        </Space>
      }
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {notice ? <Alert title={notice} type="success" showIcon /> : null}
      <Space wrap style={{ marginBottom: 8 }}>
        {canMaintain ? (
          <>
            <Button
              onClick={() => {
                setError("");
                setCreating(true);
              }}
            >
              新建班型
            </Button>
            <Button onClick={() => void importLegacy()}>导入旧值</Button>
          </>
        ) : null}
        <Button
          onClick={() => void models.refetch()}
          loading={models.isFetching}
        >
          刷新
        </Button>
      </Space>
      <QueryContent
        embedded
        errorTitle="班型加载失败"
        error={models.error}
        loading={models.isLoading}
        onRetry={() => void models.refetch()}
      >
        <Table
          scroll={{ x: 860 }}
          rowKey="id"
          size="small"
          dataSource={models.data ?? []}
          pagination={false}
          columns={[
            { title: "编码", dataIndex: "code", width: 140 },
            { title: "名称", dataIndex: "name" },
            {
              title: "默认容量",
              dataIndex: "defaultCapacity",
              width: 110,
              render: (value: number) => (value > 0 ? value : "未配置"),
            },
            {
              title: "结算模式",
              dataIndex: "settlementMode",
              width: 220,
              render: (mode: number) => MODE_LABEL[mode] ?? mode,
            },
            {
              title: "状态",
              dataIndex: "active",
              width: 90,
              render: (active: boolean) =>
                active ? (
                  <StatusTag tone="ok">启用</StatusTag>
                ) : (
                  <StatusTag tone="neutral">停用</StatusTag>
                ),
            },
            {
              title: "说明",
              dataIndex: "memo",
              render: (memo?: string) => memo || "—",
            },
            {
              title: "操作",
              width: 150,
              render: (_: unknown, model: ClassModel) =>
                canMaintain ? (
                  <Space wrap>
                    <Button size="small" onClick={() => setEditing(model)}>
                      编辑
                    </Button>
                    <Button
                      size="small"
                      danger
                      onClick={() => void remove(model)}
                    >
                      删除
                    </Button>
                  </Space>
                ) : null,
            },
          ]}
          locale={{ emptyText: "该学校还没有班型，可新建或导入旧值" }}
        />
      </QueryContent>
      {creating ? (
        <ClassModelEditor
          schoolId={schoolId}
          onCancel={() => setCreating(false)}
          onSaved={() => {
            setCreating(false);
            void queryClient.invalidateQueries({ queryKey: ["class-models"] });
          }}
        />
      ) : null}
      {editing ? (
        <ClassModelEditor
          schoolId={schoolId}
          model={editing}
          onCancel={() => setEditing(null)}
          onSaved={() => {
            setEditing(null);
            void queryClient.invalidateQueries({ queryKey: ["class-models"] });
          }}
        />
      ) : null}
    </Panel>
  );
}

/** 班型新建/编辑：编码只在新建时可选，改名不影响已建班级。 */
function ClassModelEditor({
  schoolId,
  model,
  onCancel,
  onSaved,
}: {
  schoolId: string;
  model?: ClassModel;
  onCancel: () => void;
  onSaved: () => void;
}) {
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);
  const [form] = Form.useForm();

  async function submit() {
    const values = await form.validateFields();
    setSaving(true);
    setError("");
    try {
      if (model) {
        await send<ClassModel>(
          "POST",
          `/api/product/class-models/${model.id}/update`,
          {
            expectedVersion: model.version,
            ...values,
          },
        );
      } else {
        await send<ClassModel>("POST", "/api/product/class-models", {
          requestId: newRequestId(),
          schoolId,
          ...values,
        });
      }
      onSaved();
    } catch (failure) {
      setError(errorText(failure, () => undefined));
    } finally {
      setSaving(false);
    }
  }

  return (
    <Modal
      open
      title={model ? "编辑班型" : "新建班型"}
      onCancel={onCancel}
      onOk={() => void submit()}
      confirmLoading={saving}
      okText="保存"
      cancelText="取消"
      destroyOnHidden
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={
          model
            ? {
                name: model.name,
                defaultCapacity: model.defaultCapacity,
                settlementMode: model.settlementMode,
                active: model.active,
                memo: model.memo ?? "",
              }
            : { defaultCapacity: 0, settlementMode: 0, active: true, memo: "" }
        }
      >
        {model ? null : (
          <Form.Item
            name="code"
            label="编码"
            rules={[{ required: true, message: "请填写班型编码" }]}
          >
            <Input placeholder="例如 VIP / ONE_TO_FOUR" maxLength={20} />
          </Form.Item>
        )}
        <Form.Item
          name="name"
          label="名称"
          rules={[{ required: true, message: "请填写班型名称" }]}
        >
          <Input maxLength={50} />
        </Form.Item>
        <Form.Item name="defaultCapacity" label="默认容量（0 表示未配置）">
          <InputNumber min={0} max={1000} style={{ width: "100%" }} />
        </Form.Item>
        <Form.Item name="settlementMode" label="结算模式映射">
          <Select options={MODE_OPTIONS} />
        </Form.Item>
        <Form.Item name="active" label="启用" valuePropName="checked">
          <Switch />
        </Form.Item>
        <Form.Item name="memo" label="说明">
          <Input.TextArea rows={2} maxLength={200} />
        </Form.Item>
      </Form>
    </Modal>
  );
}

/** 独立商品目录：教材等实物与服务类商品，名称、类型、单价、可退规则与状态。 */
export function GoodsPanel({
  schoolId,
  canMaintain,
}: {
  schoolId: string;
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [editing, setEditing] = useState<Goods | null>(null);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState("");
  const goods = useQuery({
    queryKey: ["goods", schoolId],
    enabled: !!schoolId,
    queryFn: () =>
      send<Goods[]>("GET", `/api/product/goods?schoolId=${schoolId}`),
  });

  return (
    <Panel
      head={
        <Space wrap>
          <span style={{ fontSize: "var(--ts-font-section)", fontWeight: 600 }}>
            商品目录
          </span>
          <Typography.Text type="secondary">
            教材等实物与服务商品；报名加购时冻结单价，金额不并入服务费总额
          </Typography.Text>
        </Space>
      }
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      <Space wrap style={{ marginBottom: 8 }}>
        {canMaintain ? (
          <Button
            onClick={() => {
              setError("");
              setCreating(true);
            }}
          >
            新建商品
          </Button>
        ) : null}
        <Button onClick={() => void goods.refetch()} loading={goods.isFetching}>
          刷新
        </Button>
      </Space>
      <QueryContent
        embedded
        errorTitle="商品加载失败"
        error={goods.error}
        loading={goods.isLoading}
        onRetry={() => void goods.refetch()}
      >
        <Table
          scroll={{ x: 800 }}
          rowKey="id"
          size="small"
          dataSource={goods.data ?? []}
          pagination={false}
          columns={[
            { title: "编码", dataIndex: "code", width: 140 },
            { title: "名称", dataIndex: "name" },
            {
              title: "类型",
              dataIndex: "kind",
              width: 100,
              render: (kind: string) => (kind === "MATERIAL" ? "实物" : "服务"),
            },
            { title: "单价", dataIndex: "unitPrice", width: 120 },
            {
              title: "可退",
              dataIndex: "refundable",
              width: 90,
              render: (refundable: boolean) =>
                refundable ? <Tag color="green">可退</Tag> : <Tag>不可退</Tag>,
            },
            {
              title: "可退规则",
              dataIndex: "refundNote",
              render: (v?: string) => v || "—",
            },
            {
              title: "状态",
              dataIndex: "active",
              width: 90,
              render: (active: boolean) =>
                active ? (
                  <StatusTag tone="ok">上架</StatusTag>
                ) : (
                  <StatusTag tone="neutral">下架</StatusTag>
                ),
            },
            {
              title: "操作",
              width: 90,
              render: (_: unknown, item: Goods) =>
                canMaintain ? (
                  <Button size="small" onClick={() => setEditing(item)}>
                    编辑
                  </Button>
                ) : null,
            },
          ]}
          locale={{ emptyText: "该学校还没有商品" }}
        />
      </QueryContent>
      {creating ? (
        <GoodsEditor
          schoolId={schoolId}
          onCancel={() => setCreating(false)}
          onSaved={() => {
            setCreating(false);
            void queryClient.invalidateQueries({ queryKey: ["goods"] });
          }}
        />
      ) : null}
      {editing ? (
        <GoodsEditor
          schoolId={schoolId}
          goods={editing}
          onCancel={() => setEditing(null)}
          onSaved={() => {
            setEditing(null);
            void queryClient.invalidateQueries({ queryKey: ["goods"] });
          }}
        />
      ) : null}
    </Panel>
  );
}

function GoodsEditor({
  schoolId,
  goods,
  onCancel,
  onSaved,
}: {
  schoolId: string;
  goods?: Goods;
  onCancel: () => void;
  onSaved: () => void;
}) {
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);
  const [form] = Form.useForm();

  async function submit() {
    const values = await form.validateFields();
    setSaving(true);
    setError("");
    try {
      if (goods) {
        await send<Goods>("POST", `/api/product/goods/${goods.id}/update`, {
          expectedVersion: goods.version,
          ...values,
        });
      } else {
        await send<Goods>("POST", "/api/product/goods", {
          requestId: newRequestId(),
          schoolId,
          ...values,
        });
      }
      onSaved();
    } catch (failure) {
      setError(errorText(failure, () => undefined));
    } finally {
      setSaving(false);
    }
  }

  return (
    <Modal
      open
      title={goods ? "编辑商品" : "新建商品"}
      onCancel={onCancel}
      onOk={() => void submit()}
      confirmLoading={saving}
      okText="保存"
      cancelText="取消"
      destroyOnHidden
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={
          goods
            ? {
                name: goods.name,
                unitPrice: goods.unitPrice,
                refundable: goods.refundable,
                refundNote: goods.refundNote ?? "",
                active: goods.active,
                memo: goods.memo ?? "",
              }
            : {
                kind: "MATERIAL",
                refundable: true,
                refundNote: "",
                memo: "",
              }
        }
      >
        {goods ? null : (
          <>
            <Form.Item
              name="code"
              label="编码"
              rules={[{ required: true, message: "请填写商品编码" }]}
            >
              <Input maxLength={20} />
            </Form.Item>
            <Form.Item name="kind" label="类型">
              <Select
                options={[
                  { value: "MATERIAL", label: "实物（教材等）" },
                  { value: "SERVICE", label: "服务" },
                ]}
              />
            </Form.Item>
          </>
        )}
        <Form.Item
          name="name"
          label="名称"
          rules={[{ required: true, message: "请填写商品名称" }]}
        >
          <Input maxLength={100} />
        </Form.Item>
        <Form.Item
          name="unitPrice"
          label="单价（元）"
          rules={[{ required: true, message: "请填写单价" }]}
        >
          <Input />
        </Form.Item>
        <Form.Item name="refundable" label="可退" valuePropName="checked">
          <Switch />
        </Form.Item>
        <Form.Item name="refundNote" label="可退规则说明">
          <Input maxLength={200} />
        </Form.Item>
        {goods ? (
          <Form.Item name="active" label="上架" valuePropName="checked">
            <Switch />
          </Form.Item>
        ) : (
          <Alert type="info" title="新建商品默认上架，保存后可编辑下架。" />
        )}
        <Form.Item name="memo" label="说明">
          <Input.TextArea rows={2} maxLength={200} />
        </Form.Item>
      </Form>
    </Modal>
  );
}

/**
 * 价格版本校区差异价：同一版本按校区覆盖课程、课时与金额。
 *
 * 差异价只在草稿版本上可改，发布时随版本冻结，报名取本校区快照。
 */
export function CampusPricePanel({
  schoolId,
  products,
  canMaintain,
  onUnauthorized,
}: {
  schoolId: string;
  products: ProductOption[];
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [productId, setProductId] = useState<string>();
  const [versionId, setVersionId] = useState<string>();
  const [edits, setEdits] = useState<Record<string, CampusEdit>>({});
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [saving, setSaving] = useState(false);
  const currentProduct = productId ?? products[0]?.id;
  const versions = useQuery({
    queryKey: ["campus-price-versions", currentProduct],
    enabled: !!currentProduct,
    queryFn: () =>
      send<PriceVersionView[]>(
        "GET",
        `/api/product/price-versions?productId=${currentProduct}`,
      ),
  });
  const currentVersion =
    versionId ??
    (versions.data ?? []).find((item) => item.status === "DRAFT")?.id ??
    (versions.data ?? [])[0]?.id;
  const version = (versions.data ?? []).find(
    (item) => item.id === currentVersion,
  );
  const campuses = useQuery({
    queryKey: ["product-campuses", schoolId],
    enabled: !!schoolId,
    queryFn: () =>
      send<CampusOption[]>("GET", `/api/product/schools/${schoolId}/campuses`),
  });
  const prices = useQuery({
    queryKey: ["campus-prices", currentVersion],
    enabled: !!currentVersion,
    queryFn: () =>
      send<CampusPrice[]>(
        "GET",
        `/api/product/price-versions/${currentVersion}/campus-prices`,
      ),
  });

  useEffect(() => {
    const next: Record<string, CampusEdit> = {};
    for (const row of prices.data ?? []) {
      next[row.campusId] = {
        price: row.price,
        courses: row.courses,
        hours: row.hours,
        serviceFee: row.serviceFee ?? "",
      };
    }
    setEdits(next);
  }, [prices.data]);

  function patch(
    campusId: string,
    field: "price" | "hours" | "serviceFee",
    value: string,
  ) {
    setEdits((prev) => ({
      ...prev,
      [campusId]: {
        courses: prev[campusId]?.courses,
        price: prev[campusId]?.price ?? "",
        hours: prev[campusId]?.hours ?? "",
        serviceFee: prev[campusId]?.serviceFee ?? "",
        [field]: value,
      },
    }));
  }

  function linesFor(campusId: string) {
    const saved = edits[campusId]?.courses;
    if (saved?.length) return saved;
    const items =
      products.find((item) => item.id === currentProduct)?.curricula ?? [];
    return items.length > 1
      ? items.map((item) => ({
          curriculumId: item.curriculumId!,
          curriculumName: item.curriculumName ?? "",
          hours: item.hours ?? "",
          amount: item.amount ?? "",
        }))
      : [];
  }

  async function save() {
    if (!editable || !version) return;
    const overrides = Object.entries(edits)
      .filter(
        ([, value]) =>
          value.price.trim() || value.hours.trim() || value.serviceFee.trim(),
      )
      .map(([campusId, value]) => ({
        campusId,
        price: value.price.trim(),
        hours: value.hours.trim() || undefined,
        serviceFee: value.serviceFee.trim() || undefined,
        courses:
          linesFor(campusId).length > 1
            ? linesFor(campusId).map(({ curriculumId, hours, amount }) => ({
                curriculumId,
                hours,
                amount,
              }))
            : [],
      }));
    if (
      overrides.some((row) =>
        row.courses.some((line) => !line.amount.trim() || !line.hours.trim()),
      )
    ) {
      setError("多课程校区价须填写各门课程的课时与金额。");
      return;
    }
    setSaving(true);
    setError("");
    setNotice("");
    try {
      await send<CampusPrice[]>(
        "POST",
        `/api/product/price-versions/${version.id}/campus-prices`,
        {
          requestId: newRequestId(),
          expectedVersion: version.version,
          campuses: overrides,
        },
      );
      setNotice("已保存本版本校区差异价。");
      await Promise.all([
        queryClient.invalidateQueries({
          queryKey: ["campus-prices", version.id],
        }),
        queryClient.invalidateQueries({
          queryKey: ["campus-price-versions", currentProduct],
        }),
      ]);
    } catch (failure) {
      setError(errorText(failure, onUnauthorized));
    } finally {
      setSaving(false);
    }
  }

  function refreshPrices() {
    if (currentProduct) void versions.refetch();
    if (currentVersion) void prices.refetch();
    void campuses.refetch();
  }
  const editable =
    canMaintain &&
    !saving &&
    version?.status === "DRAFT" &&
    versions.isSuccess &&
    prices.isSuccess &&
    campuses.isSuccess &&
    campuses.data.length > 0 &&
    !versions.isFetching &&
    !prices.isFetching &&
    !campuses.isFetching;

  return (
    <Panel
      head={
        <Space wrap>
          <span style={{ fontSize: "var(--ts-font-section)", fontWeight: 600 }}>
            校区差异价
          </span>
          <Typography.Text type="secondary">
            同一价格版本按校区覆盖课程、课时与金额；发布时冻结，报名取本校区快照
          </Typography.Text>
        </Space>
      }
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {notice ? <Alert title={notice} type="success" showIcon /> : null}
      <Space wrap style={{ marginBottom: 8 }}>
        <Select
          aria-label="产品"
          style={{ width: 240 }}
          disabled={saving}
          value={currentProduct}
          placeholder="选择产品"
          options={products.map((item) => ({
            value: item.id,
            label: item.name,
          }))}
          onChange={(value) => {
            setNotice("");
            setError("");
            setProductId(value);
            setVersionId(undefined);
          }}
        />
        <Select
          aria-label="价格版本"
          style={{ width: 240 }}
          disabled={saving}
          value={currentVersion}
          placeholder="选择价格版本"
          options={(versions.data ?? []).map((item) => ({
            value: item.id,
            label: `第 ${item.versionNo} 版 · ${item.status === "DRAFT" ? "草稿" : item.status === "PUBLISHED" ? "已发布" : item.status === "RETIRED" ? "已停用" : item.status}`,
          }))}
          onChange={(value) => {
            setNotice("");
            setError("");
            setVersionId(value);
          }}
        />
        <Typography.Text type="secondary">
          {version
            ? `基准价 ${version.price} 元 / ${version.hours} 课时`
            : "先选择产品与版本"}
        </Typography.Text>
      </Space>
      <QueryContent
        embedded
        errorTitle="校区差异价加载失败"
        error={versions.error ?? campuses.error ?? prices.error}
        loading={versions.isLoading || prices.isLoading || campuses.isLoading}
        invalid={
          !currentProduct
            ? "请先新建产品"
            : versions.isSuccess && !version
              ? "请选择有效的价格版本或先起草价格"
              : undefined
        }
        onRetry={refreshPrices}
      >
        <Table
          scroll={{ x: 960 }}
          rowKey="id"
          size="small"
          dataSource={campuses.data ?? []}
          pagination={false}
          columns={[
            { title: "校区", dataIndex: "name" },
            {
              title: "覆盖价（元，留空用基准价）",
              width: 240,
              render: (_: unknown, campus: CampusOption) => (
                <Input
                  value={edits[campus.id]?.price ?? ""}
                  disabled={!editable}
                  placeholder={version?.price ?? ""}
                  onChange={(event) =>
                    patch(campus.id, "price", event.target.value)
                  }
                />
              ),
            },
            {
              title: "覆盖课时（留空继承）",
              width: 200,
              render: (_: unknown, campus: CampusOption) => (
                <Input
                  value={edits[campus.id]?.hours ?? ""}
                  disabled={!editable}
                  placeholder={version?.hours ?? ""}
                  onChange={(event) =>
                    patch(campus.id, "hours", event.target.value)
                  }
                />
              ),
            },
            {
              title: "覆盖服务费（留空继承）",
              width: 200,
              render: (_: unknown, campus: CampusOption) => (
                <Input
                  value={edits[campus.id]?.serviceFee ?? ""}
                  disabled={!editable}
                  placeholder={version?.serviceFee ?? ""}
                  onChange={(event) =>
                    patch(campus.id, "serviceFee", event.target.value)
                  }
                />
              ),
            },
            {
              title: "多课程明细（课时、金额合计须与校区一致）",
              width: 310,
              render: (_: unknown, campus: CampusOption) => {
                const edit = edits[campus.id];
                if (!(edit?.price || edit?.hours || edit?.serviceFee))
                  return "—";
                const lines = linesFor(campus.id);
                if (lines.length < 2) return "—";
                return lines.map((line, i) => (
                  <Space key={line.curriculumId}>
                    {line.curriculumName}
                    {(["hours", "amount"] as const).map((field) => {
                      const label = field === "hours" ? "课时" : "金额";
                      return (
                        <Input
                          key={field}
                          style={{ width: 90 }}
                          disabled={!editable}
                          aria-label={campus.name + line.curriculumName + label}
                          placeholder={label}
                          value={line[field]}
                          onChange={(event) => {
                            const value = event.target.value;
                            setEdits((prev) => ({
                              ...prev,
                              [campus.id]: {
                                ...prev[campus.id],
                                courses: lines.map((item, index) =>
                                  index === i
                                    ? { ...item, [field]: value }
                                    : item,
                                ),
                              },
                            }));
                          }}
                        />
                      );
                    })}
                  </Space>
                ));
              },
            },
            {
              title: "取值",
              width: 100,
              render: (_: unknown, campus: CampusOption) =>
                edits[campus.id]?.price ||
                edits[campus.id]?.hours ||
                edits[campus.id]?.serviceFee ? (
                  <Tag color="blue">已覆盖</Tag>
                ) : (
                  <Tag>基准价</Tag>
                ),
            },
          ]}
          locale={{ emptyText: "该学校还没有校区" }}
        />
      </QueryContent>
      {canMaintain && version && version.status !== "DRAFT" ? (
        <Typography.Text type="secondary">
          已发布版本不可改写差异价：请起草新版本后维护。
        </Typography.Text>
      ) : null}
      <Space wrap style={{ marginTop: 12 }}>
        <Button
          type="primary"
          disabled={!editable}
          loading={saving}
          onClick={() => void save()}
        >
          保存校区差异价
        </Button>
        <Button disabled={saving} onClick={refreshPrices}>
          刷新
        </Button>
      </Space>
    </Panel>
  );
}
