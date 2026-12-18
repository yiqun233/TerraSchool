import { useSchoolId } from "../../app/school";
import { useRef, useState } from "react";
import {
  Alert,
  App as AntApp,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Switch,
  Table,
  Typography,
} from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useSession } from "../../app/session";
import { api, csrf, saveBlob, SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  Page,
  PageHeader,
  PageState,
  Panel,
  StatusTag,
  Toolbar,
} from "../../shared/ui/Page";
import styles from "./DocumentLibrary.module.css";

/** 后端 DocumentLibrary 契约的前端收窄；新端点暂未进生成契约，类型就地定义。 */
type CategoryView = {
  id: string;
  schoolId: string;
  name: string;
  sortOrder: number;
  active: boolean;
  version: number;
};

type DocumentView = {
  id: string;
  schoolId: string;
  categoryId: string;
  categoryName: string;
  title: string;
  description: string;
  visibility: "SCHOOL" | "CAMPUS";
  campusId?: string | null;
  campusName?: string | null;
  status: "DRAFT" | "PUBLISHED" | "ARCHIVED";
  currentVersionId?: string | null;
  currentVersionNo?: number | null;
  currentVersionName?: string | null;
  currentVersionSize?: number | null;
  versionCount: number;
  version: number;
  updatedAt: string;
};

type VersionView = {
  id: string;
  documentId: string;
  versionNo: number;
  name: string;
  contentType: string;
  size: number;
  sha256: string;
  uploadedBy: string;
  uploadedAt: string;
  current: boolean;
};

type CategoryForm = { name: string; sortOrder: number; active?: boolean };

type DocumentForm = {
  title: string;
  description?: string;
  categoryId: string;
  visibility: "SCHOOL" | "CAMPUS";
  campusId?: string;
};

const STATUS_LABEL: Record<DocumentView["status"], string> = {
  DRAFT: "草稿",
  PUBLISHED: "已发布",
  ARCHIVED: "已归档",
};

const STATUS_TONE: Record<DocumentView["status"], "ok" | "warn" | "neutral"> = {
  DRAFT: "warn",
  PUBLISHED: "ok",
  ARCHIVED: "neutral",
};

const FAILURE_TEXT: Record<string, string> = {
  ACCESS_DENIED: "当前权限或学校范围不足，无法执行该操作。",
  VERSION_CONFLICT: "资料已被其他人修改，请刷新后核对再试。",
  IDEMPOTENCY_MISMATCH: "同一请求已用于其他操作，请刷新后重新提交。",
  CATEGORY_NAME_TAKEN: "分类名称已存在，请换一个名称。",
  CATEGORY_UNAVAILABLE: "所选分类不存在或已停用，请重新选择。",
  CAMPUS_UNAVAILABLE: "所选校区不属于当前学校或已停用，请重新选择。",
  DOCUMENT_ARCHIVED: "文档已归档，不能再修改或上传版本。",
  DOCUMENT_VERSION_REQUIRED: "发布前请先上传至少一个版本。",
  UPLOAD_RESERVATION_EXPIRED: "上传预留已过期，请重新选择文件上传。",
  STORAGE_NOT_CONFIGURED: "文件存储尚未配置，请联系平台管理员。",
  INVALID_INPUT: "输入不合法，请检查后重试。",
};

class RequestFailure extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string) {
    super(code);
    this.status = status;
    this.code = code;
  }
}

function errorText(code?: string) {
  return (code && FAILURE_TEXT[code]) || "操作失败，请稍后重试。";
}

async function failureFrom(response: Response): Promise<RequestFailure> {
  const body = (await response.json().catch(() => null)) as {
    code?: string;
  } | null;
  return new RequestFailure(response.status, body?.code ?? "UNKNOWN");
}

async function fetchJson<T>(path: string): Promise<T> {
  const response = await fetch(path, { credentials: "same-origin" });
  if (response.status === 401) throw new RequestFailure(401, "SESSION_EXPIRED");
  if (!response.ok) throw await failureFrom(response);
  return (await response.json()) as T;
}

/** 统一把后端稳定错误码翻译成用户能看懂的中文；401 交回会话层处理。 */
function describeFailure(
  failure: unknown,
  fallback: string,
  onUnauthorized: () => void,
) {
  if (
    failure instanceof SessionExpired ||
    (failure instanceof RequestFailure && failure.status === 401)
  ) {
    onUnauthorized();
    return "登录已失效，请重新登录。";
  }
  if (failure instanceof RequestFailure) return errorText(failure.code);
  return failure instanceof Error ? failure.message : fallback;
}

function formatSize(bytes?: number | null) {
  if (bytes == null) return "—";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${Math.round(bytes / 1024)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

function formatTime(value?: string) {
  if (!value) return "—";
  const date = new Date(value);
  return Number.isNaN(date.getTime())
    ? value
    : date.toLocaleString("zh-CN", { hour12: false });
}

/**
 * 共享文档库：分类侧栏 + 文档列表 + 版本上传/历史 + 发布归档与下载。
 *
 * <p>文档二进制不经过前端拼装，下载走后端鉴权流式接口；可见范围标注为“指定校区”时，
 * 当前实现按同校可见处理（后端没有可复用的校区资源范围入口），页面如实说明这一限制。
 */
export function SharedDocumentLibrary({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { session, permissions } = useSession();
  const { message, modal } = AntApp.useApp();
  const canRead = !!permissions?.grantedActions?.includes("DOCUMENT_READ");
  const canMaintain =
    !!permissions?.grantedActions?.includes("DOCUMENT_MAINTAIN");
  const identityKey = `${session.tenantId}:${session.accountId}`;
  const readableSchoolIds = permissions?.readableSchoolIds ?? [];
  const readableKey = readableSchoolIds.join(",");

  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [categoryFilter, setCategoryFilter] = useState<string>();
  const [statusFilter, setStatusFilter] = useState<string>();
  const client = useQueryClient();
  const [categoryOpen, setCategoryOpen] = useState(false);
  const [editingCategory, setEditingCategory] = useState<CategoryView>();
  const [categoryError, setCategoryError] = useState("");
  const [categoryBusy, setCategoryBusy] = useState(false);
  const [documentOpen, setDocumentOpen] = useState(false);
  const [editingDocument, setEditingDocument] = useState<DocumentView>();
  const [documentError, setDocumentError] = useState("");
  const [documentBusy, setDocumentBusy] = useState(false);
  const [uploadTarget, setUploadTarget] = useState<DocumentView>();
  const [uploadFile, setUploadFile] = useState<File>();
  const [uploadError, setUploadError] = useState("");
  const [uploadBusy, setUploadBusy] = useState(false);
  const [versionTarget, setVersionTarget] = useState<DocumentView>();
  const [categoryForm] = Form.useForm<CategoryForm>();
  const [documentForm] = Form.useForm<DocumentForm>();
  const visibility = Form.useWatch("visibility", documentForm);

  // 结果未确认时保留同一请求身份；明确失败（4xx）才允许换新身份重试。
  const pendingCategory = useRef<{ key: string; requestId: string } | null>(
    null,
  );
  const pendingDocument = useRef<{ key: string; requestId: string } | null>(
    null,
  );
  const pendingUpload = useRef<{ key: string; requestId: string } | null>(null);
  const pendingStatus = useRef<{ key: string; requestId: string } | null>(null);
  const fileInput = useRef<HTMLInputElement>(null);

  const schools = useQuery({
    queryKey: ["document-library-schools", identityKey, readableKey],
    enabled: canRead && !!permissions && !globalSchool,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/school-options",
        { signal, params: { query: { search: "" } } },
      );
      if (!response.ok) throw new Error("无法读取学校列表");
      const allowed = new Set(readableSchoolIds);
      return (data ?? [])
        .filter((school) => allowed.has(school.id ?? ""))
        .map((school) => ({
          value: school.id ?? "",
          label: school.name ?? "未命名学校",
        }));
    },
  });
  const schoolOptions = schools.error ? [] : (schools.data ?? []);
  const requestedSchool = schoolId || schoolOptions[0]?.value;
  const activeSchool = schoolOptions.find(
    (school) => school.value === requestedSchool,
  );
  // 全局学校已经按 DOCUMENT_READ 校验，组织选项仅用于独立学校选择。
  const activeSchoolId = globalSchool
    ? (schoolId ?? "")
    : (activeSchool?.value ?? "");

  const overview = useQuery({
    queryKey: ["document-library-campuses", identityKey, activeSchoolId],
    enabled: canRead && canMaintain && !!activeSchoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/organization/overview", {
        signal,
      });
      if (!response.ok) throw new Error("无法读取校区列表");
      const school = (data?.schools ?? []).find(
        (item) => item.id === activeSchoolId,
      );
      return (school?.campuses ?? []).map((campus) => ({
        value: campus.id ?? "",
        label: campus.name ?? "未命名校区",
      }));
    },
  });
  const campusOptions = overview.data ?? [];

  const libraryKey = ["document-library", identityKey, activeSchoolId];
  const library = useQuery({
    queryKey: [...libraryKey, canMaintain, categoryFilter, statusFilter],
    enabled: canRead && !!activeSchoolId,
    retry: false,
    queryFn: async () => {
      try {
        const categoryParams = new URLSearchParams({
          schoolId: activeSchoolId,
        });
        if (canMaintain) categoryParams.set("includeInactive", "true");
        const documentParams = new URLSearchParams({
          schoolId: activeSchoolId,
        });
        if (categoryFilter) documentParams.set("categoryId", categoryFilter);
        if (statusFilter) documentParams.set("status", statusFilter);
        const [loadedCategories, loadedDocuments] = await Promise.all([
          fetchJson<CategoryView[]>(
            `/api/organization/document-categories?${categoryParams.toString()}`,
          ),
          fetchJson<DocumentView[]>(
            `/api/organization/documents?${documentParams.toString()}`,
          ),
        ]);
        return { categories: loadedCategories, documents: loadedDocuments };
      } catch (failure) {
        throw new Error(
          describeFailure(failure, "无法读取共享文档。", onUnauthorized),
        );
      }
    },
  });
  const categories = library.error ? [] : (library.data?.categories ?? []);
  const documents = library.error ? [] : (library.data?.documents ?? []);
  const loading = library.isFetching;
  const error = library.error?.message;
  const load = () => client.invalidateQueries({ queryKey: libraryKey });
  const history = useQuery({
    queryKey: [
      "document-library-versions",
      identityKey,
      activeSchoolId,
      versionTarget?.id,
    ],
    enabled: canRead && !!activeSchoolId && !!versionTarget,
    retry: false,
    gcTime: 0,
    queryFn: async () => {
      try {
        return await fetchJson<VersionView[]>(
          "/api/organization/documents/" + versionTarget!.id + "/versions",
        );
      } catch (failure) {
        throw new Error(
          describeFailure(failure, "无法读取版本历史。", onUnauthorized),
        );
      }
    },
  });
  const versionsError = history.error?.message;
  const versionsLoading = history.isFetching;
  const versions = history.data ?? [];

  async function sendJson(path: string, method: "POST" | "PUT", body: unknown) {
    const token = await csrf();
    return fetch(path, {
      method,
      credentials: "same-origin",
      headers: {
        "Content-Type": "application/json",
        [token.headerName!]: token.token!,
      },
      body: JSON.stringify(body),
    });
  }

  function openCreateCategory() {
    setEditingCategory(undefined);
    setCategoryError("");
    categoryForm.resetFields();
    categoryForm.setFieldsValue({ name: "", sortOrder: 0 });
    setCategoryOpen(true);
  }

  function openEditCategory(category: CategoryView) {
    setEditingCategory(category);
    setCategoryError("");
    categoryForm.setFieldsValue({
      name: category.name,
      sortOrder: category.sortOrder,
      active: category.active,
    });
    setCategoryOpen(true);
  }

  async function saveCategory(values: CategoryForm) {
    if (categoryBusy) return;
    const name = values.name.trim();
    if (!name) {
      setCategoryError("请输入分类名称。");
      return;
    }
    const sortOrder = values.sortOrder ?? 0;
    const editing = editingCategory;
    const key = `${editing?.id ?? "new"}|${name}|${sortOrder}|${values.active ?? true}`;
    const requestId =
      !editing && pendingCategory.current?.key === key
        ? pendingCategory.current.requestId
        : newRequestId();
    if (!editing) pendingCategory.current = { key, requestId };
    setCategoryBusy(true);
    setCategoryError("");
    try {
      const response = await sendJson(
        editing
          ? `/api/organization/document-categories/${editing.id}`
          : `/api/organization/document-categories?schoolId=${activeSchoolId}`,
        editing ? "PUT" : "POST",
        editing
          ? {
              expectedVersion: editing.version,
              name,
              sortOrder,
              active: values.active ?? editing.active,
            }
          : { requestId, name, sortOrder },
      );
      if (!response.ok) {
        if (!editing && response.status < 500 && response.status !== 408)
          pendingCategory.current = null;
        const failure = await failureFrom(response);
        setCategoryError(errorText(failure.code));
        return;
      }
      pendingCategory.current = null;
      setCategoryOpen(false);
      message.success(editing ? "分类已更新。" : "分类已创建。");
      await load();
    } catch (failure) {
      setCategoryError(
        describeFailure(
          failure,
          "提交结果尚未确认，可重试同一请求。",
          onUnauthorized,
        ),
      );
    } finally {
      setCategoryBusy(false);
    }
  }

  function openCreateDocument() {
    setEditingDocument(undefined);
    setDocumentError("");
    documentForm.resetFields();
    documentForm.setFieldsValue({
      visibility: "SCHOOL",
      categoryId: categoryFilter,
    });
    setDocumentOpen(true);
  }

  function openEditDocument(document: DocumentView) {
    setEditingDocument(document);
    setDocumentError("");
    documentForm.setFieldsValue({
      title: document.title,
      description: document.description,
      categoryId: document.categoryId,
      visibility: document.visibility,
      campusId: document.campusId ?? undefined,
    });
    setDocumentOpen(true);
  }

  async function saveDocument(values: DocumentForm) {
    if (documentBusy) return;
    const title = values.title.trim();
    if (!title) {
      setDocumentError("请输入文档标题。");
      return;
    }
    if (values.visibility === "CAMPUS" && !values.campusId) {
      setDocumentError("选择“指定校区”时必须指定校区。");
      return;
    }
    const body = {
      title,
      description: (values.description ?? "").trim(),
      categoryId: values.categoryId,
      visibility: values.visibility,
      campusId: values.visibility === "CAMPUS" ? values.campusId : null,
    };
    const editing = editingDocument;
    const key = `${editing?.id ?? "new"}|${JSON.stringify(body)}`;
    const requestId =
      !editing && pendingDocument.current?.key === key
        ? pendingDocument.current.requestId
        : newRequestId();
    if (!editing) pendingDocument.current = { key, requestId };
    setDocumentBusy(true);
    setDocumentError("");
    try {
      const response = await sendJson(
        editing
          ? `/api/organization/documents/${editing.id}`
          : `/api/organization/documents?schoolId=${activeSchoolId}`,
        editing ? "PUT" : "POST",
        editing
          ? { ...body, expectedVersion: editing.version }
          : { ...body, requestId },
      );
      if (!response.ok) {
        if (!editing && response.status < 500 && response.status !== 408)
          pendingDocument.current = null;
        const failure = await failureFrom(response);
        setDocumentError(errorText(failure.code));
        return;
      }
      pendingDocument.current = null;
      setDocumentOpen(false);
      message.success(editing ? "文档已更新。" : "文档已创建为草稿。");
      await load();
    } catch (failure) {
      setDocumentError(
        describeFailure(
          failure,
          "提交结果尚未确认，可重试同一请求。",
          onUnauthorized,
        ),
      );
    } finally {
      setDocumentBusy(false);
    }
  }

  function chooseFile(file?: File) {
    setUploadError("");
    if (!file) {
      setUploadFile(undefined);
      return;
    }
    if (file.size < 1 || file.size > 5 * 1024 * 1024) {
      setUploadError("单个文件必须在 1 字节到 5 MB 之间。");
      setUploadFile(undefined);
      return;
    }
    setUploadFile(file);
  }

  async function uploadVersion() {
    if (!uploadTarget || !uploadFile || uploadBusy) return;
    const key = `${uploadTarget.id}|${uploadFile.name}|${uploadFile.size}`;
    const requestId =
      pendingUpload.current?.key === key
        ? pendingUpload.current.requestId
        : newRequestId();
    pendingUpload.current = { key, requestId };
    setUploadBusy(true);
    setUploadError("");
    try {
      const token = await csrf();
      const form = new FormData();
      form.set("requestId", requestId);
      form.set("file", uploadFile);
      const response = await fetch(
        `/api/organization/documents/${uploadTarget.id}/versions`,
        {
          method: "POST",
          credentials: "same-origin",
          headers: { [token.headerName!]: token.token! },
          body: form,
        },
      );
      if (!response.ok) {
        if (response.status < 500 && response.status !== 408)
          pendingUpload.current = null;
        const failure = await failureFrom(response);
        setUploadError(errorText(failure.code));
        return;
      }
      pendingUpload.current = null;
      setUploadTarget(undefined);
      setUploadFile(undefined);
      message.success("新版本已上传，历史版本仍保留。");
      await load();
    } catch (failure) {
      setUploadError(
        describeFailure(
          failure,
          "上传结果尚未确认，可用同一文件重试。",
          onUnauthorized,
        ),
      );
    } finally {
      setUploadBusy(false);
    }
  }

  async function download(documentId: string, versionId: string, name: string) {
    try {
      const response = await fetch(
        `/api/organization/documents/${documentId}/versions/${versionId}/download`,
        { credentials: "same-origin" },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        const failure = await failureFrom(response);
        message.error(
          failure.code === "ACCESS_DENIED"
            ? "文档未发布或已归档，仅维护者可下载。"
            : errorText(failure.code),
        );
        return;
      }
      saveBlob(await response.blob(), name);
    } catch {
      message.error("下载失败，请检查网络后重试。");
    }
  }

  function confirmStatus(
    document: DocumentView,
    target: "PUBLISHED" | "ARCHIVED",
  ) {
    const publishing = target === "PUBLISHED";
    modal.confirm({
      title: `${publishing ? "发布" : "归档"}文档“${document.title}”`,
      content: publishing ? (
        <p>
          发布后同校人员即可查看并下载当前版本；已上传的历史版本保留，但只有当前版本是默认下载项。
        </p>
      ) : (
        <p>
          归档后普通查看者不再看到该文档，历史版本与审计记录保留；归档是终态，不能恢复为草稿。
        </p>
      ),
      okText: publishing ? "确认发布" : "确认归档",
      okButtonProps: { danger: !publishing },
      cancelText: "取消",
      onOk: async () => {
        const key = `${target}|${document.id}`;
        const requestId =
          pendingStatus.current?.key === key
            ? pendingStatus.current.requestId
            : newRequestId();
        pendingStatus.current = { key, requestId };
        try {
          const response = await sendJson(
            `/api/organization/documents/${document.id}/${publishing ? "publish" : "archive"}`,
            "POST",
            { requestId },
          );
          if (!response.ok) {
            if (response.status < 500 && response.status !== 408)
              pendingStatus.current = null;
            const failure = await failureFrom(response);
            message.error(errorText(failure.code));
            throw new Error(failure.code);
          }
          pendingStatus.current = null;
          message.success(publishing ? "文档已发布。" : "文档已归档。");
          await load();
        } catch (failure) {
          if (failure instanceof Error && failure.message === "CANCELED")
            throw failure;
          message.error(
            describeFailure(
              failure,
              "状态变更结果尚未确认，请刷新后核对。",
              onUnauthorized,
            ),
          );
          throw failure;
        }
      },
    });
  }

  if (!permissions) return <PageState title="共享文档库" loading />;
  if (!canRead)
    return (
      <PageState
        title="共享文档库"
        description="分校存放制度、表格与培训资料，供本机构人员查阅下载。"
        stateTitle="没有查看共享文档的权限"
        stateHint="请联系机构管理员分配“共享文档查看”权限。"
      />
    );
  if (!globalSchool && schools.isPending)
    return <PageState title="共享文档库" loading />;
  if (!globalSchool && schools.error)
    return (
      <PageState
        title="共享文档库"
        stateTitle="学校列表加载失败"
        stateHint={schools.error.message}
        action={<Button onClick={() => void schools.refetch()}>重试</Button>}
      />
    );
  if (!activeSchoolId)
    return (
      <PageState
        title="共享文档库"
        description="分校存放制度、表格与培训资料，供本机构人员查阅下载。"
        stateTitle={
          schoolId ? "当前学校不在文档查看范围内" : "当前账号没有可访问的学校"
        }
        stateHint="共享文档按学校隔离；请先确认账号的学校范围。"
      />
    );

  const categoryOptions = categories
    .filter((category) => category.active)
    .map((category) => ({ value: category.id, label: category.name }));

  return (
    <Page>
      <PageHeader
        title="共享文档库"
        description={`${activeSchool?.label ?? "当前学校"}的制度、表格与培训资料。文档按分类归档，保留历史版本。`}
        actions={
          canMaintain ? (
            <Button type="primary" onClick={openCreateDocument}>
              新建文档
            </Button>
          ) : undefined
        }
      />
      <Toolbar>
        <Space wrap>
          {!globalSchool && (
            <Select
              aria-label="选择学校"
              value={activeSchoolId}
              onChange={(value) => {
                setSchoolId(value);
                setCategoryFilter(undefined);
              }}
              style={{ minWidth: 220 }}
              options={schoolOptions}
            />
          )}
          <Select
            aria-label="文档状态"
            allowClear
            placeholder="全部状态"
            value={statusFilter}
            onChange={setStatusFilter}
            style={{ width: 150 }}
            options={[
              { value: "DRAFT", label: "草稿" },
              { value: "PUBLISHED", label: "已发布" },
              { value: "ARCHIVED", label: "已归档" },
            ]}
          />
          <Button onClick={() => void load()} loading={loading}>
            刷新
          </Button>
        </Space>
      </Toolbar>
      <div className={styles.layout}>
        <Panel
          ariaLabel="文档分类"
          head="文档分类"
          headEnd={
            canMaintain ? (
              <Button size="small" onClick={openCreateCategory}>
                新建分类
              </Button>
            ) : undefined
          }
        >
          <div className={styles.categoryList}>
            <button
              type="button"
              className={
                categoryFilter ? styles.category : styles.categoryActive
              }
              onClick={() => setCategoryFilter(undefined)}
            >
              全部分类
            </button>
            {categories.map((category) => (
              <div key={category.id} className={styles.categoryRow}>
                <button
                  type="button"
                  className={
                    categoryFilter === category.id
                      ? styles.categoryActive
                      : styles.category
                  }
                  onClick={() => setCategoryFilter(category.id)}
                >
                  {category.name}
                  {category.active ? null : (
                    <span className={styles.inactive}>（已停用）</span>
                  )}
                </button>
                {canMaintain ? (
                  <Button
                    size="small"
                    type="text"
                    onClick={() => openEditCategory(category)}
                  >
                    编辑
                  </Button>
                ) : null}
              </div>
            ))}
            {!error && !loading && categories.length === 0 ? (
              <p className={styles.hint}>
                {canMaintain
                  ? "还没有分类，请先新建分类。"
                  : "暂无可查看的分类。"}
              </p>
            ) : null}
          </div>
        </Panel>
        <Panel
          ariaLabel="文档列表"
          head={error || loading ? "文档" : `文档（${documents.length}）`}
        >
          {error ? (
            <Alert
              type="error"
              showIcon
              title="文档列表暂不可用"
              description={error}
              action={
                <Button size="small" onClick={() => void load()}>
                  重试
                </Button>
              }
              style={{ marginBottom: 12 }}
            />
          ) : (
            <Table<DocumentView>
              rowKey="id"
              loading={loading}
              dataSource={documents}
              pagination={{ pageSize: 10, hideOnSinglePage: true }}
              locale={{
                emptyText: canMaintain
                  ? "这个范围内还没有文档；可以新建草稿或调整筛选。"
                  : "当前没有已发布的文档。",
              }}
              scroll={{ x: 980 }}
              columns={[
                {
                  title: "标题",
                  dataIndex: "title",
                  width: 260,
                  render: (title: string, document) => (
                    <Space orientation="vertical" size={0}>
                      <Typography.Text strong>{title}</Typography.Text>
                      {document.description ? (
                        <Typography.Text type="secondary">
                          {document.description}
                        </Typography.Text>
                      ) : null}
                    </Space>
                  ),
                },
                {
                  title: "分类",
                  dataIndex: "categoryName",
                  width: 120,
                  render: (name?: string) => name ?? "—",
                },
                {
                  title: "可见范围",
                  width: 160,
                  render: (_: unknown, document) =>
                    document.visibility === "CAMPUS"
                      ? `指定校区 · ${document.campusName ?? "—"}`
                      : "全校",
                },
                {
                  title: "状态",
                  dataIndex: "status",
                  width: 100,
                  render: (status: DocumentView["status"]) => (
                    <StatusTag tone={STATUS_TONE[status]}>
                      {STATUS_LABEL[status]}
                    </StatusTag>
                  ),
                },
                {
                  title: "当前版本",
                  width: 190,
                  render: (_: unknown, document) =>
                    document.currentVersionId ? (
                      <Space orientation="vertical" size={0}>
                        <Typography.Text>
                          v{document.currentVersionNo} ·{" "}
                          {document.currentVersionName}
                        </Typography.Text>
                        <Typography.Text type="secondary">
                          {formatSize(document.currentVersionSize)}
                        </Typography.Text>
                      </Space>
                    ) : (
                      "还没有版本"
                    ),
                },
                {
                  title: "版本数",
                  dataIndex: "versionCount",
                  width: 80,
                },
                {
                  title: "更新时间",
                  dataIndex: "updatedAt",
                  width: 160,
                  render: (value: string) => formatTime(value),
                },
                {
                  title: "操作",
                  key: "actions",
                  width: 280,
                  render: (_: unknown, document) => (
                    <Space wrap>
                      {document.currentVersionId ? (
                        <Button
                          size="small"
                          disabled={
                            document.status !== "PUBLISHED" && !canMaintain
                          }
                          onClick={() =>
                            void download(
                              document.id,
                              document.currentVersionId as string,
                              document.currentVersionName ?? document.title,
                            )
                          }
                        >
                          下载
                        </Button>
                      ) : null}
                      <Button
                        size="small"
                        onClick={() => setVersionTarget(document)}
                      >
                        版本
                      </Button>
                      {canMaintain && document.status !== "ARCHIVED" ? (
                        <Button
                          size="small"
                          onClick={() => {
                            setUploadTarget(document);
                            setUploadFile(undefined);
                            setUploadError("");
                          }}
                        >
                          上传新版本
                        </Button>
                      ) : null}
                      {canMaintain && document.status !== "ARCHIVED" ? (
                        <Button
                          size="small"
                          onClick={() => openEditDocument(document)}
                        >
                          编辑
                        </Button>
                      ) : null}
                      {canMaintain && document.status === "DRAFT" ? (
                        <Button
                          size="small"
                          type="primary"
                          onClick={() => confirmStatus(document, "PUBLISHED")}
                        >
                          发布
                        </Button>
                      ) : null}
                      {canMaintain && document.status === "PUBLISHED" ? (
                        <Button
                          size="small"
                          danger
                          onClick={() => confirmStatus(document, "ARCHIVED")}
                        >
                          归档
                        </Button>
                      ) : null}
                    </Space>
                  ),
                },
              ]}
            />
          )}
        </Panel>
      </div>

      <Modal
        title={editingCategory ? "编辑分类" : "新建分类"}
        open={categoryOpen}
        okText="保存"
        cancelText="取消"
        confirmLoading={categoryBusy}
        onOk={() => categoryForm.submit()}
        onCancel={() => setCategoryOpen(false)}
      >
        <Form
          form={categoryForm}
          layout="vertical"
          onFinish={(values) => void saveCategory(values)}
        >
          <Form.Item
            label="分类名称"
            name="name"
            rules={[{ required: true, message: "请输入分类名称。" }]}
          >
            <Input maxLength={100} placeholder="例如 制度汇编" />
          </Form.Item>
          <Form.Item label="排序" name="sortOrder" tooltip="数字越小越靠前">
            <InputNumber
              min={0}
              max={10000}
              precision={0}
              style={{ width: "100%" }}
            />
          </Form.Item>
          {editingCategory ? (
            <Form.Item
              label="启用"
              name="active"
              valuePropName="checked"
              extra="停用后不能把新文档归入该分类；已有文档与历史版本保留。"
            >
              <Switch />
            </Form.Item>
          ) : null}
          {categoryError ? (
            <Alert type="error" showIcon title={categoryError} />
          ) : null}
        </Form>
      </Modal>

      <Modal
        title={editingDocument ? "编辑文档" : "新建文档"}
        open={documentOpen}
        width={640}
        okText="保存"
        cancelText="取消"
        confirmLoading={documentBusy}
        onOk={() => documentForm.submit()}
        onCancel={() => setDocumentOpen(false)}
      >
        <Form
          form={documentForm}
          layout="vertical"
          onFinish={(values) => void saveDocument(values)}
        >
          <Form.Item
            label="标题"
            name="title"
            rules={[{ required: true, message: "请输入文档标题。" }]}
          >
            <Input maxLength={200} placeholder="例如 员工手册（2026 版）" />
          </Form.Item>
          <Form.Item label="说明" name="description">
            <Input.TextArea rows={3} maxLength={2000} />
          </Form.Item>
          <Form.Item
            label="分类"
            name="categoryId"
            rules={[{ required: true, message: "请选择分类。" }]}
          >
            <Select
              placeholder="选择分类"
              options={categoryOptions}
              notFoundContent="还没有启用的分类"
            />
          </Form.Item>
          <Form.Item
            label="可见范围"
            name="visibility"
            rules={[{ required: true, message: "请选择可见范围。" }]}
            extra="“指定校区”当前按同校可见处理，校区仅作归档标注。"
          >
            <Select
              options={[
                { value: "SCHOOL", label: "全校" },
                { value: "CAMPUS", label: "指定校区" },
              ]}
            />
          </Form.Item>
          {visibility === "CAMPUS" ? (
            <Form.Item
              label="校区"
              name="campusId"
              rules={[{ required: true, message: "请选择校区。" }]}
            >
              <Select
                placeholder="选择校区"
                options={campusOptions}
                notFoundContent="该学校还没有可用校区"
              />
            </Form.Item>
          ) : null}
          {documentError ? (
            <Alert type="error" showIcon title={documentError} />
          ) : null}
        </Form>
      </Modal>

      <Modal
        title={`上传新版本：${uploadTarget?.title ?? ""}`}
        open={!!uploadTarget}
        okText="上传"
        cancelText="取消"
        confirmLoading={uploadBusy}
        onOk={() => void uploadVersion()}
        onCancel={() => setUploadTarget(undefined)}
      >
        <p className={styles.hint}>
          上传后立即成为当前版本，历史版本保留。单个文件最大 5 MB。
        </p>
        <Space wrap>
          <Button onClick={() => fileInput.current?.click()}>选择文件</Button>
          <Typography.Text>
            {uploadFile ? uploadFile.name : "尚未选择文件"}
          </Typography.Text>
        </Space>
        <input
          ref={fileInput}
          hidden
          type="file"
          aria-label="选择要上传的文档文件"
          onChange={(event) => {
            chooseFile(event.currentTarget.files?.[0]);
            event.currentTarget.value = "";
          }}
        />
        {uploadError ? (
          <Alert
            type="error"
            showIcon
            title={uploadError}
            style={{ marginTop: 12 }}
          />
        ) : null}
      </Modal>

      <Modal
        title={`版本历史：${versionTarget?.title ?? ""}`}
        open={!!versionTarget}
        footer={null}
        width={860}
        onCancel={() => setVersionTarget(undefined)}
      >
        <p className={styles.hint}>
          历史版本只读；下载会记录“谁在何时下载了哪个版本”。
        </p>
        {versionsError ? (
          <Alert
            type="error"
            showIcon
            title={versionsError}
            action={
              <Button onClick={() => void history.refetch()}>重试</Button>
            }
            style={{ marginBottom: 12 }}
          />
        ) : (
          <Table<VersionView>
            scroll={{ x: 760 }}
            rowKey="id"
            size="small"
            loading={versionsLoading}
            dataSource={versions}
            pagination={false}
            locale={{ emptyText: "还没有上传版本。" }}
            columns={[
              {
                title: "版本",
                width: 110,
                render: (_: unknown, version) => (
                  <Space size={4}>
                    <span>v{version.versionNo}</span>
                    {version.current ? (
                      <StatusTag tone="ok">当前</StatusTag>
                    ) : null}
                  </Space>
                ),
              },
              { title: "文件", dataIndex: "name" },
              { title: "类型", dataIndex: "contentType", width: 150 },
              {
                title: "大小",
                dataIndex: "size",
                width: 100,
                render: (size: number) => formatSize(size),
              },
              {
                title: "上传时间",
                dataIndex: "uploadedAt",
                width: 170,
                render: (value: string) => formatTime(value),
              },
              {
                title: "操作",
                width: 90,
                render: (_: unknown, version) => (
                  <Button
                    size="small"
                    disabled={
                      !versionTarget ||
                      (versionTarget.status !== "PUBLISHED" && !canMaintain)
                    }
                    onClick={() =>
                      versionTarget &&
                      void download(versionTarget.id, version.id, version.name)
                    }
                  >
                    下载
                  </Button>
                ),
              },
            ]}
          />
        )}
      </Modal>
    </Page>
  );
}
