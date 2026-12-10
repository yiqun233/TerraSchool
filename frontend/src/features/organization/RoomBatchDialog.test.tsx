import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { RoomBatchDialog } from "./RoomBatchDialog";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

const roomA = {
  id: "room-a",
  schoolId: "school-a",
  schoolName: "学校甲",
  kind: "ROOM" as const,
  name: "教室甲",
  campusId: "campus-a",
  campusName: "东校区",
  capacity: 20,
  active: true,
  version: 1,
};
const roomB = {
  ...roomA,
  id: "room-b",
  name: "教室乙",
  capacity: 25,
  version: 2,
};

function previewItem(room: typeof roomA, version: number, impactToken: string) {
  return {
    roomId: room.id,
    roomName: room.name,
    campusId: room.campusId,
    campusName: room.campusName,
    version,
    currentCapacity: room.capacity,
    targetCapacity: 5,
    affectedLessonCount: 0,
    truncated: false,
    detailsVisible: false,
    lessons: [],
    impactToken,
  };
}

function view(onSaved = vi.fn()) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  render(
    <QueryClientProvider client={client}>
      <RoomBatchDialog
        open
        rooms={[roomA, roomB]}
        onClose={vi.fn()}
        onSaved={onSaved}
      />
    </QueryClientProvider>,
  );
  return onSaved;
}

async function preview() {
  const user = userEvent.setup();
  await user.click(screen.getByRole("checkbox", { name: "修改容量" }));
  const capacity = screen.getByPlaceholderText("正整数");
  await user.clear(capacity);
  await user.type(capacity, "5");
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await screen.findByText("教室甲");
  return user;
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

it("批量部分失败保留逐项结果，原请求重试沿用同一请求身份", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({
    response: { ok: true },
    data: [{ id: "campus-a", name: "东校区" }],
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, 1, "impact-a"),
          previewItem(roomB, 2, "impact-b"),
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 2,
        succeeded: 1,
        failed: 1,
        scopeLabel: "所选 2 间教室",
        items: [
          { roomId: "room-a", ok: true, version: 2, capacity: 5 },
          {
            roomId: "room-b",
            ok: false,
            code: "VERSION_CONFLICT",
            version: null,
            capacity: null,
          },
        ],
      },
    });

  const onSaved = view();
  const user = await preview();
  await user.click(screen.getByRole("button", { name: /确\s*认\s*执\s*行/ }));

  expect(await screen.findByText(/共 2 间，成功 1 间，失败 1 间/)).toBeTruthy();
  expect(screen.getByText("VERSION_CONFLICT")).toBeTruthy();
  // 部分成功也要刷新列表，但弹窗必须保留逐项结果和续办入口。
  expect(onSaved).toHaveBeenCalledTimes(1);
  expect(
    screen.getByRole("button", { name: "用最新版本续办失败项" }),
  ).toBeTruthy();
  const firstBatchBody = post.mock.calls[1][1].body;
  expect(firstBatchBody.rooms).toEqual([
    { roomId: "room-a", expectedVersion: 1, impactToken: "impact-a" },
    { roomId: "room-b", expectedVersion: 2, impactToken: "impact-b" },
  ]);

  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      scopeCount: 2,
      succeeded: 2,
      failed: 0,
      scopeLabel: "所选 2 间教室",
      items: [
        { roomId: "room-a", ok: true, version: 2, capacity: 5 },
        { roomId: "room-b", ok: true, version: 3, capacity: 5 },
      ],
    },
  });
  await user.click(screen.getByRole("button", { name: "重试相同请求" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  // 重放使用初次提交的完整载荷，而不是当前表单。
  expect(post.mock.calls[2][1].body).toEqual(firstBatchBody);
  expect(onSaved).toHaveBeenCalledTimes(2);
});

it("首次提交结果未知时提示可继续重试，并按原完整载荷重放", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({
    response: { ok: true },
    data: [{ id: "campus-a", name: "东校区" }],
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, 1, "impact-a"),
          previewItem(roomB, 2, "impact-b"),
        ],
      },
    })
    .mockRejectedValueOnce(new Error("response lost"))
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 2,
        succeeded: 2,
        failed: 0,
        scopeLabel: "所选 2 间教室",
        items: [
          { roomId: "room-a", ok: true, version: 2, capacity: 5 },
          { roomId: "room-b", ok: true, version: 3, capacity: 5 },
        ],
      },
    });

  const onSaved = view();
  const user = await preview();
  await user.click(screen.getByRole("button", { name: /确\s*认\s*执\s*行/ }));

  await screen.findByText(/提交结果尚未确认/);
  const firstBody = post.mock.calls[1][1].body;
  // 初次提交冻结完整载荷：请求号、学校、目标字段、成员版本和影响令牌。
  expect(firstBody).toMatchObject({
    schoolId: "school-a",
    capacity: 5,
    rooms: [
      { roomId: "room-a", expectedVersion: 1, impactToken: "impact-a" },
      { roomId: "room-b", expectedVersion: 2, impactToken: "impact-b" },
    ],
  });
  expect(firstBody.requestId).toBeTruthy();
  // 结果未知时不允许关窗或改目标，只能继续重试。
  expect(
    (
      screen.getByRole("button", {
        name: /取\s*消/,
      }) as HTMLButtonElement
    ).disabled,
  ).toBe(true);
  expect(
    (screen.getByPlaceholderText("正整数") as HTMLInputElement).disabled,
  ).toBe(true);
  expect(onSaved).not.toHaveBeenCalled();

  await user.click(screen.getByRole("button", { name: "重试相同请求" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  expect(post.mock.calls[2][1].body).toEqual(firstBody);
  expect(onSaved).toHaveBeenCalledTimes(1);
  expect(await screen.findByText(/成功 2 间，失败 0 间/)).toBeTruthy();
});

it("预览期间冻结目标控件，返回后改动目标会使旧预览失效", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({
    response: { ok: true },
    data: [{ id: "campus-a", name: "东校区" }],
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  const pending = deferred<{
    response: { ok: boolean; status: number };
    data: { items: ReturnType<typeof previewItem>[] };
  }>();
  post.mockImplementationOnce(() => pending.promise);

  view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("checkbox", { name: "修改容量" }));
  const capacity = screen.getByPlaceholderText("正整数") as HTMLInputElement;
  await user.clear(capacity);
  await user.type(capacity, "5");
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));

  // 预览未返回前不改目标，避免响应写进已经变化的表单。
  expect(
    (screen.getByPlaceholderText("正整数") as HTMLInputElement).disabled,
  ).toBe(true);
  expect(
    (screen.getByRole("checkbox", { name: "修改校区" }) as HTMLInputElement)
      .disabled,
  ).toBe(true);

  pending.resolve({
    response: { ok: true, status: 200 },
    data: {
      items: [
        previewItem(roomA, 1, "impact-a"),
        previewItem(roomB, 2, "impact-b"),
      ],
    },
  });
  await screen.findByText("教室甲");
  const editableCapacity = screen.getByPlaceholderText(
    "正整数",
  ) as HTMLInputElement;
  await waitFor(() => expect(editableCapacity.disabled).toBe(false));

  // 预览返回后再改目标会清空预览，确认按钮不能拿旧计划提交新值。
  await user.clear(editableCapacity);
  await user.type(editableCapacity, "6");
  expect(
    (
      screen.getByRole("button", {
        name: /确\s*认\s*执\s*行/,
      }) as HTMLButtonElement
    ).disabled,
  ).toBe(true);
});

it("无教务读取权限时显示需教务复核，不把未知数量显示为 0", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({
    response: { ok: true },
    data: [{ id: "campus-a", name: "东校区" }],
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      items: [
        {
          ...previewItem(roomA, 1, "impact-restricted"),
          affectedLessonCount: null,
          truncated: false,
          detailsVisible: false,
        },
        previewItem(roomB, 2, "impact-b"),
      ],
    },
  });

  view();
  await preview();
  expect(screen.getAllByText("需教务复核").length).toBeGreaterThan(0);
  expect(
    screen.getAllByText(/无教务读取权限，不返回数量与明细/).length,
  ).toBeGreaterThan(0);
  expect(screen.queryByText(/0 节/)).toBeNull();
});

it("部分失败后可用新请求身份按最新版本只续办失败项", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({
    response: { ok: true },
    data: [{ id: "campus-a", name: "东校区" }],
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, 1, "impact-a"),
          previewItem(roomB, 2, "impact-b"),
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 2,
        succeeded: 1,
        failed: 1,
        scopeLabel: "所选 2 间教室",
        items: [
          { roomId: "room-a", ok: true, version: 2, capacity: 5 },
          {
            roomId: "room-b",
            ok: false,
            code: "VERSION_CONFLICT",
            version: null,
            capacity: null,
          },
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: { items: [previewItem(roomB, 3, "impact-b2")] },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 1,
        succeeded: 1,
        failed: 0,
        scopeLabel: "所选 1 间教室",
        items: [{ roomId: "room-b", ok: true, version: 4, capacity: 5 }],
      },
    });

  view();
  const user = await preview();
  await user.click(screen.getByRole("button", { name: /确\s*认\s*执\s*行/ }));
  await screen.findByText(/共 2 间，成功 1 间，失败 1 间/);
  const firstRequestId = post.mock.calls[1][1].body.requestId;

  await user.click(
    screen.getByRole("button", { name: "用最新版本续办失败项" }),
  );
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  const latestPreview = post.mock.calls[2][1].body;
  expect(latestPreview.roomIds).toEqual(["room-b"]);
  expect(await screen.findByText("教室乙")).toBeTruthy();

  await user.click(screen.getByRole("button", { name: /确\s*认\s*执\s*行/ }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(4));
  const continued = post.mock.calls[3][1].body;
  expect(continued.requestId).not.toBe(firstRequestId);
  expect(continued.rooms).toEqual([
    { roomId: "room-b", expectedVersion: 3, impactToken: "impact-b2" },
  ]);
});
