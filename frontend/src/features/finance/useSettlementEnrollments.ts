import { useInfiniteQuery } from "@tanstack/react-query";
import { api } from "../../shared/http";
import type { components } from "../../shared/generated/api";
type EnrollmentView = components["schemas"]["EnrollmentView"];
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

export function useSettlementEnrollments(
  current: string | undefined,
  onUnauthorized: () => void,
) {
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

  return { enrollments, enrollmentItems, enrollmentTotal, enrollmentHasMore };
}
