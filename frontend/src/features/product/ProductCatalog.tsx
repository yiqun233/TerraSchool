import { QueryContent } from "../../shared/ui/Page";
import { useSchoolId } from "../../app/school";
import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Drawer,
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
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  PageState,
  Panel,
  StatusTag,
  Toolbar,
} from "../../shared/ui/Page";
import { newRequestId } from "../../shared/ids";
import {
  CampusPricePanel,
  ClassModelPanel,
  GoodsPanel,
} from "./ProductSettingsPanels";

type Capabilities = components["schemas"]["ProductCapabilities"];
type Curriculum = components["schemas"]["Curriculum"];
type CourseProduct = components["schemas"]["CourseProduct"];
type PriceVersion = components["schemas"]["PriceVersion"];
type CreateCurriculum = components["schemas"]["CreateCurriculum"];
type ProductGroup = components["schemas"]["ProductGroup"];
type CreateProductGroup = components["schemas"]["CreateProductGroup"];
type UpdateProductGroup = components["schemas"]["UpdateProductGroup"];
type DraftPriceVersion = components["schemas"]["DraftPriceVersion"];

const MODE_LABEL: Record<number, string> = {
  0: "自动选择",
  1: "平均价格",
  2: "课程匹配",
  3: "完全匹配",
  4: "平均价格·退课时后实际费用",
  5: "完全匹配·退课时后实际费用",
};
const STATUS_LABEL: Record<string, string> = {
  DRAFT: "草稿",
  PUBLISHED: "已发布",
  RETIRED: "已停用",
};

/**
 * 课程与产品工作台。
 *
 * 金额与课时由服务端以十进制字符串返回与校验，页面只展示、不参与权威计算；发布使用独立权限，
 * 已发布的价格版本不可改写，改价需要起草新版本再发布。
 */
export function ProductCatalogWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [creatingCurriculum, setCreatingCurriculum] = useState(false);
  const [creatingGroup, setCreatingGroup] = useState(false);
  const [editingGroup, setEditingGroup] = useState<ProductGroup | null>(null);
  const [creatingProduct, setCreatingProduct] = useState(false);
  const [draftingFor, setDraftingFor] = useState<CourseProduct | null>(null);
  const [historyFor, setHistoryFor] = useState<CourseProduct | null>(null);
  const [campusFor, setCampusFor] = useState<CourseProduct | null>(null);
  const [curriculaFor, setCurriculaFor] = useState<CourseProduct | null>(null);
  const [error, setError] = useState("");

  const capabilities = useQuery({
    queryKey: ["product-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/product/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取课程产品权限");
      return data;
    },
  });
  const current = schoolId ?? capabilities.data?.schools?.[0]?.id;
  const school = capabilities.data?.schools?.find(
    (item) => item.id === current,
  );
  const catalog = useQuery({
    queryKey: ["product-catalog", current],
    enabled: !!school && !!capabilities.data?.canRead && !capabilities.error,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/product/catalog", {
        params: { query: { schoolId: current! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取课程与产品，请核对当前权限");
      return data;
    },
  });

  if (capabilities.error)
    return (
      <PageState
        title="课程与产品"
        description="正在确认当前账号的课程产品权限。"
        stateTitle="无法读取课程产品权限"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState
        title="课程与产品"
        description="正在确认当前账号的课程产品权限。"
        loading
      />
    );
  if (!capabilities.data?.canRead)
    return (
      <PageState
        title="课程与产品"
        stateTitle="没有课程产品读取权限"
        stateHint="请联系管理员开通课程与产品查看权限。"
      />
    );
  const schools = capabilities.data.schools ?? [];
  if (schools.length === 0)
    return (
      <PageState
        title="课程与产品"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，课程与产品才会可用。"
      />
    );

  if (!school)
    return (
      <PageState
        title="课程与产品"
        stateTitle="当前学校不在课程产品查看范围内"
        stateHint="请切换学校或联系管理员。"
      />
    );
  return (
    <Page>
      <PageHeader
        title="课程与产品"
        description="课程、产品组与价格按学校维护。价格与课时由服务端校验，发布后不可改写；历史版本保留。"
        actions={
          <>
            {school?.maintainable && catalog.isSuccess ? (
              <>
                <Button
                  onClick={() => {
                    setError("");
                    setCreatingGroup(true);
                  }}
                >
                  新建产品组
                </Button>
                <Button
                  onClick={() => {
                    setError("");
                    setCreatingCurriculum(true);
                  }}
                >
                  新建课程
                </Button>
                <Button
                  type="primary"
                  onClick={() => {
                    setError("");
                    setCreatingProduct(true);
                  }}
                >
                  新建产品
                </Button>
              </>
            ) : null}
            <Button
              onClick={() => void catalog.refetch()}
              loading={catalog.isFetching}
            >
              刷新
            </Button>
          </>
        }
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 220 }}
            value={current}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => setSchoolId(value)}
          />
        )}
        <Typography.Text type="secondary">
          {catalog.isSuccess
            ? "课程 " +
              (catalog.data.curricula?.length ?? 0) +
              " 门 · 产品组 " +
              (catalog.data.groups?.length ?? 0) +
              " 个 · 产品 " +
              (catalog.data.products?.length ?? 0) +
              " 个"
            : null}
        </Typography.Text>
      </Toolbar>
      {error ? <Alert title={error} type="error" showIcon /> : null}
      <QueryContent
        embedded
        error={catalog.error}
        errorTitle="课程与产品加载失败"
        loading={catalog.isLoading}
        onRetry={() => void catalog.refetch()}
      >
        <Panel
          head={
            <span
              style={{ fontSize: "var(--ts-font-section)", fontWeight: 600 }}
            >
              课程
            </span>
          }
        >
          <Table
            scroll={{ x: 680 }}
            rowKey="id"
            size="small"
            loading={catalog.isFetching}
            dataSource={catalog.data?.curricula ?? []}
            pagination={false}
            columns={[
              { title: "名称", dataIndex: "name" },
              { title: "类型", dataIndex: "category" },
              { title: "科目", dataIndex: "subject" },
              {
                title: "状态",
                dataIndex: "active",
                render: (active: boolean) =>
                  active ? (
                    <StatusTag tone="ok">启用</StatusTag>
                  ) : (
                    <StatusTag tone="neutral">停用</StatusTag>
                  ),
              },
            ]}
            locale={{ emptyText: "该学校还没有课程" }}
          />
        </Panel>
        <Panel
          head={
            <span
              style={{ fontSize: "var(--ts-font-section)", fontWeight: 600 }}
            >
              产品组
            </span>
          }
        >
          <Table
            scroll={{ x: 620 }}
            rowKey="id"
            size="small"
            loading={catalog.isFetching}
            dataSource={catalog.data?.groups ?? []}
            pagination={false}
            columns={[
              { title: "名称", dataIndex: "name" },
              {
                title: "状态",
                dataIndex: "active",
                render: (active: boolean) =>
                  active ? (
                    <StatusTag tone="ok">启用</StatusTag>
                  ) : (
                    <StatusTag tone="neutral">停用</StatusTag>
                  ),
              },
              {
                // 编辑入口属于产品组本身：之前它挂在课程表上，点“编辑”会用课程 id 去改产品组。
                title: "操作",
                render: (_: unknown, group: ProductGroup) =>
                  school?.maintainable ? (
                    <Button size="small" onClick={() => setEditingGroup(group)}>
                      编辑
                    </Button>
                  ) : null,
              },
            ]}
            locale={{ emptyText: "该学校还没有产品组" }}
          />
        </Panel>
        <Panel
          head={
            <span
              style={{ fontSize: "var(--ts-font-section)", fontWeight: 600 }}
            >
              产品与价格
            </span>
          }
        >
          <Table
            rowKey="id"
            size="small"
            loading={catalog.isFetching}
            dataSource={catalog.data?.products ?? []}
            scroll={{ x: 1100 }}
            pagination={false}
            columns={[
              { title: "产品", dataIndex: "name" },
              { title: "课程", dataIndex: "curriculumName" },
              {
                title: "产品组",
                render: (_: unknown, product: CourseProduct) =>
                  school?.maintainable ? (
                    <ProductGroupAssigner
                      product={product}
                      groups={catalog.data?.groups ?? []}
                      onChanged={() => void catalog.refetch()}
                      onUnauthorized={onUnauthorized}
                    />
                  ) : (
                    (product.groupName ?? "未分组")
                  ),
              },
              {
                title: "课程组合",
                render: (_: unknown, product: CourseProduct) =>
                  school?.maintainable ? (
                    <Button
                      size="small"
                      onClick={() => setCurriculaFor(product)}
                    >
                      {(product.curricula ?? []).length > 1
                        ? `${(product.curricula ?? []).length} 门课程`
                        : "课程组合"}
                    </Button>
                  ) : (
                    (product.curricula ?? [])
                      .map((item) => item.curriculumName)
                      .join("、") || product.curriculumName
                  ),
              },
              {
                title: "可售校区",
                render: (_: unknown, product: CourseProduct) =>
                  school?.maintainable ? (
                    <Button size="small" onClick={() => setCampusFor(product)}>
                      可售校区
                    </Button>
                  ) : (
                    "请向产品管理员确认"
                  ),
              },
              {
                title: "结算模式",
                dataIndex: "settlementMode",
                render: (mode: number) => MODE_LABEL[mode] ?? mode,
              },
              {
                title: "当前价格",
                render: (_: unknown, product: CourseProduct) =>
                  product.publishedPrice
                    ? product.publishedPrice.price === "0.00" &&
                      product.publishedPrice.hours === "0.00"
                      ? `仅服务费 ${product.publishedPrice.serviceFee} 元`
                      : `${product.publishedPrice.price} 元 / ${product.publishedPrice.hours} 课时`
                    : "未发布",
              },
              {
                title: "状态",
                dataIndex: "active",
                render: (active: boolean) =>
                  active ? (
                    <StatusTag tone="ok">在售</StatusTag>
                  ) : (
                    <StatusTag tone="neutral">停售</StatusTag>
                  ),
              },
              {
                title: "操作",
                key: "actions",
                render: (_: unknown, product: CourseProduct) => (
                  <Space>
                    {school?.maintainable ? (
                      <Button
                        size="small"
                        onClick={() => setDraftingFor(product)}
                      >
                        起草价格
                      </Button>
                    ) : null}
                    <Button size="small" onClick={() => setHistoryFor(product)}>
                      价格版本
                    </Button>
                  </Space>
                ),
              },
            ]}
            locale={{ emptyText: "该学校还没有产品" }}
          />
        </Panel>
        {current ? (
          <>
            <ClassModelPanel
              schoolId={current}
              canMaintain={!!school?.maintainable}
              onUnauthorized={onUnauthorized}
            />
            <CampusPricePanel
              schoolId={current}
              products={(catalog.data?.products ?? []).map((item) => ({
                id: item.id!,
                name: item.name!,
              }))}
              canMaintain={!!school?.maintainable}
              onUnauthorized={onUnauthorized}
            />
            <GoodsPanel
              schoolId={current}
              canMaintain={!!school?.maintainable}
              onUnauthorized={onUnauthorized}
            />
          </>
        ) : null}
      </QueryContent>
      {creatingCurriculum ? (
        <CurriculumCreator
          schools={schools.filter((item) => item.maintainable)}
          schoolId={current!}
          onCancel={() => setCreatingCurriculum(false)}
          onCreated={() => {
            setCreatingCurriculum(false);
            void catalog.refetch();
          }}
        />
      ) : null}
      {creatingGroup ? (
        <ProductGroupCreator
          schoolId={current!}
          onCancel={() => setCreatingGroup(false)}
          onCreated={() => {
            setCreatingGroup(false);
            void catalog.refetch();
          }}
        />
      ) : null}
      {editingGroup ? (
        <ProductGroupEditor
          group={editingGroup}
          onCancel={() => setEditingGroup(null)}
          onSaved={() => {
            setEditingGroup(null);
            void catalog.refetch();
          }}
        />
      ) : null}
      {creatingProduct && catalog.data ? (
        <ProductCreator
          schoolId={current!}
          curricula={catalog.data.curricula ?? []}
          onCancel={() => setCreatingProduct(false)}
          onCreated={() => {
            setCreatingProduct(false);
            void catalog.refetch();
          }}
        />
      ) : null}
      {draftingFor ? (
        <PriceDrafter
          product={draftingFor}
          onCancel={() => setDraftingFor(null)}
          onDrafted={() => {
            setDraftingFor(null);
            void catalog.refetch();
            setHistoryFor(draftingFor);
          }}
        />
      ) : null}
      {historyFor ? (
        <PriceHistory
          product={historyFor}
          canPublish={!!capabilities.data?.canPublish}
          onClose={() => {
            setHistoryFor(null);
            void catalog.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {campusFor && current ? (
        <CampusScopeEditor
          product={campusFor}
          schoolId={current}
          onClose={() => setCampusFor(null)}
          onSaved={() => {
            setCampusFor(null);
            void catalog.refetch();
          }}
        />
      ) : null}
      {curriculaFor && current ? (
        <CurriculaEditor
          product={curriculaFor}
          curricula={catalog.data?.curricula ?? []}
          onClose={() => setCurriculaFor(null)}
          onSaved={() => {
            setCurriculaFor(null);
            void catalog.refetch();
          }}
        />
      ) : null}
    </Page>
  );
}

/** 新建课程；结果不确定时保留同一请求身份重试。 */
export function CurriculumCreator({
  schools,
  schoolId,
  onCancel,
  onCreated,
}: {
  schools: Capabilities["schools"];
  schoolId: string;
  onCancel: () => void;
  onCreated: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();
  const pending = useRef<CreateCurriculum | null>(null);

  async function save() {
    const values = await form.validateFields();
    const body: CreateCurriculum = {
      requestId: pending.current?.requestId ?? newRequestId(),
      schoolId,
      name: values.name,
      category: values.category || undefined,
      subject: values.subject || undefined,
    };
    if (!pending.current) pending.current = body;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/product/curricula", {
        headers: { [token.headerName!]: token.token! },
        body: pending.current,
      });
      if (!response.ok) {
        if (response.status >= 500 || response.status === 408) {
          setError("结果尚未确认，请使用相同内容重试。");
        } else if (response.status === 409) {
          pending.current = null;
          setError("该学校已有同名课程，或请求号与内容不一致。");
        } else {
          pending.current = null;
          setError("课程创建失败，请核对权限与必填项。");
        }
        return;
      }
      pending.current = null;
      onCreated();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="新建课程"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Form form={form} layout="vertical">
        <Form.Item
          label="课程名称"
          name="name"
          rules={[
            { required: true, whitespace: true, message: "请输入课程名称" },
          ]}
        >
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Form.Item label="课程类型" name="category">
          <Input maxLength={50} disabled={busy} />
        </Form.Item>
        <Form.Item label="科目" name="subject">
          <Input maxLength={50} disabled={busy} />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          创建课程
        </Button>
        <Typography.Text type="secondary" style={{ marginLeft: 8 }}>
          可选学校：
          {(schools ?? []).map((item) => item.name).join("、") || "无"}
        </Typography.Text>
      </Form>
    </Modal>
  );
}

/** 新建产品组；结果不确定时保留同一请求身份重试。 */
function ProductGroupCreator({
  schoolId,
  onCancel,
  onCreated,
}: {
  schoolId: string;
  onCancel: () => void;
  onCreated: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();
  const pending = useRef<CreateProductGroup | null>(null);

  async function save() {
    const values = await form.validateFields();
    const body: CreateProductGroup = {
      requestId: pending.current?.requestId ?? newRequestId(),
      schoolId,
      name: values.name,
    };
    if (!pending.current) pending.current = body;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/product/groups", {
        headers: { [token.headerName!]: token.token! },
        body: pending.current,
      });
      if (!response.ok) {
        if (response.status >= 500 || response.status === 408) {
          setError("结果尚未确认，请使用相同内容重试。");
        } else {
          pending.current = null;
          setError("产品组创建失败，请核对名称、学校和权限。");
        }
        return;
      }
      pending.current = null;
      onCreated();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="新建产品组"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Form form={form} layout="vertical">
        <Form.Item
          label="产品组名称"
          name="name"
          rules={[{ required: true, whitespace: true, message: "请输入名称" }]}
        >
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Button type="primary" onClick={() => void save()} loading={busy}>
          创建产品组
        </Button>
      </Form>
    </Modal>
  );
}

function ProductGroupEditor({
  group,
  onCancel,
  onSaved,
}: {
  group: ProductGroup;
  onCancel: () => void;
  onSaved: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();
  async function save() {
    const values = await form.validateFields();
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const body: UpdateProductGroup = {
        expectedVersion: group.version!,
        name: values.name,
        active: values.active,
      };
      const { response } = await api.POST("/api/product/groups/{id}/update", {
        params: { path: { id: group.id! } },
        headers: { [token.headerName!]: token.token! },
        body,
      });
      if (!response.ok) {
        setError(
          response.status === 409
            ? "产品组已变化，请刷新后重试。"
            : "保存失败，请核对权限。",
        );
        return;
      }
      onSaved();
    } catch {
      setError("网络中断，保存结果未确认，请刷新核对。");
    } finally {
      setBusy(false);
    }
  }
  return (
    <Modal
      title="编辑产品组"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{ name: group.name, active: group.active }}
      >
        <Form.Item
          label="产品组名称"
          name="name"
          rules={[{ required: true, whitespace: true, message: "请输入名称" }]}
        >
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Form.Item label="启用" name="active">
          <Select
            disabled={busy}
            options={[
              { value: true, label: "启用" },
              { value: false, label: "停用" },
            ]}
          />
        </Form.Item>
        <Button type="primary" onClick={() => void save()} loading={busy}>
          保存
        </Button>
      </Form>
    </Modal>
  );
}

function ProductGroupAssigner({
  product,
  groups,
  onChanged,
  onUnauthorized,
}: {
  product: CourseProduct;
  groups: ProductGroup[];
  onChanged: () => void;
  onUnauthorized: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  async function assign(groupId: string | undefined) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = groupId
        ? await api.POST("/api/product/products/{id}/group", {
            params: { path: { id: product.id! } },
            headers: { [token.headerName!]: token.token! },
            body: { expectedVersion: product.version!, groupId },
          })
        : await api.POST("/api/product/products/{id}/group/clear", {
            params: { path: { id: product.id! } },
            headers: { [token.headerName!]: token.token! },
            body: { expectedVersion: product.version! },
          });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          response.status === 409
            ? "产品已变化，请刷新后重试。"
            : "归组失败，请检查权限。",
        );
        return;
      }
      onChanged();
    } catch {
      setError("网络中断，归组结果未确认，请刷新核对。");
    } finally {
      setBusy(false);
    }
  }
  return (
    <Space size={4}>
      <Select
        aria-label={`${product.name}产品组`}
        size="small"
        style={{ minWidth: 128 }}
        value={product.groupId ?? ""}
        loading={busy}
        disabled={busy}
        onChange={(value: string) => void assign(value || undefined)}
        options={[
          { value: "", label: "未分组" },
          ...groups
            .filter((group) => group.active)
            .map((group) => ({ value: group.id, label: group.name })),
        ]}
      />
      {error ? <Typography.Text type="danger">{error}</Typography.Text> : null}
    </Space>
  );
}

/** 新建产品；课程必须属于同一学校。 */
export function ProductCreator({
  schoolId,
  curricula,
  onCancel,
  onCreated,
}: {
  schoolId: string;
  curricula: Curriculum[];
  onCancel: () => void;
  onCreated: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();
  const pending = useRef<components["schemas"]["CreateProduct"] | null>(null);

  async function save() {
    const values = await form.validateFields();
    const body: components["schemas"]["CreateProduct"] = {
      requestId: pending.current?.requestId ?? newRequestId(),
      schoolId,
      curriculumId: values.curriculumId,
      name: values.name,
      settlementMode: values.settlementMode ?? 1,
      oneOnOne: values.oneOnOne ?? false,
    };
    if (!pending.current) pending.current = body;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/product/products", {
        headers: { [token.headerName!]: token.token! },
        body: pending.current,
      });
      if (!response.ok) {
        if (response.status >= 500 || response.status === 408) {
          setError("结果尚未确认，请使用相同内容重试。");
        } else if (response.status === 409) {
          pending.current = null;
          setError("该学校已有同名产品，或请求号与内容不一致。");
        } else {
          pending.current = null;
          setError("产品创建失败，请核对课程归属与权限。");
        }
        return;
      }
      pending.current = null;
      onCreated();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="新建产品"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Form form={form} layout="vertical" initialValues={{ settlementMode: 1 }}>
        <Form.Item
          label="所属课程"
          name="curriculumId"
          rules={[{ required: true, message: "请选择课程" }]}
        >
          <Select
            options={curricula.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item
          label="产品名称"
          name="name"
          rules={[
            { required: true, whitespace: true, message: "请输入产品名称" },
          ]}
        >
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Form.Item label="结算模式" name="settlementMode">
          <Select
            options={Object.entries(MODE_LABEL).map(([value, label]) => ({
              value: Number(value),
              label,
            }))}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item
          label="一对一产品"
          name="oneOnOne"
          valuePropName="checked"
          extra="勾选后，报名审核通过会自动建一对一班级并进班"
        >
          <Switch disabled={busy} />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          创建产品
        </Button>
      </Form>
    </Modal>
  );
}

/** 起草价格版本：金额与课时以字符串提交，服务端校验精度。 */
export function PriceDrafter({
  product,
  onCancel,
  onDrafted,
}: {
  product: CourseProduct;
  onCancel: () => void;
  onDrafted: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();
  const pending = useRef<DraftPriceVersion | null>(null);

  async function save() {
    const values = await form.validateFields();
    const body: DraftPriceVersion = {
      requestId: pending.current?.requestId ?? newRequestId(),
      productId: product.id!,
      price: String(values.price),
      hours: String(values.hours),
      serviceFee: String(values.serviceFee ?? 0),
      serviceFeeItems: values.serviceFeeItems,
      settlementMode: values.settlementMode ?? product.settlementMode ?? 1,
      studyDays: values.studyDays ?? undefined,
      effectiveFrom: values.effectiveFrom,
      effectiveTo: values.effectiveTo || undefined,
    };
    if (!pending.current) pending.current = body;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/product/price-versions", {
        headers: { [token.headerName!]: token.token! },
        body: pending.current,
      });
      if (!response.ok) {
        if (response.status >= 500 || response.status === 408) {
          setError("结果尚未确认，请使用相同内容重试。");
        } else {
          pending.current = null;
          setError("价格草稿创建失败，请核对金额、课时与日期。");
        }
        return;
      }
      pending.current = null;
      onDrafted();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`起草价格：${product.name}`}
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Form form={form} layout="vertical">
        <Form.Item
          label="价格（元）"
          name="price"
          rules={[{ required: true, message: "请输入价格" }]}
          extra="普通产品的价格与课时均须大于零；仅服务费产品将价格和课时都填 0，并填写正数服务费。"
        >
          <Input placeholder="1000.00" maxLength={16} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="购买课时"
          name="hours"
          rules={[{ required: true, message: "请输入课时" }]}
        >
          <Input placeholder="10.00" maxLength={12} disabled={busy} />
        </Form.Item>
        <Form.Item label="服务费（元）" name="serviceFee">
          <Input placeholder="0.00" maxLength={16} disabled={busy} />
        </Form.Item>
        <Form.List name="serviceFeeItems">
          {(fields, { add, remove }) => (
            <div style={{ marginBottom: 16 }}>
              {fields.map(({ key, name }, index) => (
                <Space key={key} align="baseline" wrap>
                  <Form.Item
                    name={[name, "name"]}
                    label={`服务费项目 ${index + 1}`}
                    rules={[{ required: true }]}
                  >
                    <Input maxLength={80} disabled={busy} />
                  </Form.Item>
                  <Form.Item
                    name={[name, "amount"]}
                    label="项目金额（元）"
                    rules={[{ required: true }]}
                  >
                    <Input maxLength={16} disabled={busy} />
                  </Form.Item>
                  <Form.Item
                    name={[name, "refundPolicy"]}
                    label="退费政策"
                    initialValue="STANDARD"
                  >
                    <Select
                      style={{ width: 170 }}
                      disabled={busy}
                      options={[
                        { value: "STANDARD", label: "服务项目" },
                        { value: "GOODS", label: "实物须退回验收" },
                        { value: "THIRD_PARTY", label: "第三方按追回额" },
                        { value: "NON_REFUNDABLE", label: "不可退，例外特批" },
                        { value: "EXTERNAL", label: "原业务办理" },
                      ]}
                    />
                  </Form.Item>
                  <Button disabled={busy} onClick={() => remove(name)}>
                    删除
                  </Button>
                </Space>
              ))}
              <Button
                disabled={busy || fields.length >= 30}
                onClick={() => add()}
              >
                添加服务费项目
              </Button>
            </div>
          )}
        </Form.List>
        <Form.Item
          label="结算模式"
          name="settlementMode"
          extra="已实现模式 1 平均价格、2 课程匹配、3 完全匹配、4/5 退课后实际费用；模式 0（自动）依赖班型，发布会失败。"
        >
          <Select
            options={Object.entries(MODE_LABEL)
              .filter(([value]) => [1, 2, 3, 4, 5].includes(Number(value)))
              .map(([value, label]) => ({ value: Number(value), label }))}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item label="学习期限（天）" name="studyDays">
          <InputNumber
            min={1}
            max={3650}
            disabled={busy}
            style={{ width: "100%" }}
          />
        </Form.Item>
        <Form.Item
          label="生效日期"
          name="effectiveFrom"
          rules={[{ required: true, message: "请输入生效日期" }]}
        >
          <Input placeholder="YYYY-MM-DD" maxLength={10} disabled={busy} />
        </Form.Item>
        <Form.Item label="失效日期" name="effectiveTo">
          <Input
            placeholder="留空表示长期有效"
            maxLength={10}
            disabled={busy}
          />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          保存草稿
        </Button>
      </Form>
    </Modal>
  );
}

/** 价格版本历史；发布与停用需要独立 PRICE_PUBLISH 权限。 */
export function PriceHistory({
  product,
  canPublish,
  onClose,
  onUnauthorized,
}: {
  product: CourseProduct;
  canPublish: boolean;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const versions = useQuery({
    queryKey: ["price-versions", product.id],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/product/price-versions", {
        params: { query: { productId: product.id! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取价格版本");
      return data;
    },
  });

  async function action(
    version: PriceVersion,
    operation: "publish" | "retire",
  ) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const request = {
        params: { path: { id: version.id! } },
        headers: { [token.headerName!]: token.token! },
        body: { expectedVersion: version.version },
      };
      const { response } =
        operation === "publish"
          ? await api.POST("/api/product/price-versions/{id}/publish", request)
          : await api.POST("/api/product/price-versions/{id}/retire", request);
      if (response.status === 409) {
        setError("版本已变化，请重新读取后再操作。");
        await versions.refetch();
        return;
      }
      if (!response.ok) {
        setError("操作失败，请核对定价发布权限。");
        return;
      }
      await versions.refetch();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Drawer
      title={`价格版本：${product.name}`}
      open
      size="large"
      onClose={onClose}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <QueryContent
        embedded
        error={versions.error}
        loading={versions.isLoading}
        onRetry={() => void versions.refetch()}
        errorTitle="价格版本加载失败"
      >
        <Table
          scroll={{ x: 860 }}
          rowKey="id"
          size="small"
          loading={versions.isPending}
          dataSource={versions.data ?? []}
          pagination={false}
          columns={[
            { title: "版本", dataIndex: "versionNo" },
            {
              title: "价格/课时",
              render: (_: unknown, version: PriceVersion) =>
                version.price === "0.00" && version.hours === "0.00"
                  ? `仅服务费 ${version.serviceFee} 元`
                  : `${version.price} 元 / ${version.hours} 课时`,
            },
            {
              title: "有效期",
              render: (_: unknown, version: PriceVersion) =>
                `${version.effectiveFrom} ~ ${version.effectiveTo ?? "长期"}`,
            },
            {
              title: "状态",
              dataIndex: "status",
              render: (status: string) => (
                <Tag
                  color={
                    status === "PUBLISHED"
                      ? "green"
                      : status === "DRAFT"
                        ? "blue"
                        : undefined
                  }
                >
                  {STATUS_LABEL[status] ?? status}
                </Tag>
              ),
            },
            {
              title: "操作",
              key: "actions",
              render: (_: unknown, version: PriceVersion) =>
                canPublish ? (
                  version.status === "DRAFT" ? (
                    <Button
                      size="small"
                      disabled={busy}
                      onClick={() => void action(version, "publish")}
                    >
                      发布
                    </Button>
                  ) : version.status === "PUBLISHED" ? (
                    <Button
                      size="small"
                      danger
                      disabled={busy}
                      onClick={() => void action(version, "retire")}
                    >
                      停用
                    </Button>
                  ) : null
                ) : (
                  <Typography.Text type="secondary">无发布权限</Typography.Text>
                ),
            },
          ]}
          locale={{ emptyText: "该产品还没有价格版本" }}
        />
      </QueryContent>
    </Drawer>
  );
}

/** 产品可售校区：空选表示该校所有校区均可售。 */
function CampusScopeEditor({
  product,
  schoolId,
  onClose,
  onSaved,
}: {
  product: CourseProduct;
  schoolId: string;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [selected, setSelected] = useState<string[]>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const campuses = useQuery({
    queryKey: ["campuses", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/campuses",
        { params: { path: { schoolId } }, signal },
      );
      if (!response.ok || !data) throw new Error("无法读取校区");
      return data;
    },
  });
  const scope = useQuery({
    queryKey: ["product-campuses", product.id],
    enabled: !!product.id,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/product/products/{id}/campuses",
        { params: { path: { id: product.id! } }, signal },
      );
      if (!response.ok || !data) throw new Error("无法读取可售校区");
      return data;
    },
  });
  useEffect(() => {
    if (scope.data) setSelected((previous) => previous ?? scope.data);
  }, [scope.data]);

  async function save() {
    if (product.version === undefined) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/product/products/{id}/campuses",
        {
          headers: { [token.headerName!]: token.token! },
          params: { path: { id: product.id! } },
          body: {
            requestId: newRequestId(),
            expectedVersion: product.version,
            campusIds: selected ?? [],
          },
        },
      );
      if (!response.ok) {
        setError(
          response.status === 409
            ? "产品已被他人修改，请刷新后重试。"
            : "保存失败，请核对校区归属与权限。",
        );
        return;
      }
      onSaved();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="可售校区"
      open
      onCancel={onClose}
      mask={{ closable: !busy }}
      onOk={() => void save()}
      okText="保存"
      confirmLoading={busy}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Alert
        type="info"
        showIcon
        title="不选任何校区表示该校所有校区均可售；只选部分校区时，其余校区报名会被拒绝。"
      />
      <Select
        mode="multiple"
        style={{ width: "100%", marginTop: 12 }}
        placeholder="选择可售校区（留空为全部）"
        loading={campuses.isPending || scope.isPending}
        value={selected ?? []}
        onChange={(value) => setSelected(value)}
        options={(campuses.data ?? []).map((item) => ({
          value: item.id!,
          label: item.name,
        }))}
      />
    </Modal>
  );
}

/** 编辑产品包含的课程与课时分配；第一门成为主课程。 */
function CurriculaEditor({
  product,
  curricula,
  onClose,
  onSaved,
}: {
  product: CourseProduct;
  curricula: Curriculum[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [rows, setRows] = useState<
    { curriculumId?: string; hours: number; amount?: string }[]
  >([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => {
    const saved = product.curricula ?? [];
    setRows(
      saved.length > 0
        ? saved.map((item) => ({
            curriculumId: item.curriculumId,
            hours: Number(item.hours ?? 0),
            amount: item.amount,
          }))
        : [{ curriculumId: product.curriculumId, hours: 0 }],
    );
  }, [product.id]);

  const total = rows.reduce((sum, row) => sum + (row.hours || 0), 0);

  async function save() {
    if (product.version === undefined) return;
    const items = rows
      .filter((row) => row.curriculumId)
      .map((row) => ({
        curriculumId: row.curriculumId!,
        hours: (row.hours || 0).toFixed(2),
        amount: row.amount?.trim() || undefined,
      }));
    if (items.length === 0) {
      setError("至少选择一门课程");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/product/products/{id}/curricula",
        {
          headers: { [token.headerName!]: token.token! },
          params: { path: { id: product.id! } },
          body: {
            requestId: newRequestId(),
            expectedVersion: product.version,
            items,
          },
        },
      );
      if (!response.ok) {
        if (response.status === 409)
          throw new Error("产品已被他人修改，请刷新后重试。");
        if (response.status === 403) throw new Error("没有该产品的维护权限");
        throw new Error("保存课程组合失败");
      }
      onSaved();
    } catch (problem) {
      setError((problem as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="课程组合"
      open
      onCancel={onClose}
      mask={{ closable: !busy }}
      onOk={() => void save()}
      okText="保存"
      confirmLoading={busy}
      width={640}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Alert
        type="info"
        showIcon
        title="第一门课程为主课程。各课程金额可全部填写，也可留空按课时比例分配。发布价格时将固定课程和金额。"
      />
      <div style={{ marginTop: 12 }}>
        {rows.map((row, index) => (
          <Space
            key={index}
            style={{ display: "flex", marginBottom: 8 }}
            align="start"
            wrap
          >
            <Select
              style={{ width: 260 }}
              placeholder="选择课程"
              value={row.curriculumId}
              onChange={(value) =>
                setRows((previous) =>
                  previous.map((item, itemIndex) =>
                    itemIndex === index
                      ? { ...item, curriculumId: value }
                      : item,
                  ),
                )
              }
              options={curricula.map((item) => ({
                value: item.id!,
                label: item.name,
              }))}
            />
            <InputNumber
              min={0}
              precision={2}
              addonAfter="课时"
              value={row.hours}
              onChange={(value) =>
                setRows((previous) =>
                  previous.map((item, itemIndex) =>
                    itemIndex === index
                      ? { ...item, hours: Number(value ?? 0) }
                      : item,
                  ),
                )
              }
            />
            <Input
              aria-label={`第 ${index + 1} 门课程金额`}
              style={{ width: 120 }}
              inputMode="decimal"
              placeholder="按比例分配"
              value={row.amount ?? ""}
              onChange={(event) => {
                const amount = event.target.value;
                setRows((previous) =>
                  previous.map((item, i) =>
                    i === index ? { ...item, amount } : item,
                  ),
                );
              }}
            />
            <Button
              danger
              size="small"
              disabled={rows.length <= 1}
              onClick={() =>
                setRows((previous) =>
                  previous.filter((_, itemIndex) => itemIndex !== index),
                )
              }
            >
              移除
            </Button>
          </Space>
        ))}
        <Space>
          <Button
            onClick={() => setRows((previous) => [...previous, { hours: 0 }])}
          >
            添加课程
          </Button>
          <Typography.Text type="secondary">
            合计 {total.toFixed(2)} 课时；须等于已发布价格版本的课时
          </Typography.Text>
        </Space>
      </div>
    </Modal>
  );
}
