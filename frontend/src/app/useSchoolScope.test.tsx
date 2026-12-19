import { afterEach, expect, it } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { App } from "antd";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, useLocation } from "react-router-dom";
import { SessionProvider, usePageActions } from "./session";
import { rememberSchool, savedSchool, useSchoolId } from "./school";
import { findNav } from "./navigation";
import { useSchoolScope } from "./useSchoolScope";

const session = {
  tenantId: "tenant",
  accountId: "staff",
  tenantName: "机构",
  displayName: "用户",
  login: "user",
  tenantAdmin: false,
  passwordChangeRequired: false,
};
const identity = "tenant/staff";
afterEach(() => rememberSchool(identity));
function Content() {
  const [school] = useSchoolId();
  const actions = usePageActions();
  const location = useLocation();
  return (
    <output data-testid="business">
      {school} {actions?.join(",")} {location.search}
    </output>
  );
}
function Shell() {
  const scope = useSchoolScope(findNav(useLocation().pathname));
  return (
    <>
      {scope.picker}
      {scope.render(<Content />, false)}
    </>
  );
}
function setup(url: string) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  client.setQueryData(["session-permissions", "staff", "tenant"], {
    readableSchoolIds: ["first", "second"],
    canReadOrganizations: true,
    grantedActions: [
      "ENROLLMENT_READ",
      "FUNDS_RECEIPT",
      "FUNDS_ALLOCATE",
      "CUSTOMER_READ",
    ],
  });
  client.setQueryData(["organization-overview", "staff", "tenant"], {
    schools: [
      { id: "first", name: "总部" },
      { id: "second", name: "分校" },
    ],
  });
  client.setQueryData(["my-permissions"], {
    actions: [
      { action: "ENROLLMENT_READ", schoolIds: ["first", "second"] },
      { action: "FUNDS_RECEIPT", schoolIds: ["first", "second"] },
      { action: "FUNDS_ALLOCATE", schoolIds: ["first"] },
      { action: "CUSTOMER_READ", schoolIds: ["second"] },
    ],
  });
  rememberSchool(identity, "first");
  render(
    <MemoryRouter initialEntries={[url]}>
      <QueryClientProvider client={client}>
        <SessionProvider session={session}>
          <App>
            <Shell />
          </App>
        </SessionProvider>
      </QueryClientProvider>
    </MemoryRouter>,
  );
}
it("跨校客户链接需确认后才挂载，保留目标参数并使用分校权限", async () => {
  setup("/customers?schoolId=second&customerId=customer");
  expect(screen.queryByTestId("business")).toBeNull();
  fireEvent.click(screen.getByRole("button", { name: "切换至分校" }));
  expect(savedSchool(identity)).toBe("first");
  fireEvent.click(await screen.findByRole("button", { name: "切换学校" }));
  const output = await screen.findByTestId("business");
  expect(output.textContent).toContain("customerId=customer");
  expect(output.textContent).toContain("CUSTOMER_READ");
  expect(output.textContent).not.toContain("FUNDS_ALLOCATE");
  expect(savedSchool(identity)).toBe("second");
});
it("分校缺少分配权限时，按班收费链接不能沿用总部授权", () => {
  setup("/enrollment/class-batches?schoolId=second&intent=collect");
  screen.getByText("无法访问链接中的学校");
  expect(screen.queryByTestId("business")).toBeNull();
  expect(savedSchool(identity)).toBe("first");
});
it("返回当前校的深链接时不重复确认", () => {
  setup("/enrollment/class-batches?schoolId=first&intent=collect");
  expect(screen.getByTestId("business").textContent).toContain(
    "intent=collect",
  );
});
