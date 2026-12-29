import { priceLabel } from "./priceLabel";
import { CampusPricePanel, GoodsPanel } from "./ProductSettingsPanels";
import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ProductCatalogWorkspace, PriceHistory } from "./ProductCatalog";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

const capabilities = {
  canRead: true,
  canMaintain: true,
  canPublish: true,
  schools: [{ id: "school-1", name: "测试学校", maintainable: true }],
};

const catalog = {
  schoolId: "school-1",
  groups: [
    {
      id: "group-1",
      name: "秋季班",
      active: true,
      version: 2,
    },
  ],
  curricula: [
    {
      id: "curriculum-1",
      name: "少儿英语",
      category: "常规",
      subject: "英语",
      active: true,
      version: 0,
    },
  ],
  products: [
    {
      id: "product-1",
      name: "少儿英语年卡",
      curriculumId: "curriculum-1",
      curriculumName: "少儿英语",
      groupId: "group-1",
      groupName: "秋季班",
      settlementMode: 1,
      active: true,
      version: 0,
      publishedPrice: {
        id: "price-1",
        productId: "product-1",
        versionNo: 1,
        price: "1000.00",
        hours: "10.00",
        serviceFee: "0.00",
        settlementMode: 1,
        effectiveFrom: "2026-01-01",
        effectiveTo: null,
        status: "PUBLISHED",
        version: 1,
      },
    },
  ],
};

function renderWithClient(ui: React.ReactElement) {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      {ui}
    </QueryClientProvider>,
  );
}

it("目录展示服务端返回的字符串价格，不参与本地计算", async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/product/capabilities")
      return { response: { ok: true, status: 200 }, data: capabilities };
    if (path === "/api/product/catalog")
      return { response: { ok: true, status: 200 }, data: catalog };
    throw new Error("unexpected path " + path);
  });
  // 班型、校区差异价与商品目录面板用原生 fetch 读取，这里统一给空列表。
  vi.stubGlobal(
    "fetch",
    vi.fn(async () => ({ ok: true, status: 200, json: async () => [] })),
  );
  renderWithClient(<ProductCatalogWorkspace onUnauthorized={vi.fn()} />);
  // 产品名在“产品与价格”表和“校区差异价”面板各出现一次，用 findAll 断言存在即可。
  expect((await screen.findAllByText("少儿英语年卡")).length).toBeGreaterThan(
    0,
  );
  expect(screen.getByText("1000.00 元 / 10.00 课时")).toBeTruthy();
  expect(screen.getByText("平均价格")).toBeTruthy();
  expect(screen.getAllByText("秋季班")).toHaveLength(2);
});

it("发布价格携带版本，已发布版本不可再次发布", async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/product/price-versions")
      return {
        response: { ok: true, status: 200 },
        data: [
          { ...catalog.products[0].publishedPrice },
          {
            id: "price-2",
            productId: "product-1",
            versionNo: 2,
            price: "1100.00",
            hours: "10.00",
            serviceFee: "0.00",
            settlementMode: 1,
            effectiveFrom: "2026-03-01",
            effectiveTo: null,
            status: "DRAFT",
            version: 0,
          },
        ],
      };
    throw new Error("unexpected path " + path);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 }, data: {} });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <PriceHistory
      product={catalog.products[0] as never}
      canPublish
      onClose={vi.fn()}
      onUnauthorized={vi.fn()}
    />,
  );
  expect(await screen.findByText("草稿")).toBeTruthy();
  const publish = screen.getByRole("button", { name: /发\s*布/ });
  await user.click(publish);
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/product/price-versions/{id}/publish",
  );
  expect(post.mock.calls[0][1].body).toEqual({ expectedVersion: 0 });
  expect(post.mock.calls[0][1].params.path.id).toBe("price-2");
});

it("无发布权限时只显示提示，不提供发布按钮", async () => {
  get.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: [{ ...catalog.products[0].publishedPrice }],
  });
  renderWithClient(
    <PriceHistory
      product={catalog.products[0] as never}
      canPublish={false}
      onClose={vi.fn()}
      onUnauthorized={vi.fn()}
    />,
  );
  expect(await screen.findByText("无发布权限")).toBeTruthy();
  expect(screen.queryByRole("button", { name: /发\s*布/ })).toBeNull();
});

it("校区差异价读取失败时禁止保存，重试成功后才允许修改草稿", async () => {
  let failed = true;
  let payload: unknown;
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  vi.stubGlobal(
    "fetch",
    vi.fn(async (path: string, init?: RequestInit) => {
      if (init?.method === "POST") payload = JSON.parse(String(init.body));
      if (path.endsWith("/campus-prices"))
        return failed
          ? Response.json({ detail: "读取差异价失败" }, { status: 500 })
          : Response.json([]);
      if (path.endsWith("/campuses"))
        return Response.json([{ id: "campus", name: "东校区" }]);
      return Response.json([
        { ...catalog.products[0].publishedPrice, status: "DRAFT" },
      ]);
    }),
  );
  renderWithClient(
    <CampusPricePanel
      schoolId="school-1"
      products={[{ id: "product-1", name: "少儿英语" }]}
      canMaintain
      onUnauthorized={vi.fn()}
    />,
  );
  await screen.findByText("校区差异价加载失败");
  const save = screen.getByText("保存校区差异价").closest("button");
  expect(save?.disabled).toBe(true);
  failed = false;
  await userEvent
    .setup({ pointerEventsCheck: 0 })
    .click(screen.getByText(/重\s*试/));
  await screen.findByText("东校区");
  await waitFor(() => expect(save?.disabled).toBe(false));
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  await user.type(screen.getByPlaceholderText("1000.00"), "920");
  await user.click(save!);
  await waitFor(() =>
    expect(payload).toMatchObject({
      campuses: [{ campusId: "campus", price: "920" }],
    }),
  );
});

it("创建商品不提交仅编辑可用的上架字段", async () => {
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  const send = vi.fn<(path: string, init: RequestInit) => Promise<Response>>(
    async () => new Response("[]"),
  );
  vi.stubGlobal("fetch", send);
  renderWithClient(
    <GoodsPanel schoolId="school-1" canMaintain onUnauthorized={vi.fn()} />,
  );
  await user.click(await screen.findByRole("button", { name: "新建商品" }));
  await user.type(screen.getByLabelText("编码"), "G45");
  await user.type(screen.getByLabelText("名称"), "教材");
  await user.type(screen.getByLabelText("单价（元）"), "50");
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));
  await waitFor(() => {
    const req = send.mock.calls.find(([, init]) => init.method === "POST");
    expect(req?.[0]).toBe("/api/product/goods");
    const body = JSON.parse(String(req?.[1].body));
    expect(body).toMatchObject({ code: "G45", schoolId: "school-1" });
    expect(body).not.toHaveProperty("active");
  });
}, 15000);

it("价格显示区分另收服务费和纯服务费", () => {
  expect(
    priceLabel({ price: "1200.00", hours: "12.00", serviceFee: "60.00" }),
  ).toBe("1200.00 元 / 12.00 课时，另收服务费 60.00 元");
  expect(
    priceLabel({ price: "0.00", hours: "0.00", serviceFee: "60.00" }),
  ).toBe("仅服务费 60.00 元");
});
