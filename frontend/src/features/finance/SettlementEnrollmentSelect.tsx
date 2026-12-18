import { Button, Select, Typography } from "antd";
import type { useSettlementEnrollments } from "./useSettlementEnrollments";
export function SettlementEnrollmentSelect({
  source,
  value,
  onChange,
  disabled,
}: {
  source: ReturnType<typeof useSettlementEnrollments>;
  value?: string;
  onChange?: (id: string) => void;
  disabled?: boolean;
}) {
  const { enrollments, enrollmentItems, enrollmentTotal, enrollmentHasMore } =
    source;
  return (
    <>
      {" "}
      <Select
        aria-label="报名"
        style={{ width: "100%" }}
        showSearch
        optionFilterProp="label"
        loading={enrollments.isFetching}
        value={value}
        disabled={disabled}
        placeholder={
          enrollments.error ? "无法读取报名" : "选择报名（可按学员或编号搜索）"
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
        onChange={onChange}
        popupRender={(menu) => (
          <>
            {menu}
            {enrollmentHasMore || enrollmentTotal !== undefined ? (
              <div style={{ padding: "4px 8px" }}>
                <Typography.Text type="secondary" style={{ fontSize: 12 }}>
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
      {enrollments.error && (
        <div role="alert">
          {enrollments.error.message}{" "}
          <Button
            onClick={() =>
              void (enrollments.isFetchNextPageError
                ? enrollments.fetchNextPage()
                : enrollments.refetch())
            }
          >
            重试
          </Button>
        </div>
      )}
    </>
  );
}
