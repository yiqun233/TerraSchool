import { expect, it, vi } from "vitest";
import { fireEvent, render, screen } from "@testing-library/react";
import { Form } from "antd";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { TrialCustomerField } from "./TrialCustomerField";
const get = vi.hoisted(() => vi.fn());
vi.mock("../../shared/http", () => ({ api: { GET: get } }));
it("按学校继续加载试听客户，末页停止请求", async () => {
  get
    .mockResolvedValueOnce({
      response: { ok: true },
      data: { items: [{ id: "one", name: "首位" }], hasMore: true },
    })
    .mockResolvedValueOnce({
      response: { ok: true },
      data: { items: [{ id: "two", name: "次页客户" }], hasMore: false },
    });
  render(
    <QueryClientProvider client={new QueryClient()}>
      <Form>
        <TrialCustomerField
          schoolId="hq"
          busy={false}
          onUnauthorized={vi.fn()}
        />
      </Form>
    </QueryClientProvider>,
  );
  fireEvent.click(await screen.findByText(/加载更多客户/));
  fireEvent.mouseDown(screen.getByRole("combobox"));
  expect(await screen.findByText("次页客户")).toBeTruthy();
  expect(get.mock.calls[1][1].params.query).toEqual({
    schoolId: "hq",
    page: 1,
    size: 100,
  });
  expect(screen.queryByText(/加载更多客户/)).toBeNull();
});
