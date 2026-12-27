import { useEffect, useRef, useState } from "react";
import { useMutation, useQuery } from "@tanstack/react-query";
import { Alert, Button, Modal, Select, Space, Table, Typography } from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";

type Employee = components["schemas"]["ResourceView"];
type PreviewItem = components["schemas"]["EmployeeSharePreviewItem"];
type Preview = components["schemas"]["EmployeeSharePreview"];
type Payload = components["schemas"]["EmployeeShareBatchRequest"];
type Operation = NonNullable<Payload["operation"]>;

const moduleName: Record<string, string> = {
  ADMISSIONS: "招生",
  ARCHIVE: "学员档案",
  ORGANIZATION: "组织",
};

/** 按目标学校逐批共享员工；共享不授予账号角色，撤销前须先完成业务交接。 */
export function EmployeeShareDialog({
  open,
  employees,
  onClose,
  onSaved,
}: {
  open: boolean;
  employees: Employee[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [targetSchoolId, setTargetSchoolId] = useState<string>();
  const [operation, setOperation] = useState<Operation>("SHARE");
  const [preview, setPreview] = useState<Preview>();
  const [error, setError] = useState("");
  const requestId = useRef(newRequestId());
  const savedPayload = useRef<Payload | undefined>(undefined);
  const sourceSchoolId = employees[0]?.schoolId;
  const sameSchool =
    !!sourceSchoolId &&
    employees.every((employee) => employee.schoolId === sourceSchoolId);

  const targets = useQuery({
    queryKey: ["employee-share-targets", sourceSchoolId],
    enabled: open && !!sourceSchoolId && sameSchool,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/employees/shares/targets",
        {
          signal,
          params: { query: { sourceSchoolId: sourceSchoolId! } },
        },
      );
      if (!response.ok || !data) throw new Error("无法读取可共享的目标学校");
      return data;
    },
  });
  const shares = useQuery({
    queryKey: ["employee-shares", employees[0]?.id],
    enabled: open && employees.length === 1 && !!employees[0]?.id,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/employees/{id}/shares",
        { signal, params: { path: { id: employees[0]!.id! } } },
      );
      if (!response.ok || !data) throw new Error("无法读取员工共享清单");
      return data;
    },
  });

  const previewMutation = useMutation({
    onMutate: () => {
      setPreview(undefined);
      setError("");
    },
    mutationFn: async () => {
      if (!targetSchoolId) throw new Error("请选择目标学校");
      const body = {
        targetSchoolId,
        employees: employees.map((employee) => ({
          employeeId: employee.id!,
          expectedVersion: employee.version!,
        })),
      };
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/organization/employees/shares/preview",
        { body, headers: { [token.headerName!]: token.token! } },
      );
      if (!response.ok || !data)
        throw new Error("共享影响预览失败，请刷新员工列表后重试");
      return data;
    },
    onSuccess: (result) => {
      setPreview(result);
      setError("");
      savedPayload.current = undefined;
    },
    onError: (reason) =>
      setError(reason instanceof Error ? reason.message : "共享影响预览失败"),
  });
  const batchMutation = useMutation({
    mutationFn: async (payload: Payload) => {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/organization/employees/shares/batch",
        { body: payload, headers: { [token.headerName!]: token.token! } },
      );
      if (response.status === 409) {
        throw new Error("共享状态或待交接记录已变化，请重新检查影响后再操作");
      }
      if (!response.ok || !data)
        throw new Error("共享配置未完成，请原样重试或刷新后检查");
      return data;
    },
    onSuccess: () => {
      setError("");
      savedPayload.current = undefined;
      setPreview(undefined);
      void shares.refetch();
      onSaved();
    },
    onError: (reason) =>
      setError(reason instanceof Error ? reason.message : "共享配置未完成"),
  });

  useEffect(() => {
    if (!open) return;
    setTargetSchoolId(undefined);
    setOperation("SHARE");
    setPreview(undefined);
    setError("");
    requestId.current = newRequestId();
    savedPayload.current = undefined;
  }, [open, employees]);

  function submit() {
    if (!targetSchoolId || !sameSchool) return;
    const blockers = (preview?.employees ?? []).flatMap(
      (item) => item.blockers ?? [],
    );
    if (operation === "REVOKE" && blockers.length > 0) return;
    if (!savedPayload.current) {
      savedPayload.current = {
        requestId: requestId.current,
        targetSchoolId,
        operation,
        employees: employees.map((employee) => ({
          employeeId: employee.id!,
          expectedVersion: employee.version!,
        })),
        expectedCount: employees.length,
      };
    }
    batchMutation.mutate(savedPayload.current);
  }

  const items = preview?.employees ?? [];
  const blockers =
    operation === "REVOKE"
      ? items.flatMap((item) =>
          (item.blockers ?? []).map((blocker, index) => ({
            key: `${item.employeeId}-${blocker.module}-${index}`,
            employeeName: item.employeeName ?? "员工",
            module:
              moduleName[blocker.module ?? ""] ?? blocker.module ?? "业务模块",
            summary: blocker.summary ?? "需要先完成交接",
            count: blocker.count ?? 0,
          })),
        )
      : [];
  const allBlocked = operation === "REVOKE" && blockers.length > 0;
  const ready =
    !!preview && !previewMutation.isPending && !batchMutation.isPending;

  return (
    <Modal
      title="跨校共享员工"
      open={open}
      onCancel={batchMutation.isPending ? undefined : onClose}
      footer={null}
      destroyOnHidden
      width={760}
    >
      <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
        {!sameSchool ? (
          <Alert
            type="error"
            showIcon
            title="批量共享只能选择同一归属学校的员工。"
          />
        ) : null}
        <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
          员工仍归属原学校。共享只允许目标校在业务关系中选择该员工，不会给该员工账号增加目标校角色或查看人事敏感资料的权限。
        </Typography.Paragraph>
        {employees.length === 1 ? (
          <div>
            <Typography.Text strong>当前共享学校</Typography.Text>
            {shares.data?.schools?.length ? (
              <ul>
                {shares.data.schools.map((school) => (
                  <li key={school.id}>{school.name}</li>
                ))}
              </ul>
            ) : (
              <Typography.Paragraph
                type="secondary"
                style={{ margin: "4px 0 0" }}
              >
                {shares.isLoading ? "正在读取…" : "暂未共享到其他学校"}
              </Typography.Paragraph>
            )}
          </div>
        ) : null}
        <Space wrap>
          {targets.isError ? (
            <Alert
              type="error"
              showIcon
              title={
                targets.error instanceof Error
                  ? targets.error.message
                  : "无法读取可共享的目标学校"
              }
            />
          ) : null}
          <Select
            aria-label="目标学校"
            placeholder="选择目标学校"
            style={{ minWidth: 240 }}
            loading={targets.isLoading}
            value={targetSchoolId}
            options={(targets.data ?? []).map((school) => ({
              value: school.id,
              label: school.active ? school.name : `${school.name}（停用）`,
              disabled: operation === "SHARE" && !school.active,
            }))}
            onChange={(value) => {
              setTargetSchoolId(value);
              setPreview(undefined);
              setError("");
              requestId.current = newRequestId();
              savedPayload.current = undefined;
            }}
          />
          <Select
            aria-label="共享操作"
            value={operation}
            options={[
              { value: "SHARE", label: "添加共享" },
              { value: "REVOKE", label: "撤销共享" },
            ]}
            onChange={(value: Operation) => {
              setOperation(value);
              setPreview(undefined);
              setError("");
              requestId.current = newRequestId();
              savedPayload.current = undefined;
            }}
          />
          <Button
            disabled={!sameSchool || !targetSchoolId || employees.length === 0}
            loading={previewMutation.isPending}
            onClick={() => previewMutation.mutate()}
          >
            检查影响
          </Button>
        </Space>
        {error ? <Alert type="error" showIcon title={error} /> : null}
        {preview ? (
          <>
            <Table<PreviewItem>
              rowKey={(item) => item.employeeId ?? "employee"}
              size="small"
              pagination={false}
              dataSource={items}
              columns={[
                { title: "员工", dataIndex: "employeeName" },
                {
                  title: "目标校状态",
                  render: (_, item) =>
                    item.alreadyShared ? "已共享" : "未共享",
                },
              ]}
            />
            {blockers.length ? (
              <>
                <Alert
                  type="warning"
                  showIcon
                  title="以下员工仍有目标校业务关联，完成交接后再撤销共享。"
                />
                <Table
                  rowKey="key"
                  size="small"
                  pagination={false}
                  dataSource={blockers}
                  columns={[
                    { title: "员工", dataIndex: "employeeName" },
                    { title: "模块", dataIndex: "module" },
                    { title: "待交接", dataIndex: "summary" },
                    { title: "数量", dataIndex: "count", width: 72 },
                  ]}
                />
              </>
            ) : null}
            <Space>
              <Button
                type="primary"
                disabled={!ready || allBlocked}
                loading={batchMutation.isPending}
                onClick={submit}
              >
                {operation === "SHARE" ? "确认添加共享" : "确认撤销共享"}
              </Button>
              <Button
                onClick={() => previewMutation.mutate()}
                disabled={previewMutation.isPending}
              >
                重新检查
              </Button>
            </Space>
          </>
        ) : null}
      </Space>
    </Modal>
  );
}
