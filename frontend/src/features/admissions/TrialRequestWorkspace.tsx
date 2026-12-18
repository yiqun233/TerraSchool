import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Drawer,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tag,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";
import { Page, PageHeader, Panel, StateBlock } from "../../shared/ui/Page";
import { useSession } from "../../app/session";
import { checked, errorMessage } from "../shared/commercial";
import { CustomerSchoolSelect, useCustomerSchools } from "./customerSchools";

type TrialRequest = components["schemas"]["TrialRequest"];
type Course = components["schemas"]["TrialCourse"];
type Customer = components["schemas"]["Customer"];

const statusLabels: Record<string, string> = {
  PENDING: "待审批",
  APPROVED: "已通过",
  REJECTED: "已驳回",
  CANCELED: "已撤回",
};

const statusColors: Record<string, string> = {
  PENDING: "processing",
  APPROVED: "success",
  REJECTED: "error",
  CANCELED: "default",
};

/** 期望时间由日期与人工填写的时间说明拼成，后端不做时刻归一。 */
function preferredText(row: TrialRequest) {
  const day = row.preferredDate ?? "-";
  return row.preferredTimeNote ? day + " " + row.preferredTimeNote : day;
}

/**
 * 试听申请审批：提交申请即生成 TRIAL_REQUEST 审批单，批量走既有审批工作台。
 *
 * 申请状态只是审批结果的镜像，页面不做二次判定；审批通过后才可以转试听预约，
 * 转预约的容量与重复校验仍由试听预约服务负责。
 */
export function TrialRequestWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const canRead = !!permissions?.grantedActions?.includes("TRIAL_READ");
  const canMaintain = !!permissions?.grantedActions?.includes("TRIAL_MAINTAIN");
  const schools = useCustomerSchools(onUnauthorized);
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const current = schoolId ?? schools.schools[0]?.id;
  const [status, setStatus] = useState<string>();
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [open, setOpen] = useState(false);
  const [converting, setConverting] = useState<TrialRequest>();
  const queryClient = useQueryClient();

  const requests = useQuery({
    queryKey: ["trial-requests", current, status],
    enabled: canRead && !!current,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/admissions/trial-requests", {
          params: {
            query: { schoolId: current!, status: status || undefined },
          },
          signal,
        }),
        "无法读取试听申请",
      ),
  });
  const courses = useQuery({
    queryKey: ["trial-courses", current],
    enabled: canMaintain && (open || !!converting) && !!current,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/admissions/trial-courses", {
          params: { query: { schoolId: current! } },
          signal,
        }),
        "无法读取试听课程",
      ),
  });
  const customers = useQuery({
    queryKey: ["trial-customers", current],
    enabled: canMaintain && open && !!current,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/admissions/customers", {
          params: { query: { schoolId: current!, page: 0, size: 100 } },
          signal,
        }),
        "无法读取客户列表",
      ),
  });

  const activeCourses = (courses.data ?? []).filter(
    (course) => course.status === "ACTIVE",
  );

  async function withdraw(request: TrialRequest) {
    setError("");
    setNotice("");
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/admissions/trial-requests/{id}/cancel", {
          params: { path: { id: request.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: request.version },
        }),
        "撤回试听申请失败",
      );
      setNotice("试听申请已撤回，关联审批单同步作废。");
      await queryClient.invalidateQueries({ queryKey: ["trial-requests"] });
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    }
  }

  function confirmWithdraw(request: TrialRequest) {
    Modal.confirm({
      title: "撤回这张试听申请？",
      content: "撤回后关联审批单会作废，客户需要重新提交申请才能继续审批。",
      okText: "确认撤回",
      cancelText: "返回",
      onOk: () => withdraw(request),
    });
  }

  return (
    <Page>
      <PageHeader
        title="试听申请审批"
        description="登记客户的试听意愿并生成审批单，审批通过后转成试听预约；撤回、驳回与失效都会同步回写申请状态。"
      />
      {error || requests.error ? (
        <Alert
          type="error"
          title={error || requests.error?.message}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {notice ? (
        <Alert
          type="success"
          title={notice}
          showIcon
          closable
          onClose={() => setNotice("")}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Panel ariaLabel="试听申请设置">
        <Space wrap>
          {!globalSchool && (
            <CustomerSchoolSelect
              schools={schools.schools}
              value={current}
              onChange={(value) => {
                setSchoolId(value);
                setError("");
                setNotice("");
              }}
            />
          )}
          <Select
            aria-label="申请状态"
            allowClear
            placeholder="全部状态"
            value={status}
            onChange={setStatus}
            style={{ width: 160 }}
            options={Object.entries(statusLabels).map(([value, label]) => ({
              value,
              label,
            }))}
          />
          <Button
            onClick={() =>
              void queryClient.invalidateQueries({
                queryKey: ["trial-requests"],
              })
            }
          >
            刷新
          </Button>
        </Space>
      </Panel>
      {!canRead ? (
        <StateBlock
          title="没有试听查看权限"
          hint="请联系机构管理员在角色模板中授予「试听查看」后再访问。"
        />
      ) : !current ? (
        <StateBlock
          title="没有可操作的校区"
          hint="当前账号未在任一校区获得招生权限。"
        />
      ) : (
        <Panel
          ariaLabel="试听申请列表"
          headEnd={
            canMaintain ? (
              <Button type="primary" onClick={() => setOpen(true)}>
                新建试听申请
              </Button>
            ) : null
          }
        >
          <Table<TrialRequest>
            scroll={{ x: 960 }}
            size="small"
            rowKey="id"
            loading={requests.isLoading}
            dataSource={requests.data ?? []}
            pagination={false}
            locale={{ emptyText: "该筛选范围内没有试听申请" }}
            columns={[
              { title: "客户", dataIndex: "customerName" },
              {
                title: "课程",
                dataIndex: "courseName",
                render: (value?: string) => value || "待定",
              },
              {
                title: "期望时间",
                render: (_: unknown, row: TrialRequest) => preferredText(row),
              },
              {
                title: "备注",
                dataIndex: "note",
                render: (value?: string) => value || "-",
              },
              {
                title: "状态",
                dataIndex: "status",
                render: (value: string) => (
                  <Tag color={statusColors[value] ?? "default"}>
                    {statusLabels[value] ?? value}
                  </Tag>
                ),
              },
              {
                title: "转预约",
                dataIndex: "bookingId",
                render: (value?: string) =>
                  value ? (
                    <Tag color="purple">已转预约</Tag>
                  ) : (
                    <span style={{ color: "var(--ts-muted, #666)" }}>
                      未转化
                    </span>
                  ),
              },
              {
                title: "操作",
                render: (_: unknown, row: TrialRequest) => {
                  if (!canMaintain) return "-";
                  if (row.status === "PENDING") {
                    return (
                      <Button
                        size="small"
                        danger
                        onClick={() => confirmWithdraw(row)}
                      >
                        撤回
                      </Button>
                    );
                  }
                  if (row.status === "APPROVED" && !row.bookingId) {
                    return (
                      <Button size="small" onClick={() => setConverting(row)}>
                        转预约
                      </Button>
                    );
                  }
                  return "-";
                },
              },
            ]}
          />
        </Panel>
      )}
      {open && current ? (
        <RequestForm
          schoolId={current}
          courses={activeCourses}
          customers={customers.data?.items ?? []}
          onClose={() => setOpen(false)}
          onDone={() => {
            setOpen(false);
            setNotice("试听申请已提交，等待审批。");
            void queryClient.invalidateQueries({
              queryKey: ["trial-requests"],
            });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {converting ? (
        <ConvertForm
          request={converting}
          courses={activeCourses}
          onClose={() => setConverting(undefined)}
          onDone={() => {
            setConverting(undefined);
            setNotice("已转为试听预约。");
            void queryClient.invalidateQueries({
              queryKey: ["trial-requests"],
            });
            void queryClient.invalidateQueries({
              queryKey: ["trial-bookings"],
            });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}

function RequestForm({
  schoolId,
  courses,
  customers,
  onClose,
  onDone,
  onUnauthorized,
}: {
  schoolId: string;
  courses: Course[];
  customers: Customer[];
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function save(values: {
    customerId: string;
    trialCourseId?: string;
    preferredDate: string;
    preferredTimeNote?: string;
    note?: string;
  }) {
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/admissions/trial-requests", {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            schoolId,
            customerId: values.customerId,
            trialCourseId: values.trialCourseId,
            preferredDate: values.preferredDate,
            preferredTimeNote: values.preferredTimeNote,
            note: values.note,
          },
        }),
        "提交试听申请失败",
      );
      onDone();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Drawer
      title="新建试听申请"
      open
      width={420}
      onClose={onClose}
      destroyOnHidden
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        onFinish={(values) => void save(values as Parameters<typeof save>[0])}
      >
        <Form.Item
          label="客户"
          name="customerId"
          rules={[{ required: true, message: "请选择客户" }]}
        >
          <Select
            showSearch
            optionFilterProp="label"
            placeholder="选择本校客户"
            disabled={busy}
            options={customers.map((customer) => ({
              value: customer.id!,
              label: (customer.name ?? "") + " " + (customer.maskedPhone ?? ""),
            }))}
          />
        </Form.Item>
        <Form.Item label="意向课程" name="trialCourseId">
          <Select
            allowClear
            placeholder="可以先不指定，转预约时再选"
            disabled={busy}
            options={courses.map((course) => ({
              value: course.id!,
              label: course.name,
            }))}
          />
        </Form.Item>
        <Form.Item
          label="期望试听日期"
          name="preferredDate"
          rules={[{ required: true, message: "请选择期望日期" }]}
        >
          <Input type="date" disabled={busy} />
        </Form.Item>
        <Form.Item label="期望时段" name="preferredTimeNote">
          <Input
            maxLength={100}
            disabled={busy}
            placeholder="例如 工作日下午 4 点后、周末上午"
          />
        </Form.Item>
        <Form.Item label="申请备注" name="note">
          <Input.TextArea
            rows={3}
            maxLength={200}
            disabled={busy}
            placeholder="客户的试听诉求、关注点或特殊安排"
          />
        </Form.Item>
        <p style={{ color: "var(--ts-muted, #666)", marginTop: 0 }}>
          同一客户同一课程只保留一张待审批的试听申请（未指定课程视为同一档）；提交后由审批工作台处理。
        </p>
        <Button type="primary" htmlType="submit" loading={busy}>
          提交申请
        </Button>
      </Form>
    </Drawer>
  );
}

function ConvertForm({
  request,
  courses,
  onClose,
  onDone,
  onUnauthorized,
}: {
  request: TrialRequest;
  courses: Course[];
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function save(values: { trialCourseId: string; scheduledAt: string }) {
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/admissions/trial-requests/{id}/convert", {
          params: { path: { id: request.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            trialCourseId: values.trialCourseId,
            scheduledAt: values.scheduledAt,
          },
        }),
        "转为试听预约失败",
      );
      onDone();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={"转试听预约：" + (request.customerName ?? "")}
      open
      onCancel={onClose}
      footer={null}
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{ trialCourseId: request.trialCourseId }}
        onFinish={(values) => void save(values as Parameters<typeof save>[0])}
      >
        <Form.Item
          label="试听课程"
          name="trialCourseId"
          rules={[{ required: true, message: "请选择课程" }]}
        >
          <Select
            placeholder="只列出启用的课程"
            disabled={busy}
            options={courses.map((course) => ({
              value: course.id!,
              label: course.name + "（" + course.capacity + " 人/时段）",
            }))}
          />
        </Form.Item>
        <Form.Item
          label="试听时间"
          name="scheduledAt"
          rules={[{ required: true, message: "请选择试听时间" }]}
        >
          <Input type="datetime-local" disabled={busy} />
        </Form.Item>
        <p style={{ color: "var(--ts-muted, #666)", marginTop: 0 }}>
          转预约会占用课程时段容量；同一客户同一课程同一时段只能有一条未取消预约。
        </p>
        <Button type="primary" htmlType="submit" loading={busy}>
          创建预约
        </Button>
      </Form>
    </Modal>
  );
}
