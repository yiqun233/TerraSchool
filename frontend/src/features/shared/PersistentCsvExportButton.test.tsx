import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import { PersistentCsvExportButton } from "./PersistentCsvExportButton";

const EXPORT_COLUMNS = {
  STUDENT: [
    { key: "studentNo", label: "学员号", kind: "TEXT", sensitiveField: null },
    { key: "name", label: "姓名", kind: "TEXT", sensitiveField: null },
    {
      key: "phone",
      label: "电话",
      kind: "TEXT",
      sensitiveField: "STUDENT_PHONE",
    },
  ],
  ENROLLMENT: [
    {
      key: "enrollmentNo",
      label: "报名号",
      kind: "TEXT",
      sensitiveField: null,
    },
    { key: "price", label: "价格", kind: "NUMBER", sensitiveField: null },
  ],
  RECEIPTS: [
    {
      key: "studentName",
      label: "学员姓名",
      kind: "TEXT",
      sensitiveField: null,
    },
    { key: "amount", label: "金额", kind: "NUMBER", sensitiveField: null },
  ],
  LESSONS: [
    { key: "className", label: "班级", kind: "TEXT", sensitiveField: null },
    { key: "date", label: "日期", kind: "DATE", sensitiveField: null },
  ],
} as const;

function settingsResponse(type: keyof typeof EXPORT_COLUMNS) {
  const columns = EXPORT_COLUMNS[type].map((column) => ({ ...column }));
  const preference = {
    columns: columns.map((column, order) => ({
      key: column.key,
      visible: true,
      order,
      width: 150,
    })),
    sort: { field: "studentNo", direction: "ASC" },
    filters: {},
  };
  return Response.json({
    exportType: type,
    columns,
    availableColumns: columns.map((column) => column.key),
    defaultFrom:
      type === "RECEIPTS"
        ? "2026-11-01"
        : type === "LESSONS"
          ? "2026-12-09"
          : null,
    defaultTo:
      type === "RECEIPTS"
        ? "2026-12-01"
        : type === "LESSONS"
          ? "2027-02-07"
          : null,
    preferences: {
      viewKey: `export.${type}`,
      defaults: preference,
      effective: preference,
      personal: null,
      personalOverride: false,
      personalVersion: 0,
      selectedRoleId: null,
      assignedRoles: [],
      manageableRoles: [],
      canManageRoleDefaults: false,
    },
  });
}

function stubExportApi(
  type: keyof typeof EXPORT_COLUMNS,
  handler: typeof fetch,
) {
  const fetchMock = vi
    .fn<typeof fetch>()
    .mockImplementation(async (input, init) => {
      if (String(input).startsWith("/api/exports/columns?"))
        return settingsResponse(type);
      if (input === "/api/exports/preview") {
        const body = JSON.parse(String(init?.body)) as { columns: string[] };
        return Response.json({
          rowCount: 1,
          columnCount: body.columns.length,
          maxRows: 5000,
          overLimit: false,
        });
      }
      return handler(input, init);
    });
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

async function openAndPreview(
  user: ReturnType<typeof userEvent.setup>,
  label: string,
) {
  await user.click(screen.getByRole("button", { name: `导出${label}` }));
  await screen.findByText("暂无导出任务");
  await user.click(
    await screen.findByRole("button", { name: "预览范围和列数" }),
  );
  await screen.findByText(/条件匹配 1 行/);
}

vi.mock("../../shared/http", () => ({
  csrf: vi.fn(async () => ({ headerName: "X-Test-CSRF", token: "test-token" })),
}));

afterEach(() => vi.unstubAllGlobals());

it("creates a persistent export with a stable request id and displays its status", async () => {
  const fetchMock = vi.fn<typeof fetch>().mockImplementation(async (input) => {
    if (String(input).startsWith("/api/exports?")) return Response.json([]);
    return Response.json(
      {
        id: "export-1",
        schoolId: "school-1",
        exportType: "ENROLLMENT",
        format: "CSV",
        status: "PENDING",
        attemptCount: 0,
      },
      { status: 202 },
    );
  });
  stubExportApi("ENROLLMENT", fetchMock);
  const user = userEvent.setup();

  render(
    <PersistentCsvExportButton exportType="ENROLLMENT" schoolId="school-1" />,
  );
  await openAndPreview(user, "报名");
  await user.click(screen.getByRole("button", { name: "生成 CSV" }));

  expect(await screen.findByText("CSV · 排队中")).toBeTruthy();
  const createCall = fetchMock.mock.calls.find(
    (call) => call[0] === "/api/exports",
  );
  expect(createCall).toBeTruthy();
  const options = createCall?.[1] as RequestInit;
  expect(options.headers).toMatchObject({ "X-Test-CSRF": "test-token" });
  const requestBody = JSON.parse(String(options.body)) as {
    exportType: string;
    schoolId: string;
    requestId: string;
    format: string;
  };
  expect(requestBody).toMatchObject({
    exportType: "ENROLLMENT",
    schoolId: "school-1",
    format: "CSV",
  });
  expect(requestBody.requestId).toMatch(/^[0-9a-f-]{36}$/i);
});

it("restores the most recent completed task after the workspace is reopened", async () => {
  stubExportApi(
    "LESSONS",
    vi.fn<typeof fetch>().mockResolvedValue(
      Response.json([
        {
          id: "export-history-1",
          schoolId: "school-1",
          exportType: "LESSONS",
          format: "CSV",
          status: "COMPLETED",
          attemptCount: 1,
          rowCount: 12,
        },
      ]),
    ),
  );

  render(
    <PersistentCsvExportButton exportType="LESSONS" schoolId="school-1" />,
  );
  await userEvent.click(screen.getByRole("button", { name: "导出课次" }));

  expect(await screen.findByText("CSV · 已完成 · 12 行")).toBeTruthy();
  expect(screen.getByRole("button", { name: "下载 CSV" })).toBeTruthy();
});

it("creates an XLSX task with an XLSX-specific request fingerprint", async () => {
  const fetchMock = vi
    .fn<typeof fetch>()
    .mockImplementation(async (input, init) => {
      if (String(input).startsWith("/api/exports?")) return Response.json([]);
      const body = JSON.parse(String(init?.body)) as { format: string };
      return Response.json(
        {
          id: "export-xlsx",
          schoolId: "school-1",
          exportType: "RECEIPTS",
          format: body.format,
          status: "PENDING",
          attemptCount: 0,
        },
        { status: 202 },
      );
    });
  const apiFetch = stubExportApi("RECEIPTS", fetchMock);
  const user = userEvent.setup();

  render(
    <PersistentCsvExportButton exportType="RECEIPTS" schoolId="school-1" />,
  );
  await openAndPreview(user, "收款");
  const previewCall = apiFetch.mock.calls.find(
    (call) => call[0] === "/api/exports/preview",
  );
  expect(
    JSON.parse(String((previewCall?.[1] as RequestInit).body)),
  ).toMatchObject({ from: "2026-11-01", to: "2026-12-01" });
  await user.click(screen.getByRole("button", { name: "生成 XLSX" }));

  expect(await screen.findByText("XLSX · 排队中")).toBeTruthy();
  const options = fetchMock.mock.calls.find(
    (call) => call[0] === "/api/exports",
  )?.[1] as RequestInit;
  expect(JSON.parse(String(options.body))).toMatchObject({
    format: "XLSX",
    from: "2026-11-01",
    to: "2026-12-01",
  });
});

it("creates a PDF task with a PDF-specific request fingerprint", async () => {
  const fetchMock = vi
    .fn<typeof fetch>()
    .mockImplementation(async (input, init) => {
      if (String(input).startsWith("/api/exports?")) return Response.json([]);
      const body = JSON.parse(String(init?.body)) as { format: string };
      return Response.json(
        {
          id: "export-pdf",
          schoolId: "school-1",
          exportType: "LESSONS",
          format: body.format,
          status: "PENDING",
          attemptCount: 0,
        },
        { status: 202 },
      );
    });
  stubExportApi("LESSONS", fetchMock);
  const user = userEvent.setup();

  render(
    <PersistentCsvExportButton exportType="LESSONS" schoolId="school-1" />,
  );
  await openAndPreview(user, "课次");
  await user.click(screen.getByRole("button", { name: "生成 PDF" }));

  expect(await screen.findByText("PDF · 排队中")).toBeTruthy();
  const options = fetchMock.mock.calls.find(
    (call) => call[0] === "/api/exports",
  )?.[1] as RequestInit;
  expect(JSON.parse(String(options.body))).toMatchObject({ format: "PDF" });
});

it("reuses the request id after switching schools and assigns a new one after success", async () => {
  const requestIds: string[] = [];
  const fetchMock = vi
    .fn<typeof fetch>()
    .mockImplementation(async (input, init) => {
      if (String(input).startsWith("/api/exports?")) return Response.json([]);
      const { requestId } = JSON.parse(String(init?.body)) as {
        requestId: string;
      };
      requestIds.push(requestId);
      if (requestIds.length === 1) return new Response(null, { status: 503 });
      return Response.json({
        id: requestId,
        schoolId: "school-1",
        exportType: "ENROLLMENT",
        format: "CSV",
        status: "COMPLETED",
      });
    });
  stubExportApi("ENROLLMENT", fetchMock);
  const user = userEvent.setup();
  const { rerender } = render(
    <PersistentCsvExportButton exportType="ENROLLMENT" schoolId="school-1" />,
  );
  await openAndPreview(user, "报名");
  await user.click(screen.getByRole("button", { name: "生成 CSV" }));
  await screen.findByText("导出任务创建失败，请检查权限后重试");
  rerender(
    <PersistentCsvExportButton exportType="ENROLLMENT" schoolId="school-2" />,
  );
  rerender(
    <PersistentCsvExportButton exportType="ENROLLMENT" schoolId="school-1" />,
  );
  await openAndPreview(user, "报名");
  const generate = screen.getByRole("button", { name: "生成 CSV" });
  await user.click(generate);
  await screen.findByText("CSV · 已完成");
  await user.click(generate);
  await waitFor(() => expect(requestIds).toHaveLength(3));
  expect(requestIds[1]).toBe(requestIds[0]);
  expect(requestIds[2]).not.toBe(requestIds[1]);
});

it("previews checked students without mixing in the current filters", async () => {
  const handler = vi
    .fn<typeof fetch>()
    .mockImplementation(async (input, init) => {
      if (String(input).startsWith("/api/exports?")) return Response.json([]);
      if (input === "/api/exports") {
        const body = JSON.parse(String(init?.body)) as {
          exportType: string;
          format: string;
        };
        return Response.json({
          id: "selected-students",
          schoolId: "school-1",
          exportType: body.exportType,
          format: body.format,
          status: "PENDING",
          attemptCount: 0,
        });
      }
      return Response.json({});
    });
  const fetchMock = stubExportApi("STUDENT", handler);
  const user = userEvent.setup();

  render(
    <PersistentCsvExportButton
      exportType="STUDENT"
      schoolId="school-1"
      search="张三"
      status="ACTIVE"
      selectedStudentIds={["student-1", "student-2"]}
    />,
  );
  await user.click(screen.getByRole("button", { name: "导出学员" }));
  await screen.findByText("暂无导出任务");
  await user.click(screen.getByRole("radio", { name: "已勾选 2 名" }));
  await user.click(
    await screen.findByRole("button", { name: "预览范围和列数" }),
  );
  await screen.findByText(/选择 3 列/);

  const previewCall = fetchMock.mock.calls.find(
    (call) => call[0] === "/api/exports/preview",
  );
  const previewBody = JSON.parse(
    String((previewCall?.[1] as RequestInit).body),
  ) as { search: string; status: string; studentIds: string[] };
  expect(previewBody).toMatchObject({
    search: "",
    status: "",
    studentIds: ["student-1", "student-2"],
  });

  await user.click(screen.getByRole("button", { name: "生成 CSV" }));
  await screen.findByText("CSV · 排队中");
  const createCall = handler.mock.calls.find(
    (call) => call[0] === "/api/exports",
  );
  expect(createCall).toBeTruthy();
  expect(
    JSON.parse(String((createCall?.[1] as RequestInit).body)),
  ).toMatchObject({
    studentIds: ["student-1", "student-2"],
    search: "",
    status: "",
  });
});

it("查看不自动授予导出权限，当前学校拒绝时给出明确提示", async () => {
  vi.stubGlobal(
    "fetch",
    vi.fn(async () => new Response(null, { status: 403 })),
  );
  render(
    <PersistentCsvExportButton exportType="ENROLLMENT" schoolId="school-1" />,
  );
  await userEvent.click(screen.getByRole("button", { name: "导出报名" }));
  await screen.findByText("当前学校未授权此类导出，请核对岗位和学校范围。");
  expect(screen.queryByText("正在读取导出模板…")).toBeNull();
});
