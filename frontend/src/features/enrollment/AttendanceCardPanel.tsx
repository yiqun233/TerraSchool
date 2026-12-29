import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { csrf, saveBlob, SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { businessError, errorMessage } from "../shared/commercial";

/** 已签发听课证快照视图（新端点未进生成契约，类型就地定义）。 */
type AttendanceCard = {
  id: string;
  number: string;
  enrollmentId: string;
  templateId: string;
  templateRevision: number;
  templateName: string;
  status: string;
  studentName: string;
  className?: string | null;
  courseName?: string | null;
  hours?: string | null;
  validFrom?: string | null;
  validUntil?: string | null;
  campusName?: string | null;
  schoolName?: string | null;
  issuedOn: string;
  voidReason?: string | null;
  downloadable: boolean;
};

type CardTemplate = {
  templateId: string;
  campusId?: string | null;
  campusName?: string | null;
  name: string;
  revision: number;
  status: string;
  schoolDefault: boolean;
};

type CardContext = {
  schoolId: string;
  canWrite: boolean;
  canVoid: boolean;
  enrollmentActive: boolean;
  cards: AttendanceCard[];
  templates: CardTemplate[];
};

async function readJson<T>(
  path: string,
  init: RequestInit | undefined,
  fallback: string,
): Promise<T> {
  const response = await fetch(path, { credentials: "same-origin", ...init });
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok) {
    const problem = await response.json().catch(() => null);
    throw new Error(businessError(problem, fallback));
  }
  return (await response.json()) as T;
}

async function writeJson<T>(
  path: string,
  body: unknown,
  fallback: string,
): Promise<T> {
  const token = await csrf();
  return readJson<T>(
    path,
    {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        [token.headerName!]: token.token!,
      },
      body: JSON.stringify(body),
    },
    fallback,
  );
}

/** 报名详情里的听课证区：列表、生成、下载、作废。 */
export function AttendanceCardPanel({
  id,
  onUnauthorized,
}: {
  id: string;
  onUnauthorized: () => void;
}) {
  const [error, setError] = useState("");
  const [generateOpen, setGenerateOpen] = useState(false);
  const [voiding, setVoiding] = useState<AttendanceCard>();
  const [busy, setBusy] = useState(false);
  const context = useQuery({
    queryKey: ["attendance-cards", id],
    queryFn: async ({ signal }) =>
      readJson<CardContext>(
        "/api/enrollment/enrollments/" +
          encodeURIComponent(id) +
          "/attendance-cards",
        { signal },
        "无法读取听课证",
      ),
  });

  async function download(card: AttendanceCard) {
    setError("");
    try {
      const response = await fetch(
        "/api/enrollment/attendance-cards/" +
          encodeURIComponent(card.id) +
          "/file",
        { credentials: "same-origin" },
      );
      if (response.status === 401)
        throw new SessionExpired("登录已失效，请重新登录");
      if (!response.ok)
        throw new Error(
          businessError(
            await response.json().catch(() => null),
            "下载听课证失败",
          ),
        );
      saveBlob(
        await response.blob(),
        (card.status === "VOIDED" ? "已作废-" : "") + card.number + ".pdf",
      );
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    }
  }

  async function generate(templateId?: string) {
    setBusy(true);
    setError("");
    try {
      const template = context.data?.templates.find(
        (candidate) => candidate.templateId === templateId,
      );
      await writeJson<AttendanceCard>(
        "/api/enrollment/enrollments/" +
          encodeURIComponent(id) +
          "/attendance-cards",
        {
          requestId: newRequestId(),
          templateId: template?.templateId,
          templateRevision: template?.revision,
        },
        "生成听课证失败",
      );
      setGenerateOpen(false);
      await context.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function voidCard(card: AttendanceCard, reason: string) {
    setBusy(true);
    setError("");
    try {
      await writeJson<AttendanceCard>(
        "/api/enrollment/attendance-cards/" +
          encodeURIComponent(card.id) +
          "/void",
        { reason },
        "作废听课证失败",
      );
      setVoiding(undefined);
      await context.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  const templates = context.data?.templates ?? [];

  return (
    <Card title="听课证" size="small" style={{ marginTop: 16 }}>
      {error || context.error ? (
        <Alert
          type="error"
          title={error || errorMessage(context.error, onUnauthorized)}
        />
      ) : null}
      <Space wrap>
        {context.data?.canWrite ? (
          <Button
            onClick={() => {
              setError("");
              setGenerateOpen(true);
            }}
            disabled={!context.data.enrollmentActive || templates.length === 0}
          >
            生成听课证
          </Button>
        ) : null}
        {context.data && !context.data.enrollmentActive ? (
          <Tag>报名生效后才能生成</Tag>
        ) : null}
      </Space>
      {context.data?.canWrite && templates.length === 0 ? (
        <Typography.Paragraph type="secondary">
          学校尚未发布听课证模板，请先在学校设置 → 听课证模板中发布。
        </Typography.Paragraph>
      ) : null}
      <Table
        size="small"
        rowKey="id"
        pagination={false}
        loading={context.isPending}
        dataSource={context.data?.cards ?? []}
        locale={{ emptyText: "该报名尚无听课证" }}
        columns={[
          { title: "听课证编号", dataIndex: "number" },
          {
            title: "状态",
            render: (_: unknown, row: AttendanceCard) =>
              row.status === "ISSUED" ? (
                <Tag color="green">有效</Tag>
              ) : (
                <Space orientation="vertical" size={0}>
                  <Tag>已作废</Tag>
                  {row.voidReason ? (
                    <Typography.Text type="secondary">
                      {row.voidReason}
                    </Typography.Text>
                  ) : null}
                </Space>
              ),
          },
          { title: "学员", dataIndex: "studentName" },
          {
            title: "班级/课程",
            render: (_: unknown, row: AttendanceCard) =>
              [row.className, row.courseName].filter(Boolean).join(" · ") ||
              "—",
          },
          {
            title: "课时数",
            dataIndex: "hours",
            render: (v?: string) => v || "—",
          },
          {
            title: "有效期",
            render: (_: unknown, row: AttendanceCard) =>
              (row.validFrom || "—") + " 至 " + (row.validUntil || "—"),
          },
          {
            title: "校区",
            dataIndex: "campusName",
            render: (v?: string) => v || "—",
          },
          { title: "签发日期", dataIndex: "issuedOn" },
          {
            title: "操作",
            render: (_: unknown, row: AttendanceCard) => (
              <Space wrap>
                <Button
                  type="link"
                  disabled={!row.downloadable}
                  onClick={() => void download(row)}
                >
                  下载
                </Button>
                {context.data?.canVoid && row.status === "ISSUED" ? (
                  <Button
                    size="small"
                    onClick={() => {
                      setError("");
                      setVoiding(row);
                    }}
                  >
                    作废
                  </Button>
                ) : null}
              </Space>
            ),
          },
        ]}
      />
      {generateOpen ? (
        <GenerateDialog
          error={error}
          templates={templates}
          busy={busy}
          onCancel={() => setGenerateOpen(false)}
          onOk={(templateId) => void generate(templateId)}
        />
      ) : null}
      {voiding ? (
        <VoidDialog
          error={error}
          card={voiding}
          busy={busy}
          onCancel={() => setVoiding(undefined)}
          onOk={(reason) => void voidCard(voiding, reason)}
        />
      ) : null}
    </Card>
  );
}

function GenerateDialog({
  error,
  templates,
  busy,
  onCancel,
  onOk,
}: {
  templates: CardTemplate[];
  error: string;
  busy: boolean;
  onCancel: () => void;
  onOk: (templateId?: string) => void;
}) {
  const [templateId, setTemplateId] = useState<string>();
  return (
    <Modal
      open
      title="生成听课证"
      okText="生成"
      confirmLoading={busy}
      onCancel={onCancel}
      onOk={() => onOk(templateId)}
    >
      {error && <Alert type="error" title={error} />}
      <Typography.Paragraph type="secondary">
        按校区出号前，请在组织目录维护学校和校区编码。不指定模板时优先用校区默认模板，其次用学校默认模板。同一报名已有有效证时直接返回原证，不重复占号。
      </Typography.Paragraph>
      <Select
        allowClear
        style={{ width: "100%" }}
        placeholder="校区默认 / 学校默认"
        value={templateId}
        onChange={setTemplateId}
        options={templates.map((template) => ({
          value: template.templateId,
          label:
            template.name +
            (template.campusName
              ? " · " + template.campusName
              : " · 学校默认") +
            " · v" +
            template.revision,
        }))}
      />
    </Modal>
  );
}

function VoidDialog({
  error,
  card,
  busy,
  onCancel,
  onOk,
}: {
  card: AttendanceCard;
  error: string;
  busy: boolean;
  onCancel: () => void;
  onOk: (reason: string) => void;
}) {
  const [form] = Form.useForm<{ reason: string }>();
  return (
    <Modal
      open
      title={"作废听课证 " + card.number}
      okText="确认作废"
      confirmLoading={busy}
      onCancel={onCancel}
      onOk={() => form.submit()}
    >
      {error && <Alert type="error" title={error} />}
      <Typography.Paragraph type="secondary">
        作废保留编号与留痕，证面会标注“已作废”；作废后可重新生成新证。
      </Typography.Paragraph>
      <Form
        form={form}
        layout="vertical"
        onFinish={(values) => onOk(values.reason)}
      >
        <Form.Item
          name="reason"
          label="作废原因"
          rules={[{ required: true, whitespace: true }]}
        >
          <Input.TextArea maxLength={300} rows={3} />
        </Form.Item>
      </Form>
    </Modal>
  );
}
