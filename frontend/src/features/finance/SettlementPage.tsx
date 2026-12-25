import { useSettlementEnrollments } from "./useSettlementEnrollments";
import { SettlementEnrollmentSelect } from "./SettlementEnrollmentSelect";
import { usePageActions } from "../../app/session";
import { useSchoolId } from "../../app/school";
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

  const source = useSettlementEnrollments(current, onUnauthorized);
  const { enrollments, enrollmentItems } = source;
  const actions = usePageActions();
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
        title="结算试算与团培"
        description="按模式 4/5 回算实际单价与实际费用，核对退款依据与尾差；退课时自动留结算调整记录。"
      />
      <Panel ariaLabel="结算对象">
        <Toolbar>
          <Space wrap size={12} style={{ padding: 12 }}>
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
            <div style={{ width: "min(420px,72vw)" }}>
              <SettlementEnrollmentSelect
                source={source}
                value={enrollmentId}
                onChange={setEnrollmentId}
              />
            </div>{" "}
            <Button
              type="primary"
              disabled={!enrollmentId || !enrollments.isSuccess}
              onClick={() => setPreviewOpen(true)}
            >
              结算试算
            </Button>
          </Space>
        </Toolbar>
      </Panel>
      <GroupTrainingPanel
        key={current}
        canReview={!!actions?.includes("RECEIPT_REVIEW")}
        canApply={!!actions?.includes("REFUND_APPLY")}
        schoolId={current!}
        canMaintain={!!actions?.includes("FUNDS_RECEIPT")}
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
