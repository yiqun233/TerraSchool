import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
  Divider,
  Form,
  Input,
  Select,
  Space,
  Tag,
  Typography,
} from "antd";
import { api, csrf, SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { businessError, checked, errorMessage } from "../shared/commercial";

/** 听课证相关的新端点未进生成契约，类型就地定义。 */
type CardVariable = { code: string; label: string; example: string };

type CardTemplate = {
  templateId: string;
  schoolId: string;
  campusId?: string | null;
  campusName?: string | null;
  name: string;
  revision: number;
  title: string;
  body: string;
  status: string;
  schoolDefault: boolean;
  active: boolean;
};

type Catalog = {
  templates: CardTemplate[];
  campuses: { id: string; name: string }[];
  variables: CardVariable[];
  canMaintain: boolean;
};

type FormValues = {
  name: string;
  title: string;
  body: string;
  campusId?: string;
  defaultTemplate: boolean;
  active: boolean;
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

/** 学校设置里的听课证模板工作区：多模板、学校默认/校区覆盖、变量、预览与发布。 */
export function AttendanceCardTemplateWorkspace({
  school,
  onSaved,
  onUnauthorized,
}: {
  school: string;
  onSaved?: () => void;
  onUnauthorized: () => void;
}) {
  const [selectedId, setSelectedId] = useState<string>();
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [previewBusy, setPreviewBusy] = useState(false);
  const [previewUrl, setPreviewUrl] = useState<string>();
  const [previewEnrollmentId, setPreviewEnrollmentId] = useState<string>();
  const newTemplateId = useRef<string | undefined>(undefined);
  const catalog = useQuery({
    queryKey: ["attendance-card-template-catalog", school],
    queryFn: async ({ signal }) =>
      readJson<Catalog>(
        "/api/enrollment/attendance-card-templates?school=" +
          encodeURIComponent(school),
        { signal },
        "无法读取听课证模板",
      ),
  });
  const actualEnrollments = useQuery({
    queryKey: ["attendance-card-preview-enrollments", school],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/enrollments", {
          params: { query: { schoolId: school, page: 0, size: 100 } },
          signal,
        }),
        "无法读取真实报名预览数据",
      ),
  });
  const templates = catalog.data?.templates ?? [];
  const selected = creating
    ? undefined
    : (templates.find((template) => template.templateId === selectedId) ??
      templates[0]);
  const currentId = selected?.templateId ?? (creating ? "new" : undefined);
  const [form] = Form.useForm<FormValues>();

  useEffect(() => {
    if (!previewUrl) return;
    return () => URL.revokeObjectURL(previewUrl);
  }, [previewUrl]);

  async function saveDraft(values: FormValues) {
    if (!catalog.data?.canMaintain) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const templateId =
        selected?.templateId ?? (newTemplateId.current ??= newRequestId());
      const headers = {
        "Content-Type": "application/json",
        [token.headerName!]: token.token!,
      };
      const body = JSON.stringify({
        templateId,
        expectedRevision: selected?.revision ?? 0,
        name: values.name,
        campusId: selected
          ? (selected.campusId ?? null)
          : values.campusId || null,
        defaultTemplate: values.defaultTemplate,
        active: values.active,
        title: values.title,
        body: values.body,
      });
      const saved = await readJson<CardTemplate>(
        selected
          ? "/api/enrollment/attendance-card-templates/" +
              encodeURIComponent(templateId) +
              "?school=" +
              encodeURIComponent(school)
          : "/api/enrollment/attendance-card-templates?school=" +
              encodeURIComponent(school),
        { method: selected ? "PUT" : "POST", headers, body },
        "保存听课证模板失败",
      );
      setCreating(false);
      setSelectedId(saved.templateId);
      newTemplateId.current = undefined;
      await catalog.refetch();
      onSaved?.();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function publishDraft() {
    if (!selected || selected.status !== "DRAFT" || !catalog.data?.canMaintain)
      return;
    const templateId = selected.templateId;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      await readJson<CardTemplate>(
        "/api/enrollment/attendance-card-templates/" +
          encodeURIComponent(templateId) +
          "/publish?school=" +
          encodeURIComponent(school),
        {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({ expectedRevision: selected.revision }),
        },
        "发布听课证模板失败",
      );
      await catalog.refetch();
      onSaved?.();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function preview() {
    if (!selected || !catalog.data?.canMaintain || !previewEnrollmentId) {
      setError("请选择模板版本和真实报名记录后预览。");
      return;
    }
    setPreviewBusy(true);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch(
        "/api/enrollment/attendance-card-templates/" +
          encodeURIComponent(selected.templateId) +
          "/preview?school=" +
          encodeURIComponent(school),
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({
            templateId: selected.templateId,
            revision: selected.revision,
            enrollmentId: previewEnrollmentId,
          }),
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) {
        const problem = await response.json().catch(() => null);
        throw new Error(errorMessage(problem, onUnauthorized));
      }
      setPreviewUrl(URL.createObjectURL(await response.blob()));
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setPreviewBusy(false);
    }
  }

  function insertVariable(code: string) {
    const body: string = form.getFieldValue("body") ?? "";
    const separator = body === "" || body.endsWith("\n") ? "" : " ";
    form.setFieldValue("body", body + separator + "{{" + code + "}}");
  }

  const initialValues: FormValues = {
    name: selected?.name ?? "",
    title: selected?.title ?? "听课证",
    body: selected?.body ?? "",
    campusId: selected?.campusId ?? undefined,
    defaultTemplate: selected?.schoolDefault ?? false,
    active: selected?.active ?? true,
  };

  return (
    <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
      {error || catalog.error ? (
        <Alert
          type="error"
          title={error || errorMessage(catalog.error, onUnauthorized)}
        />
      ) : null}
      <Space wrap>
        <Select
          aria-label="听课证模板"
          style={{ minWidth: 300 }}
          loading={catalog.isPending}
          value={currentId === "new" ? undefined : currentId}
          placeholder="选择听课证模板"
          options={templates.map((template) => ({
            value: template.templateId,
            label:
              template.name +
              (template.campusName
                ? " · " + template.campusName
                : " · 学校默认") +
              " · " +
              (template.status === "DRAFT"
                ? "草稿"
                : "已发布 v" + template.revision),
          }))}
          onChange={(value) => {
            setCreating(false);
            setSelectedId(value);
            setPreviewUrl(undefined);
          }}
        />
        {catalog.data?.canMaintain ? (
          <Button
            onClick={() => {
              setCreating(true);
              setSelectedId(undefined);
              setPreviewUrl(undefined);
            }}
          >
            新建听课证模板
          </Button>
        ) : null}
      </Space>
      {currentId ? (
        <>
          <Form
            name="attendanceCardTemplate"
            key={currentId + ":" + (selected?.revision ?? 0)}
            form={form}
            layout="vertical"
            initialValues={initialValues}
            disabled={!catalog.data?.canMaintain || busy}
            onFinish={(values) => void saveDraft(values)}
          >
            <Form.Item
              name="name"
              label="模板名称"
              rules={[{ required: true }]}
            >
              <Input maxLength={100} />
            </Form.Item>
            <Form.Item
              name="title"
              label="听课证标题"
              rules={[{ required: true }]}
            >
              <Input maxLength={120} />
            </Form.Item>
            <Form.Item
              name="body"
              label="听课证正文"
              rules={[{ required: true }]}
            >
              <Input.TextArea maxLength={16000} rows={10} />
            </Form.Item>
            <Space wrap align="start">
              {selected ? (
                <Form.Item label="适用范围">
                  <Typography.Text>
                    {selected.campusName ?? "学校默认（全部校区可继承）"}
                  </Typography.Text>
                </Form.Item>
              ) : (
                <Form.Item name="campusId" label="适用范围">
                  <Select
                    style={{ minWidth: 260 }}
                    allowClear
                    placeholder="学校默认（全部校区可继承）"
                    options={(catalog.data?.campuses ?? []).map((campus) => ({
                      value: campus.id,
                      label: "校区覆盖：" + campus.name,
                    }))}
                  />
                </Form.Item>
              )}
              <Form.Item name="defaultTemplate" valuePropName="checked">
                <Checkbox>设为默认模板（校区覆盖优先于学校默认）</Checkbox>
              </Form.Item>
              <Form.Item name="active" valuePropName="checked">
                <Checkbox>启用</Checkbox>
              </Form.Item>
            </Space>
            {selected ? (
              <Space>
                <Tag color={selected.status === "DRAFT" ? "orange" : "green"}>
                  {selected.status === "DRAFT"
                    ? "草稿 v" + selected.revision
                    : "已发布 v" + selected.revision}
                </Tag>
              </Space>
            ) : null}
            {catalog.data?.canMaintain ? (
              <Button type="primary" htmlType="submit" loading={busy}>
                保存草稿
              </Button>
            ) : null}
          </Form>
          {selected?.status === "DRAFT" && catalog.data?.canMaintain ? (
            <Button loading={busy} onClick={() => void publishDraft()}>
              发布此版本
            </Button>
          ) : null}
        </>
      ) : (
        <Typography.Text type="secondary">
          当前没有听课证模板。新建后可保存草稿、插入变量、预览并发布。
        </Typography.Text>
      )}
      <Divider titlePlacement="start">可用变量</Divider>
      <Space wrap>
        {(catalog.data?.variables ?? []).map((variable) => (
          <Button
            key={variable.code}
            size="small"
            title={"示例：" + variable.example}
            disabled={!catalog.data?.canMaintain || !currentId}
            onClick={() => insertVariable(variable.code)}
          >
            {variable.label}
          </Button>
        ))}
      </Space>
      <Typography.Paragraph type="secondary">
        点击变量插入光标所在正文末尾；未列出的变量不能保存。预览使用真实报名数据，不落库、不占号。
      </Typography.Paragraph>
      {selected && catalog.data?.canMaintain ? (
        <>
          <Divider titlePlacement="start">使用真实报名数据预览</Divider>
          <Space wrap>
            <Select
              aria-label="预览报名"
              showSearch
              optionFilterProp="label"
              style={{ minWidth: 340 }}
              loading={actualEnrollments.isPending}
              value={previewEnrollmentId}
              placeholder="选择真实报名记录"
              options={(actualEnrollments.data?.items ?? []).map((item) => ({
                value: item.id,
                label:
                  item.studentName +
                  " · " +
                  item.productName +
                  " · " +
                  item.createdAt,
              }))}
              onChange={(value) => {
                setPreviewEnrollmentId(value);
                setPreviewUrl(undefined);
              }}
            />
            <Button loading={previewBusy} onClick={() => void preview()}>
              生成预览 PDF
            </Button>
          </Space>
          {actualEnrollments.error ? (
            <Alert
              type="error"
              title={errorMessage(actualEnrollments.error, onUnauthorized)}
            />
          ) : null}
          {previewUrl ? (
            <iframe
              title="真实报名数据听课证预览"
              src={previewUrl}
              style={{ width: "100%", height: 480, border: "1px solid #ddd" }}
            />
          ) : null}
        </>
      ) : null}
    </Space>
  );
}
