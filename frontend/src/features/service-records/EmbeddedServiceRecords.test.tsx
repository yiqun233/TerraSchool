import { afterEach, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { EmbeddedServiceRecords } from "./EmbeddedServiceRecords";
const actions = vi.hoisted(() => [] as string[]);
vi.mock("../../app/session", () => ({
  usePageActions: () => actions,
  useSession: () => ({ permissions: { grantedActions: actions } }),
}));
afterEach(() => {
  actions.length = 0;
  vi.unstubAllGlobals();
});
function setup() {
  const get = vi.fn(async () =>
    Response.json({ items: [], page: 0, size: 20, total: 0 }),
  );
  vi.stubGlobal("fetch", get);
  const client = new QueryClient({
    defaultOptions: { queries: { staleTime: Infinity, retry: false } },
  });
  return {
    get,
    show: (target: { studentId: string } | { classId: string }) => (
      <QueryClientProvider client={client}>
        <EmbeddedServiceRecords
          {...target}
          schoolId="school"
          onUnauthorized={vi.fn()}
        />
      </QueryClientProvider>
    ),
  };
}
it("无服务记录权限时不请求访谈、续费或考试", () => {
  const { get, show } = setup();
  const page = render(show({ studentId: "s" }));
  page.rerender(show({ classId: "c" }));
  expect(get).not.toHaveBeenCalled();
});
it("切换学员后重新按本人查询续费意愿，不能沿用上一位缓存", async () => {
  actions.push("RENEWAL_INTENT_READ");
  const { get, show } = setup();
  const page = render(show({ studentId: "one" }));
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      expect.stringContaining("studentId=one"),
      expect.anything(),
    ),
  );
  page.rerender(show({ studentId: "two" }));
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      expect.stringContaining("studentId=two"),
      expect.anything(),
    ),
  );
  expect(get).toHaveBeenCalledTimes(2);
});
it("班级访谈固定班级并且不请求未授权的考试", async () => {
  actions.push("SERVICE_INTERVIEW_READ");
  const { get, show } = setup();
  const page = render(show({ classId: "first" }));
  await screen.findByText("本班访谈");
  expect(get).toHaveBeenCalledWith(
    expect.stringContaining("classId=first"),
    expect.anything(),
  );
  page.rerender(show({ classId: "second" }));
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      expect.stringContaining("classId=second"),
      expect.anything(),
    ),
  );
  expect(get).toHaveBeenCalledTimes(2);
});
