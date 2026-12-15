import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useInfiniteQuery, useQuery } from "@tanstack/react-query";
import { Button, Select, Space, Typography } from "antd";
import { api } from "../../shared/http";
import {
  Page,
  PageHeader,
  Panel,
  PageState,
  Toolbar,
} from "../../shared/ui/Page";
import type { components } from "../../shared/generated/api";
import { SettlementPreviewDrawer } from "./SettlementPreviewDrawer";
import { GroupTrainingPanel } from "./GroupTrainingPanel";

type EnrollmentView = components["schemas"]["EnrollmentView"];
type FinanceCapabilities = components["schemas"]["FinanceCapabilities"];

/** 报名列表单页条数。与 EnrollmentService.list 校验的 size 上限 100 保持一致，超过即 400。 */
const ENROLLMENT_PAGE_SIZE = 100;
/** 报名列表服务端允许的页号上限（EnrollmentService.list 校验 page ≤ 100000），用于防止无限翻页。 */
const ENROLLMENT_PAGE_LIMIT = 100000;

type EnrollmentPageParam = {
  page: number;
  fetchedBefore: number;
  knownTotal?: number;
};

type EnrollmentPage = {
  page: number;
  items: EnrollmentView[];
  received: number;
  fetched: number;
  total?: number;
};

/**
 * 结算工作台：按报名查模式 4/5 的结算试算与结算调整记录，并维护团体培训付款分摊。
 * 试算只读，不写账；退课时由后端留结算调整，锁月只拦写不拦看。
 */
export function SettlementPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [enrollmentId, setEnrollmentId] = useState<string>();
  const [previewOpen, setPreviewOpen] = useState(false);

  const capabilities = useQuery({
    queryKey: ["settlement-capabilities"],
    queryFn: async (): Promise<FinanceCapabilities> => {
      const { data, response } = await api.GET("/api/finance/capabilities");
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取学校列表");
      return data;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;

  // 报名列表按服务端上限 100 条一页读取：首屏只读第 0 页，其余由用户点“加载更多报名”再取，
  // 既避免一次请求超过上限被判 400，也不在打开结算页时把整校报名串行拉进内存。
  const enrollments = useInfiniteQuery({
    queryKey: ["settlement-enrollments", current],
    enabled: !!current,
    initialPageParam: { page: 0, fetchedBefore: 0 } as EnrollmentPageParam,
    queryFn: async ({ pageParam }): Promise<EnrollmentPage> => {
      if (pageParam.page > ENROLLMENT_PAGE_LIMIT) {
        throw new Error("报名列表分页超过接口上限，无法确认结果完整");
      }
      const { data, response } = await api.GET("/api/enrollment/enrollments", {
        params: {
          query: {
            schoolId: current!,
            page: pageParam.page,
            size: ENROLLMENT_PAGE_SIZE,
          },
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403) throw new Error("无该学校的报名读取权限");
      if (!response.ok || !data) throw new Error("无法读取报名列表");
      const items = data.items ?? [];
      const total = typeof data.total === "number" ? data.total : undefined;
      const knownTotal = total ?? pageParam.knownTotal;
      const fetched = pageParam.fetchedBefore + items.length;
      // 已知总数还没取满却拿到短页，说明结果不完整，不能当成全部报名。
      if (
        knownTotal !== undefined &&
        fetched < knownTotal &&
        items.length < ENROLLMENT_PAGE_SIZE
      ) {
        throw new Error("报名列表未取满已知总数，无法确认结果完整");
      }
      return {
        page: pageParam.page,
        items,
        received: items.length,
        fetched,
        total: knownTotal,
      };
    },
    getNextPageParam: (lastPage) => {
      const hasMore =
        lastPage.total !== undefined
          ? lastPage.fetched < lastPage.total
          : lastPage.received >= ENROLLMENT_PAGE_SIZE;
      if (!hasMore) return undefined;
      return {
        page: lastPage.page + 1,
        knownTotal: lastPage.total,
        fetchedBefore: lastPage.fetched,
      } as EnrollmentPageParam;
    },
    // 无限查询的自动重取会串行重放已加载页，只允许用户点“加载更多报名”继续翻页。
    refetchOnMount: false,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });

  const enrollmentItems = (enrollments.data?.pages ?? []).flatMap(
    (page) => page.items,
  );
  const enrollmentTotal = enrollments.data?.pages.at(-1)?.total;
  const enrollmentHasMore = enrollments.hasNextPage;

  const selected = enrollmentItems.find((item) => item.id === enrollmentId);

  if (capabilities.isPending) {
    return <PageState title="结算" loading stateTitle="正在读取学校权限" />;
  }
  if (capabilities.error) {
    return (
      <PageState
        title="结算"
        stateTitle="无法读取学校权限"
        stateHint={capabilities.error.message}
        action={<Button onClick={() => capabilities.refetch()}>重试</Button>}
      />
    );
  }
  if (schools.length === 0) {
    return (
      <PageState
        title="结算"
        stateTitle="当前账号没有可查看的学校"
        stateHint="请联系管理员授予结算或财务相关动作权限。"
      />
    );
  }

  return (
    <Page>
      <PageHeader
        title="结算试算"
        description="按模式 4/5 回算实际单价与实际费用，核对退款依据与尾差；退课时自动留结算调整记录。"
      />
      <Panel ariaLabel="结算对象">
        <Toolbar>
          <Space wrap size={12}>
            {!globalSchool && (
              <Select
                aria-label="学校"
                style={{ width: 240 }}
                value={current}
                options={schools.map((item) => ({
                  value: item.id,
                  label: item.name,
                }))}
                onChange={(value) => {
                  setSchoolId(value);
                  setEnrollmentId(undefined);
                }}
              />
            )}
            <Select
              aria-label="报名"
              style={{ width: 420 }}
              showSearch
              optionFilterProp="label"
              loading={enrollments.isFetching}
              value={enrollmentId}
              placeholder={
                enrollments.error
                  ? "无法读取报名"
                  : "选择报名（可按学员或编号搜索）"
              }
              notFoundContent={
                enrollments.isPending ? "正在读取报名" : "当前学校没有报名"
              }
              options={enrollmentItems.map((item) => ({
                value: item.id ?? "",
                label:
                  (item.studentName ?? "未命名学员") +
                  " · " +
                  (item.enrollmentNo ?? item.id?.slice(0, 8) ?? "—") +
                  " · " +
                  (item.productName ?? "未命名课程") +
                  " · 模式 " +
                  String(item.settlementMode ?? 0),
              }))}
              onChange={(value) => setEnrollmentId(value)}
              popupRender={(menu) => (
                <>
                  {menu}
                  {enrollmentHasMore || enrollmentTotal !== undefined ? (
                    <div style={{ padding: "4px 8px" }}>
                      <Typography.Text
                        type="secondary"
                        style={{ fontSize: 12 }}
                      >
                        已列出 {enrollmentItems.length} / 共{" "}
                        {enrollmentTotal ?? "更多"} 条
                      </Typography.Text>
                      {enrollmentHasMore ? (
                        <Button
                          type="link"
                          size="small"
                          loading={enrollments.isFetchingNextPage}
                          // 阻止按下按钮时抢走搜索框焦点，加载后仍保留用户输入。
                          onMouseDown={(event) => event.preventDefault()}
                          onClick={() => {
                            enrollments.fetchNextPage().catch(() => undefined);
                          }}
                        >
                          加载更多报名
                        </Button>
                      ) : null}
                    </div>
                  ) : null}
                </>
              )}
            />
            <Button
              type="primary"
              disabled={!enrollmentId}
              onClick={() => setPreviewOpen(true)}
            >
              结算试算
            </Button>
          </Space>
        </Toolbar>
      </Panel>
      <GroupTrainingPanel
        schoolId={current!}
        canMaintain
        onUnauthorized={onUnauthorized}
      />
      {previewOpen && enrollmentId ? (
        <SettlementPreviewDrawer
          enrollmentId={enrollmentId}
          initialMode={selected?.settlementMode === 5 ? "5" : "4"}
          onClose={() => setPreviewOpen(false)}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}
