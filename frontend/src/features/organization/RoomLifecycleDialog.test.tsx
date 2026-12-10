import { expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { RoomLifecycleDialog } from "./RoomLifecycleDialog";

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
  effectiveFrom: undefined,
  effectiveTo: undefined,
};
const roomB = {
  ...roomA,
  id: "room-b",
  name: "教室乙",
  campusId: "campus-b",
  campusName: "西校区",
  capacity: 25,
  version: 2,
};

/** 测试房间允许带明确的有效期，用来覆盖“当前期间非空”的预览校验。 */
type TestRoom = Omit<typeof roomA, "effectiveFrom" | "effectiveTo"> & {
  effectiveFrom?: string;
  effectiveTo?: string;
};

function previewItem(room: TestRoom, overrides: Record<string, unknown> = {}) {
  return {
    roomId: room.id,
    roomName: room.name,
    campusId: room.campusId,
    campusName: room.campusName,
    version: room.version,
    active: room.active,
    effectiveFrom: room.effectiveFrom,
    effectiveTo: room.effectiveTo,
    targetActive: true,
    targetEffectiveFrom: null,
    targetEffectiveTo: null,
    affectedLessonCount: 0,
    truncated: false,
    detailsVisible: true,
    lessons: [],
    impactToken: null,
    ...overrides,
  };
}

/** 按后端 RoomLifecycleItem 契约补齐逐项字段；失败项的版本和状态明确为空。 */
function resultItem(
  roomId: string,
  ok: boolean,
  overrides: Record<string, unknown> = {},
) {
  return {
    roomId,
    ok,
    code: ok ? null : "VERSION_CONFLICT",
    version: ok ? 2 : null,
    active: ok ? true : null,
    effectiveFrom: null,
    effectiveTo: null,
    ...overrides,
  };
}

function view(
  rooms: TestRoom[] = [roomA, roomB],
  onSaved = vi.fn(),
  onClose = vi.fn(),
) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  render(
    <QueryClientProvider client={client}>
      <RoomLifecycleDialog
        open
        rooms={rooms}
        writableSchoolIds={["school-a"]}
        onClose={onClose}
        onSaved={onSaved}
      />
    </QueryClientProvider>,
  );
  return { onSaved, onClose };
}

function previewButton() {
  return screen.getByRole("button", { name: /预\s*览\s*影\s*响/ });
}

function confirmButton() {
  return screen.getByRole("button", { name: /确\s*认\s*执\s*行/ });
}

function replayButton() {
  return screen.getByRole("button", {
    name: /重\s*试\s*相\s*同\s*请\s*求/,
  });
}

it("预览请求只包含传入选中的同校教室", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: { items: [previewItem(roomA, { impactToken: "impact-a" })] },
  });

  view([roomA]);
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(previewButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.roomIds).toEqual(["room-a"]);
  expect(post.mock.calls[0][1].body.schoolId).toBe("school-a");
});

it("只预览明确勾选的教室，确认沿用预览版本、令牌和同一请求号", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, { impactToken: "impact-a" }),
          previewItem(roomB, { impactToken: "impact-b" }),
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 2,
        succeeded: 2,
        failed: 0,
        scopeLabel: "所选 2 间教室",
        items: [
          resultItem("room-a", true),
          resultItem("room-b", true, { version: 3 }),
        ],
      },
    });

  const { onSaved } = view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(screen.getByRole("radio", { name: "长期" }));
  await user.click(previewButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));

  // 预览只带明确勾选的两间教室，启停和有效期分开表达，不带容量字段。
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/resources/ROOM/lifecycle/preview",
  );
  expect(post.mock.calls[0][1].body).toEqual({
    schoolId: "school-a",
    roomIds: ["room-a", "room-b"],
    active: true,
    effectiveMode: "PERMANENT",
  });
  await waitFor(() =>
    expect((confirmButton() as HTMLButtonElement).disabled).toBe(false),
  );

  await user.click(confirmButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  const batchBody = post.mock.calls[1][1].body;
  expect(post.mock.calls[1][0]).toBe(
    "/api/organization/resources/ROOM/lifecycle/batch",
  );
  expect(batchBody).toMatchObject({
    schoolId: "school-a",
    active: true,
    effectiveMode: "PERMANENT",
    rooms: [
      { roomId: "room-a", expectedVersion: 1, impactToken: "impact-a" },
      { roomId: "room-b", expectedVersion: 2, impactToken: "impact-b" },
    ],
  });
  expect(batchBody.requestId).toBeTruthy();
  expect(batchBody.effectiveFrom).toBeUndefined();
  expect(batchBody.effectiveTo).toBeUndefined();
  expect(await screen.findByText(/共 2 间，成功 2 间，失败 0 间/)).toBeTruthy();
  expect(onSaved).toHaveBeenCalledTimes(1);
});

it("目标改变会失效旧预览，重新预览使用新目标事实", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, { impactToken: "impact-a" }),
          previewItem(roomB, { impactToken: "impact-b" }),
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, {
            targetActive: false,
            impactToken: "impact-a2",
            affectedLessonCount: 2,
            lessons: [
              {
                lessonId: "lesson-a",
                lessonDate: "2026-03-01",
                startsAt: "09:00",
                endsAt: "10:30",
                status: "PUBLISHED",
                className: "一班",
                memberCount: 12,
              },
            ],
          }),
          previewItem(roomB, {
            targetActive: false,
            impactToken: "impact-b2",
          }),
        ],
      },
    });

  view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(previewButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  await waitFor(() =>
    expect((confirmButton() as HTMLButtonElement).disabled).toBe(false),
  );

  // 预览返回后改目标：旧版本和旧令牌不能继续确认。
  await user.click(screen.getByRole("radio", { name: "停用" }));
  expect((confirmButton() as HTMLButtonElement).disabled).toBe(true);

  await user.click(previewButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[1][1].body).toMatchObject({
    schoolId: "school-a",
    roomIds: ["room-a", "room-b"],
    active: false,
  });
  expect(await screen.findByText(/2026-03-01 09:00-10:30/)).toBeTruthy();
  expect(await screen.findByText(/PUBLISHED/)).toBeTruthy();
  await waitFor(() =>
    expect((confirmButton() as HTMLButtonElement).disabled).toBe(false),
  );
});

it("启停和有效期都保持时不能预览或提交", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });

  view();
  const user = userEvent.setup();
  await user.click(previewButton());
  expect(
    await screen.findByText("请至少选择一项启停或有效期目标。"),
  ).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
});

it("指定期间阻止空值、非法日期和开始晚于结束", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      items: [
        previewItem(roomA, {
          targetEffectiveFrom: "2026-03-10",
          targetEffectiveTo: "2026-03-20",
        }),
        previewItem(roomB, {
          targetEffectiveFrom: "2026-03-10",
          targetEffectiveTo: "2026-03-20",
        }),
      ],
    },
  });

  view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "指定期间" }));
  await user.click(previewButton());
  expect(
    await screen.findByText("指定期间需要填写开始和结束日期。"),
  ).toBeTruthy();
  expect(post).not.toHaveBeenCalled();

  const from = screen.getByLabelText("开始日期");
  const to = screen.getByLabelText("结束日期");
  fireEvent.change(from, { target: { value: "2026-03-10" } });
  fireEvent.change(to, { target: { value: "2026-03-01" } });
  await user.click(previewButton());
  expect(await screen.findByText("有效期开始不能晚于结束日期。")).toBeTruthy();
  expect(post).not.toHaveBeenCalled();

  fireEvent.change(to, { target: { value: "2026-03-20" } });
  await user.click(previewButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body).toMatchObject({
    effectiveMode: "PERIOD",
    effectiveFrom: "2026-03-10",
    effectiveTo: "2026-03-20",
  });
});

it("部分成功保留失败项，原样重试同一请求号和完整载荷", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, { impactToken: "impact-a" }),
          previewItem(roomB, { impactToken: "impact-b" }),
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
          resultItem("room-a", true),
          resultItem("room-b", false, { code: "VERSION_CONFLICT" }),
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 2,
        succeeded: 2,
        failed: 0,
        scopeLabel: "所选 2 间教室",
        items: [
          resultItem("room-a", true),
          resultItem("room-b", true, { version: 3 }),
        ],
      },
    });

  const { onSaved } = view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(screen.getByRole("radio", { name: "长期" }));
  await user.click(previewButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  await waitFor(() =>
    expect((confirmButton() as HTMLButtonElement).disabled).toBe(false),
  );
  await user.click(confirmButton());

  expect(await screen.findByText(/共 2 间，成功 1 间，失败 1 间/)).toBeTruthy();
  expect(screen.getByText("VERSION_CONFLICT")).toBeTruthy();
  expect(screen.getByText(/教室资料版本已变化/)).toBeTruthy();
  // 部分成功也刷新列表，但逐项结果和续办入口保留。
  expect(onSaved).toHaveBeenCalledTimes(1);
  const firstBody = post.mock.calls[1][1].body;
  expect(firstBody.requestId).toBeTruthy();

  await user.click(replayButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  // 重放使用初次提交的完整载荷和请求号，服务端据此只续办失败/未完成项。
  expect(post.mock.calls[2][1].body).toEqual(firstBody);
  expect(post.mock.calls[2][1].body.requestId).toBe(firstBody.requestId);
  expect(post.mock.calls[2][1].body.rooms).toHaveLength(2);
  await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(2));
  expect(await screen.findByText(/成功 2 间，失败 0 间/)).toBeTruthy();
});

it("重做预览只续办失败项并使用新请求号", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, { impactToken: "impact-a" }),
          previewItem(roomB, { impactToken: "impact-b" }),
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
          resultItem("room-a", true),
          resultItem("room-b", false, { code: "LIFECYCLE_IMPACT_CHANGED" }),
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [previewItem(roomB, { version: 3, impactToken: "impact-b2" })],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 1,
        succeeded: 1,
        failed: 0,
        scopeLabel: "所选 1 间教室",
        items: [resultItem("room-b", true, { version: 4 })],
      },
    });

  const { onSaved } = view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(screen.getByRole("radio", { name: "长期" }));
  await user.click(previewButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  await waitFor(() =>
    expect((confirmButton() as HTMLButtonElement).disabled).toBe(false),
  );
  await user.click(confirmButton());
  await screen.findByText(/共 2 间，成功 1 间，失败 1 间/);
  const firstRequestId = post.mock.calls[1][1].body.requestId;

  await user.click(screen.getByRole("button", { name: /重新预览失败项/ }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  expect(post.mock.calls[2][1].body.roomIds).toEqual(["room-b"]);
  await waitFor(() =>
    expect((confirmButton() as HTMLButtonElement).disabled).toBe(false),
  );

  await user.click(confirmButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(4));
  const continued = post.mock.calls[3][1].body;
  expect(continued.requestId).not.toBe(firstRequestId);
  expect(continued.rooms).toEqual([
    { roomId: "room-b", expectedVersion: 3, impactToken: "impact-b2" },
  ]);
  await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(2));
});

it("提交结果未知时保留原载荷，重试相同请求不换身份", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, { impactToken: "impact-a" }),
          previewItem(roomB, { impactToken: "impact-b" }),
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
          resultItem("room-a", true),
          resultItem("room-b", true, { version: 3 }),
        ],
      },
    });

  const { onSaved } = view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(screen.getByRole("radio", { name: "长期" }));
  await user.click(previewButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  await waitFor(() =>
    expect((confirmButton() as HTMLButtonElement).disabled).toBe(false),
  );
  await user.click(confirmButton());

  await screen.findByText(/提交结果尚未确认/);
  const firstBody = post.mock.calls[1][1].body;
  expect(firstBody.requestId).toBeTruthy();
  expect(
    (
      screen.getByRole("button", {
        name: /取\s*消/,
      }) as HTMLButtonElement
    ).disabled,
  ).toBe(true);
  expect(onSaved).not.toHaveBeenCalled();

  await user.click(replayButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  expect(post.mock.calls[2][1].body).toEqual(firstBody);
  await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
  expect(await screen.findByText(/成功 2 间，失败 0 间/)).toBeTruthy();
});

it("明细不可见时不显示数量、截断或空集，也不泄露令牌", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      items: [
        previewItem(roomA, {
          affectedLessonCount: null,
          truncated: true,
          detailsVisible: false,
          lessons: [],
          impactToken: "secret-impact-token",
        }),
        previewItem(roomB, {
          affectedLessonCount: null,
          detailsVisible: true,
          lessons: [],
        }),
      ],
    },
  });

  view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(previewButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));

  expect(screen.getAllByText("需按预览令牌确认").length).toBeGreaterThan(0);
  expect(
    screen.getAllByText("当前账号无教务读取明细权限，请按预览令牌确认本次变更")
      .length,
  ).toBeGreaterThan(0);
  expect(screen.queryByText(/secret-impact-token/)).toBeNull();
  expect(screen.queryByText(/0 节/)).toBeNull();
  expect(screen.queryByText(/仅列前/)).toBeNull();
  expect(screen.queryByText(/200 节/)).toBeNull();
  expect(screen.queryByText("无")).toBeNull();
});

it("预览返回的教室集合与勾选不一致时拒绝确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      // 只返回一间，不能把另选教室的确认继续下去。
      items: [previewItem(roomA, { impactToken: "impact-a" })],
    },
  });

  view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(previewButton());
  expect(
    await screen.findByText("预览结果与本次选择不一致，请重新预览。"),
  ).toBeTruthy();
  expect((confirmButton() as HTMLButtonElement).disabled).toBe(true);
});

it("预览目标事实与冻结输入不一致时拒绝确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      items: [
        previewItem(roomA, {
          targetActive: false,
          impactToken: "impact-a",
        }),
        previewItem(roomB, { impactToken: "impact-b" }),
      ],
    },
  });

  view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(previewButton());
  expect(
    await screen.findByText("预览结果与本次选择不一致，请重新预览。"),
  ).toBeTruthy();
  expect((confirmButton() as HTMLButtonElement).disabled).toBe(true);
});

it("保持有效期时当前期间非空但目标为 null，不能确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  const periodA = {
    ...roomA,
    effectiveFrom: "2026-03-01",
    effectiveTo: "2026-03-31",
  };
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      items: [
        // 当前有明确期间，目标却返回 null：不能当作“保持”。
        previewItem(periodA, {
          impactToken: "impact-a",
          targetEffectiveFrom: null,
          targetEffectiveTo: null,
        }),
      ],
    },
  });

  view([periodA]);
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(previewButton());
  expect(
    await screen.findByText("预览结果与本次选择不一致，请重新预览。"),
  ).toBeTruthy();
  expect((confirmButton() as HTMLButtonElement).disabled).toBe(true);
});

it("保持有效期时当前期间非空但目标字段缺失，不能确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  const periodB = {
    ...roomB,
    effectiveFrom: "2026-04-01",
    effectiveTo: "2026-04-30",
  };
  const missingTarget = previewItem(periodB, { impactToken: "impact-b" });
  delete (missingTarget as Record<string, unknown>).targetEffectiveFrom;
  delete (missingTarget as Record<string, unknown>).targetEffectiveTo;
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: { items: [missingTarget] },
  });

  view([periodB]);
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(previewButton());
  expect(
    await screen.findByText("预览结果与本次选择不一致，请重新预览。"),
  ).toBeTruthy();
  expect((confirmButton() as HTMLButtonElement).disabled).toBe(true);
});

it("保持启停时缺少当前 active 不能确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      items: [
        previewItem(roomA, {
          active: undefined,
          targetActive: true,
          impactToken: "impact-a",
        }),
        previewItem(roomB, {
          active: undefined,
          targetActive: true,
          impactToken: "impact-b",
        }),
      ],
    },
  });

  view();
  const user = userEvent.setup();
  // 只改有效期、启停保持；服务端没有当前 active 就无法证明目标仍是“保持”。
  await user.click(screen.getByRole("radio", { name: "长期" }));
  await user.click(previewButton());
  expect(
    await screen.findByText("预览结果与本次选择不一致，请重新预览。"),
  ).toBeTruthy();
  expect((confirmButton() as HTMLButtonElement).disabled).toBe(true);
});

it("预览版本为小数时不能确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      items: [previewItem(roomA, { version: 1.5, impactToken: "impact-a" })],
    },
  });

  view([roomA]);
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(previewButton());
  expect(
    await screen.findByText("预览结果与本次选择不一致，请重新预览。"),
  ).toBeTruthy();
  expect((confirmButton() as HTMLButtonElement).disabled).toBe(true);
});

it("预览版本为负数时不能确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      items: [previewItem(roomB, { version: -1, impactToken: "impact-b" })],
    },
  });

  view([roomB]);
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(previewButton());
  expect(
    await screen.findByText("预览结果与本次选择不一致，请重新预览。"),
  ).toBeTruthy();
  expect((confirmButton() as HTMLButtonElement).disabled).toBe(true);
});

it("批量结果缺少房间项时进入结果未知并原样重试", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, { impactToken: "impact-a" }),
          previewItem(roomB, { impactToken: "impact-b" }),
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        // HTTP 成功但漏掉 room-b，计数却声称两间都成功。
        scopeCount: 2,
        succeeded: 2,
        failed: 0,
        scopeLabel: "所选 2 间教室",
        items: [resultItem("room-a", true)],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 2,
        succeeded: 2,
        failed: 0,
        scopeLabel: "所选 2 间教室",
        items: [
          resultItem("room-a", true),
          resultItem("room-b", true, { version: 3 }),
        ],
      },
    });

  const { onSaved } = view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(screen.getByRole("radio", { name: "长期" }));
  await user.click(previewButton());
  await waitFor(() =>
    expect((confirmButton() as HTMLButtonElement).disabled).toBe(false),
  );
  await user.click(confirmButton());

  expect(await screen.findByText(/提交结果尚未确认/)).toBeTruthy();
  expect(screen.queryByText(/共 2 间，成功 2 间，失败 0 间/)).toBeNull();
  expect(onSaved).not.toHaveBeenCalled();
  // 结果未知时关闭和改目标都被锁定，只能原样重试。
  expect(
    (
      screen.getByRole("button", {
        name: /取\s*消/,
      }) as HTMLButtonElement
    ).disabled,
  ).toBe(true);
  expect(
    (screen.getByRole("radio", { name: "停用" }) as HTMLInputElement).disabled,
  ).toBe(true);
  const firstBody = post.mock.calls[1][1].body;
  expect(firstBody.requestId).toBeTruthy();

  await user.click(replayButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  expect(post.mock.calls[2][1].body).toEqual(firstBody);
  expect(post.mock.calls[2][1].body.requestId).toBe(firstBody.requestId);
  await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
  expect(await screen.findByText(/成功 2 间，失败 0 间/)).toBeTruthy();
});

it("批量结果重复房间项时进入结果未知并原样重试", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        items: [
          previewItem(roomA, { impactToken: "impact-a" }),
          previewItem(roomB, { impactToken: "impact-b" }),
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        // room-a 重复、room-b 缺失，逐项结果无法覆盖本次请求。
        scopeCount: 2,
        succeeded: 2,
        failed: 0,
        scopeLabel: "所选 2 间教室",
        items: [resultItem("room-a", true), resultItem("room-a", true)],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 2,
        succeeded: 2,
        failed: 0,
        scopeLabel: "所选 2 间教室",
        items: [
          resultItem("room-a", true),
          resultItem("room-b", true, { version: 3 }),
        ],
      },
    });

  const { onSaved } = view();
  const user = userEvent.setup();
  await user.click(screen.getByRole("radio", { name: "启用" }));
  await user.click(screen.getByRole("radio", { name: "长期" }));
  await user.click(previewButton());
  await waitFor(() =>
    expect((confirmButton() as HTMLButtonElement).disabled).toBe(false),
  );
  await user.click(confirmButton());

  expect(await screen.findByText(/提交结果尚未确认/)).toBeTruthy();
  expect(screen.queryByText(/共 2 间，成功 2 间，失败 0 间/)).toBeNull();
  expect(onSaved).not.toHaveBeenCalled();
  expect(
    (
      screen.getByRole("button", {
        name: /取\s*消/,
      }) as HTMLButtonElement
    ).disabled,
  ).toBe(true);
  const firstBody = post.mock.calls[1][1].body;
  expect(firstBody.requestId).toBeTruthy();

  await user.click(replayButton());
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  expect(post.mock.calls[2][1].body).toEqual(firstBody);
  expect(post.mock.calls[2][1].body.requestId).toBe(firstBody.requestId);
  await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
  expect(await screen.findByText(/成功 2 间，失败 0 间/)).toBeTruthy();
});
