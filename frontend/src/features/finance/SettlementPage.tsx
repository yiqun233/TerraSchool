import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Button, Select, Space } from "antd";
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

/**
 * 结算工作台：按报名查模式 4/5 的结算试算与结算调整记录，并维护团体培训付款分摊。
 * 试算只读，不写账；退课时由后端留结算调整，锁月只拦写不拦看。
 */
export function SettlementPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId] = useState<string>();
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

  const enrollments = useQuery({
    queryKey: ["settlement-enrollments", current],
    enabled: !!current,
    queryFn: async (): Promise<EnrollmentView[]> => {
      const { data, response } = await api.GET("/api/enrollment/enrollments", {
        params: { query: { schoolId: current!, size: 200 } },
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403) throw new Error("无该学校的报名读取权限");
      if (!response.ok || !data) throw new Error("无法读取报名列表");
      return data.items ?? [];
    },
  });

  const selected = (enrollments.data ?? []).find(
    (item) => item.id === enrollmentId,
  );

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
              options={(enrollments.data ?? []).map((item) => ({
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
