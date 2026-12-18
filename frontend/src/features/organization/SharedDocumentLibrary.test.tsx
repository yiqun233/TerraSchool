import { SchoolContext } from "../../app/school";
import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { App as AntApp } from "antd";
import { SharedDocumentLibrary } from "./SharedDocumentLibrary";

const { get, csrf, saveBlob, fetchMock, sessionState } = vi.hoisted(() => ({
  get: vi.fn(),
  csrf: vi.fn(),
  saveBlob: vi.fn(),
  fetchMock: vi.fn(),
  sessionState: {
    canRead: true,
    canMaintain: false,
    readableSchoolIds: ["school-a"] as string[],
  },
}));

vi.mock("../../shared/http", () => ({
  api: { GET: get },
  csrf,
  saveBlob,
  SessionExpired: class SessionExpired extends Error {},
}));

vi.mock("../../app/session", () => ({
  useSession: () => ({
    session: {
      accountId: "account-1",
      tenantId: "tenant-1",
      tenantAdmin: false,
    },
    permissions: {
      accountId: "account-1",
      tenantId: "tenant-1",
      readableSchoolIds: sessionState.readableSchoolIds,
      grantedActions: [
        ...(sessionState.canRead ? ["DOCUMENT_READ"] : []),
        ...(sessionState.canMaintain ? ["DOCUMENT_MAINTAIN"] : []),
      ],
    },
    permissionsLoading: false,
    onUnauthorized: vi.fn(),
    reload: vi.fn(),
  }),
}));

const categories = [
  {
    id: "category-1",
    schoolId: "school-a",
    name: "制度汇编",
    sortOrder: 0,
    active: true,
    version: 0,
  },
  {
    id: "category-2",
    schoolId: "school-a",
    name: "培训资料",
    sortOrder: 1,
    active: false,
    version: 1,
  },
];

const publishedDocument = {
  id: "document-1",
  schoolId: "school-a",
  categoryId: "category-1",
  categoryName: "制度汇编",
  title: "员工手册",
  description: "现行版",
  visibility: "SCHOOL",
  campusId: null,
  campusName: null,
  status: "PUBLISHED",
  currentVersionId: "version-1",
  currentVersionNo: 1,
  currentVersionName: "员工手册.pdf",
  currentVersionSize: 1024,
  versionCount: 1,
  version: 0,
  updatedAt: "2026-12-01T08:00:00Z",
};

const draftDocument = {
  ...publishedDocument,
  id: "document-2",
  title: "待发布制度",
  status: "DRAFT",
  currentVersionId: null,
  currentVersionNo: null,
  currentVersionName: null,
  currentVersionSize: null,
  versionCount: 0,
};

const versions = [
  {
    id: "version-1",
    documentId: "document-1",
    versionNo: 1,
    name: "员工手册.pdf",
    contentType: "application/pdf",
    size: 1024,
    sha256: "a".repeat(64),
    uploadedBy: "account-1",
    uploadedAt: "2026-12-01T08:00:00Z",
    current: true,
  },
];

let documents: unknown[] = [];

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

function renderPage() {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <AntApp>
      <QueryClientProvider client={client}>
        <SharedDocumentLibrary onUnauthorized={vi.fn()} />
      </QueryClientProvider>
    </AntApp>,
  );
}

function postedBodies(suffix: string) {
  return fetchMock.mock.calls
    .filter(
      (call) =>
        String(call[0]).endsWith(suffix) &&
        (call[1] as RequestInit | undefined)?.method === "POST",
    )
    .map((call) => (call[1] as RequestInit).body);
}

beforeEach(() => {
  sessionState.canRead = true;
  sessionState.canMaintain = false;
  sessionState.readableSchoolIds = ["school-a"];
  documents = [publishedDocument];
  get.mockReset();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/school-options")
      return {
        response: { ok: true },
        data: [{ id: "school-a", name: "学校甲" }],
      };
    if (path === "/api/organization/overview")
      return {
        response: { ok: true },
        data: {
          schools: [
            {
              id: "school-a",
              name: "学校甲",
              campuses: [{ id: "campus-a", name: "东校区" }],
            },
          ],
        },
      };
    throw new Error("unexpected " + path);
  });
  csrf.mockReset();
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "token" });
  saveBlob.mockReset();
  fetchMock.mockReset();
  fetchMock.mockImplementation(
    async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (method === "GET" && url.includes("/document-categories"))
        return jsonResponse(categories);
      if (
        method === "GET" &&
        url.includes("/versions") &&
        !url.includes("/download")
      )
        return jsonResponse(versions);
      if (method === "GET" && url.includes("/documents?"))
        return jsonResponse(documents);
      if (method === "GET" && url.includes("/download"))
        return new Response(new Blob(["pdf"], { type: "application/pdf" }), {
          status: 200,
          headers: { "Content-Type": "application/pdf" },
        });
      if (method === "POST" && url.includes("/document-categories"))
        return jsonResponse(categories[0], 201);
      if (method === "POST" && url.includes("/versions"))
        return jsonResponse(versions[0], 201);
      if (method === "POST" && url.includes("/publish"))
        return jsonResponse({ ...publishedDocument, status: "PUBLISHED" });
      if (method === "POST" && url.includes("/archive"))
        return jsonResponse({ ...publishedDocument, status: "ARCHIVED" });
      if (method === "POST" && url.includes("/documents?"))
        return jsonResponse(publishedDocument, 201);
      throw new Error("unexpected " + method + " " + url);
    },
  );
  vi.stubGlobal("fetch", fetchMock);
});

describe("共享文档库", () => {
  it("没有查看权限时给出四态说明，不请求文档数据", async () => {
    sessionState.canRead = false;
    renderPage();
    expect(await screen.findByText("没有查看共享文档的权限")).toBeTruthy();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("读者只看共享文档库，不出现维护入口，下载走鉴权接口", async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByRole("heading", { name: "共享文档库" });
    expect(await screen.findByText("员工手册")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "上传新版本" })).toBeNull();
    expect(screen.queryByRole("button", { name: /发\s*布/ })).toBeNull();
    expect(screen.queryByRole("button", { name: /归\s*档/ })).toBeNull();
    expect(screen.queryByRole("button", { name: "新建文档" })).toBeNull();
    const download = screen.getByRole("button", { name: /下\s*载/ });
    expect((download as HTMLButtonElement).disabled).toBe(false);
    await user.click(download);
    await waitFor(() => expect(saveBlob).toHaveBeenCalledTimes(1));
    expect(String(fetchMock.mock.calls.at(-1)?.[0])).toContain(
      "/api/organization/documents/document-1/versions/version-1/download",
    );
    expect(saveBlob.mock.calls[0][1]).toBe("员工手册.pdf");
  });

  it("按分类筛选只加载该分类文档，并区分停用分类", async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("员工手册");
    expect(screen.getByRole("button", { name: /培训资料/ })).toBeTruthy();
    expect(screen.getByText("（已停用）")).toBeTruthy();
    await user.click(screen.getByRole("button", { name: "制度汇编" }));
    await waitFor(() =>
      expect(
        fetchMock.mock.calls.some((call) =>
          String(call[0]).includes("categoryId=category-1"),
        ),
      ).toBe(true),
    );
  });

  it("维护者新建文档时携带一次性的 request_id", async () => {
    sessionState.canMaintain = true;
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("员工手册");
    await user.click(screen.getByRole("button", { name: "制度汇编" }));
    await user.click(screen.getByRole("button", { name: "新建文档" }));
    // antd 的 Modal 在测试环境里 title 的 id 与页面其它控件重复，可访问名不可靠，
    // 因此先按 role 取弹窗，再校验标题文本。
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("新建文档")).toBeTruthy();
    await user.type(within(dialog).getByLabelText("标题"), "新制度");
    await user.click(within(dialog).getByRole("button", { name: /保\s*存/ }));
    await waitFor(() =>
      expect(postedBodies("/documents?schoolId=school-a")).toHaveLength(1),
    );
    const body = JSON.parse(
      postedBodies("/documents?schoolId=school-a")[0] as string,
    ) as { requestId: string; title: string; categoryId: string };
    expect(body.title).toBe("新制度");
    expect(body.categoryId).toBe("category-1");
    expect(body.requestId).toMatch(
      /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/,
    );
  });

  it("发布前二次确认并说明后果，确认后提交幂等请求", async () => {
    sessionState.canMaintain = true;
    documents = [draftDocument];
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("待发布制度");
    await user.click(screen.getByRole("button", { name: /^发\s*布$/ }));
    expect(await screen.findByText(/发布后同校人员即可查看/)).toBeTruthy();
    await user.click(screen.getByRole("button", { name: "确认发布" }));
    await waitFor(() => expect(postedBodies("/publish")).toHaveLength(1));
    const body = JSON.parse(postedBodies("/publish")[0] as string) as {
      requestId: string;
    };
    expect(body.requestId).toBeTruthy();
  });

  it("上传新版本用 multipart 同时提交 request_id 与文件", async () => {
    sessionState.canMaintain = true;
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("员工手册");
    await user.click(screen.getByRole("button", { name: "上传新版本" }));
    // 同上：antd Modal 的 title id 在测试环境重复，先按 role 取弹窗再校验标题。
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/上传新版本/)).toBeTruthy();
    const input = within(dialog).getByLabelText("选择要上传的文档文件");
    const file = new File(["hello"], "制度.pdf", { type: "application/pdf" });
    fireEvent.change(input, { target: { files: [file] } });
    expect(within(dialog).getByText("制度.pdf")).toBeTruthy();
    await user.click(within(dialog).getByRole("button", { name: /^上\s*传$/ }));
    await waitFor(() => expect(postedBodies("/versions")).toHaveLength(1));
    const body = postedBodies("/versions")[0] as FormData;
    expect(body).toBeInstanceOf(FormData);
    expect(body.get("requestId")).toEqual(expect.any(String));
    expect((body.get("file") as File).name).toBe("制度.pdf");
  });
});

it("切回全部分类后，延迟返回的分类结果不会覆盖当前列表", async () => {
  let resolve!: (value: Response) => void;
  const delayed = new Promise<Response>((done) => {
    resolve = done;
  });
  fetchMock.mockImplementation(async (path: string) => {
    if (path.includes("/document-categories")) return jsonResponse(categories);
    if (path.includes("categoryId=")) return delayed;
    return jsonResponse([publishedDocument]);
  });
  renderPage();
  await screen.findByText("员工手册");
  fireEvent.click(screen.getByRole("button", { name: /制度汇编/ }));
  await waitFor(() =>
    expect(
      fetchMock.mock.calls.some(([url]) => String(url).includes("categoryId=")),
    ).toBe(true),
  );
  fireEvent.click(screen.getByText("全部分类"));
  await screen.findByText("员工手册");
  await act(async () => {
    resolve(jsonResponse([{ ...publishedDocument, title: "过期分类结果" }]));
    await delayed;
  });
  expect(screen.queryByText("过期分类结果")).toBeNull();
  expect(screen.getByText("员工手册")).toBeTruthy();
});

it("全局学校已有文档查看授权时，查阅不依赖组织维护选项", async () => {
  sessionState.readableSchoolIds = [];
  render(
    <AntApp>
      <QueryClientProvider client={new QueryClient()}>
        <SchoolContext.Provider value={["school-a", vi.fn()]}>
          <SharedDocumentLibrary onUnauthorized={vi.fn()} />
        </SchoolContext.Provider>
      </QueryClientProvider>
    </AntApp>,
  );
  await screen.findByText("员工手册");
  expect(get).not.toHaveBeenCalled();
  expect(
    fetchMock.mock.calls.some(([path]) =>
      String(path).includes("documents?schoolId=school-a"),
    ),
  ).toBe(true);
});
