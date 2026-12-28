import { Button, Form, Select } from "antd";
import { useInfiniteQuery } from "@tanstack/react-query";
import { api } from "../../shared/http";

export function TrialCustomerField({
  schoolId,
  busy,
  onUnauthorized,
}: {
  schoolId: string;
  busy: boolean;
  onUnauthorized: () => void;
}) {
  const query = useInfiniteQuery({
    queryKey: ["trial-customer-pages", schoolId],
    initialPageParam: 0,
    gcTime: 0,
    retry: false,
    queryFn: async ({ pageParam, signal }) => {
      const { response, data } = await api.GET("/api/admissions/customers", {
        params: { query: { schoolId, page: pageParam, size: 100 } },
        signal,
      });
      if (response.status === 401) onUnauthorized();
      if (!response.ok || !data) throw new Error("客户列表加载失败");
      return data;
    },
    getNextPageParam: (last, _, index) =>
      last.hasMore ? index + 1 : undefined,
  });
  const options = new Map<string, string>();
  if (!query.isError)
    for (const page of query.data?.pages ?? [])
      for (const customer of page.items ?? []) {
        if (customer.id)
          options.set(
            customer.id,
            (customer.name ?? "") + " " + (customer.maskedPhone ?? ""),
          );
      }
  return (
    <Form.Item
      label="客户"
      name="customerId"
      rules={[
        { required: true, message: "请选择客户" },
        {
          validator: async (_, value) => {
            if (value && !options.has(value))
              throw new Error("请重新读取客户列表并选择客户");
          },
        },
      ]}
      extra={
        query.isError ? (
          <Button
            type="link"
            disabled={busy}
            onClick={() => void query.refetch()}
          >
            客户读取失败，点击重试
          </Button>
        ) : query.hasNextPage ? (
          <Button
            type="link"
            loading={query.isFetching}
            disabled={busy}
            onClick={() => void query.fetchNextPage()}
          >
            加载更多客户（已加载 {options.size} 人）
          </Button>
        ) : null
      }
    >
      <Select
        showSearch
        optionFilterProp="label"
        placeholder="选择本校客户"
        loading={query.isPending}
        disabled={busy || query.isError}
        options={Array.from(options, ([value, label]) => ({ value, label }))}
      />
    </Form.Item>
  );
}
