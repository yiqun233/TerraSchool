import { useSchoolId } from "../../app/school";
import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
  Descriptions,
  Drawer,
  Form,
  Input,
  InputNumber,
  Modal,
  Radio,
  Select,
  Space,
  Switch,
  Table,
  Tabs,
  Tag,
  Typography,
} from "antd";
import type { ColumnsType } from "antd/es/table";
import { api, csrf, SessionExpired } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StatStrip,
  StateBlock,
  StatusTag,
  TableFooter,
} from "../../shared/ui/Page";
import { newRequestId } from "../../shared/ids";
import { PersistentCsvExportButton } from "../shared/PersistentCsvExportButton";
import { StudentPortalPanel } from "./StudentPortalPanel";
import { StudentFollowupPanel } from "./StudentFollowupPanel";
import { InterviewPanel } from "../service-records/InterviewPanel";
import { RenewalPanel } from "../service-records/RenewalPanel";

type StudentProfile = components["schemas"]["StudentProfile"];
type StudentFormField = {
  key: string;
  label: string;
  visible: boolean;
  required: boolean;
};
type StudentFormPolicyView = {
  schoolId: string | null;
  version: number;
  tenantVersion: number;
  schoolOverride: boolean;
  canManageTenantDefaults: boolean;
  fields: StudentFormField[];
};
type StudentSummary = components["schemas"]["StudentSummary"];
type ListPreferenceColumn = {
  key: string;
  visible: boolean;
  order: number;
  width: number;
};
type ListPreference = {
  columns: ListPreferenceColumn[];
  sort: { field: string; direction: string };
  filters: Record<string, string>;
};
type ListPreferenceRole = {
  id: string;
  name: string;
  version: number;
  preferenceVersion: number;
  preference: ListPreference | null;
};
type ListPreferenceView = {
  viewKey: string;
  defaults: ListPreference;
  effective: ListPreference;
  personal: ListPreference | null;
  personalOverride: boolean;
  personalVersion: number;
  selectedRoleId: string | null;
  roleDefault: ListPreference | null;
  roleVersion: number;
  columns: {
    key: string;
    label: string;
    defaultVisible: boolean;
    defaultWidth: number;
  }[];
  assignedRoles: ListPreferenceRole[];
  manageableRoles: ListPreferenceRole[];
  canManageRoleDefaults: boolean;
};
type StudentMergeHistory = components["schemas"]["StudentMergeHistory"];
type CreateStudent = components["schemas"]["CreateStudent"];
// 学员编号是否手填由管理员开关决定；后端字段尚未进入生成契约，用本地交叉类型补齐。
type CreateStudentBody = CreateStudent & { studentNo?: string };
type DuplicateHint = components["schemas"]["DuplicateHint"];
type EmployeeAssignmentOption =
  components["schemas"]["EmployeeAssignmentOption"];
const SEX_LABEL: Record<string, string> = {
  MALE: "男",
  FEMALE: "女",
  UNKNOWN: "未填写",
};
const RELATION_LABEL: Record<string, string> = {
  FATHER: "父亲",
  MOTHER: "母亲",
  GUARDIAN: "监护人",
  OTHER: "其他",
};
const REVIEW_LABEL: Record<string, string> = {
  PENDING: "待审核",
  APPROVED: "已通过",
  INVALID: "已驳回",
};
const STUDENT_COLUMN_LABELS: Record<string, string> = {
  student: "学员",
  sex: "性别",
  phone: "电话",
  school: "归属学校",
  owner: "负责人",
  contacts: "联系人",
  status: "状态",
};

function studentColumns(
  preference: ListPreference | undefined,
  canReadSensitive: boolean,
  canReview: boolean,
  onOpen: (id: string | null) => void,
  onReview: (row: StudentSummary) => void,
): ColumnsType<StudentSummary> {
  const columns: Record<string, ColumnsType<StudentSummary>[number]> = {
    student: {
      title: "学员",
      dataIndex: "name",
      render: (name: string, row) => (
        <div>
          <div>{name}</div>
          <div
            style={{
              color: "var(--ts-ink-4)",
              fontSize: 11.5,
              fontVariantNumeric: "tabular-nums",
            }}
          >
            {row.studentNo}
          </div>
        </div>
      ),
    },
    sex: {
      title: "性别",
      dataIndex: "sex",
      render: (sex: string) => SEX_LABEL[sex] ?? sex,
    },
    phone: { title: "电话", dataIndex: "phone" },
    school: { title: "归属学校", dataIndex: "schoolName" },
    owner: {
      title: "负责人",
      dataIndex: "ownerAccountId",
      render: (owner: string | null) => (owner ? "已分派" : "未分派"),
    },
    contacts: { title: "联系人", dataIndex: "contactCount" },
    status: {
      title: "状态",
      dataIndex: "status",
      render: (value: string) =>
        value === "ACTIVE" ? (
          <StatusTag tone="ok">在读</StatusTag>
        ) : (
          <StatusTag tone="neutral">停用</StatusTag>
        ),
    },
  };
  const configured = [...(preference?.columns ?? [])]
    .filter(
      (column) =>
        column.visible &&
        Boolean(columns[column.key]) &&
        (column.key !== "phone" || canReadSensitive),
    )
    .sort((left, right) => left.order - right.order)
    .map((column) => ({
      ...columns[column.key],
      key: column.key,
      width: column.width,
    }));
  return [
    ...configured,
    {
      title: "审核状态",
      key: "review",
      width: 100,
      render: (_: unknown, row: StudentSummary) => (
        <StatusTag
          tone={
            row.reviewStatus === "APPROVED"
              ? "ok"
              : row.reviewStatus === "INVALID"
                ? "danger"
                : "neutral"
          }
        >
          {REVIEW_LABEL[row.reviewStatus ?? ""] ?? row.reviewStatus ?? "—"}
        </StatusTag>
      ),
    },
    {
      title: "操作",
      key: "actions",
      width: 140,
      fixed: "right",
      render: (_: unknown, row: StudentSummary) => (
        <Space size={0}>
          <Button
            type="link"
            size="small"
            onClick={(event) => {
              event.stopPropagation();
              onOpen(row.id ?? null);
            }}
          >
            详情
          </Button>
          {canReview ? (
            <Button
              type="link"
              size="small"
              onClick={(event) => {
                event.stopPropagation();
                onReview(row);
              }}
            >
              审核
            </Button>
          ) : null}
        </Space>
      ),
    },
  ];
}

function requiredProfileGaps(
  profile: StudentProfile,
  policy: StudentFormPolicyView,
) {
  const primary =
    profile.contacts?.find((contact) => contact.primary) ??
    profile.contacts?.[0];
  const masked = new Set(profile.maskedFields ?? []);
  const values: Record<string, string | null | undefined> = {
    nameEnglish: profile.nameEnglish,
    birthday: profile.birthday,
    certCode: profile.certCode,
    phone: profile.phone,
    email: profile.email,
    guardianName: primary?.name,
    guardianPhone: primary?.phone,
  };
  const maskKeys: Record<string, string> = {
    birthday: "STUDENT_BIRTHDAY",
    certCode: "STUDENT_CERT",
    phone: "STUDENT_PHONE",
    email: "STUDENT_EMAIL",
    guardianPhone: "CONTACT_PHONE",
  };
  return {
    missing: policy.fields.filter(
      (field) => field.required && !values[field.key]?.trim(),
    ),
    masked: policy.fields.filter(
      (field) =>
        field.required &&
        Boolean(values[field.key]?.trim()) &&
        masked.has(maskKeys[field.key] ?? ""),
    ),
  };
}

function requiredGapsField(key: string, fields: StudentFormField[]) {
  return fields.some((field) => field.key === key && field.required);
}

/**
 * 学员与家长档案工作区。
 *
 * 敏感字段由服务端脱敏后返回，页面只提示“当前为脱敏值”，不做二次还原；
 * 重复档案只提示核验；人工合并需显式选择主档，服务端拦截已有业务事实的源档。
 */
export function StudentDirectory({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [page, setPage] = useState(0);
  const [sortField, setSortField] = useState("studentNo");
  const [sortDirection, setSortDirection] = useState("ASC");
  const [listPreferenceOpen, setListPreferenceOpen] = useState(false);
  const [listPreferenceDraft, setListPreferenceDraft] =
    useState<ListPreference>();
  const [selectedRoleId, setSelectedRoleId] = useState<string>();
  const [roleDefaultTargetId, setRoleDefaultTargetId] = useState<string>();
  const [preferenceReady, setPreferenceReady] = useState(false);
  const preferenceInitialized = useRef(false);
  const [selectedStudentIds, setSelectedStudentIds] = useState<string[]>([]);
  // 导出按学校范围进行：取当前账号第一所可读学校。
  const [search, setSearch] = useState("");
  const [keyword, setKeyword] = useState("");
  const [status, setStatus] = useState("");
  const [reviewStatus, setReviewStatus] = useState("");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [reviewTarget, setReviewTarget] = useState<StudentSummary | null>(null);
  useEffect(() => setSelectedStudentIds([]), [schoolId]);
  const [detailId, setDetailId] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const [formPolicyOpen, setFormPolicyOpen] = useState(false);
  const [error, setError] = useState("");
  const [preferenceBusy, setPreferenceBusy] = useState(false);
  const [listPreferenceMessage, setListPreferenceMessage] = useState("");
  const [hint, setHint] = useState<DuplicateHint[]>([]);

  const capabilities = useQuery({
    queryKey: ["archive-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/archive/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取学员档案权限");
      return data;
    },
  });
  const listPreferences = useQuery({
    queryKey: ["list-view-preferences", "archive.students"],
    enabled: !!capabilities.data?.canRead,
    queryFn: async ({ signal }) => {
      const response = await fetch(
        "/api/list-view-preferences/archive.students",
        { credentials: "same-origin", signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取学员列表显示偏好");
      return (await response.json()) as ListPreferenceView;
    },
  });
  // 导出按学校范围进行：优先跟随列表的“归属学校”筛选；未选或该校不可导出时退回第一所可导出学校。
  // 之前固定取第一所，筛到 B 校后点导出会静默导出 A 校数据。
  const exportableSchools = capabilities.data?.exportableSchools ?? [];
  const exportSchool =
    schoolId && exportableSchools.some((item) => item.id === schoolId)
      ? schoolId
      : schoolId
        ? undefined
        : exportableSchools[0]?.id;
  const students = useQuery({
    queryKey: [
      "archive-students",
      page,
      keyword,
      status,
      reviewStatus,
      schoolId,
      sortField,
      sortDirection,
    ],
    enabled: !!capabilities.data?.canRead && preferenceReady,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/archive/students", {
        params: {
          query: {
            page,
            size: 20,
            search: keyword,
            status,
            reviewStatus,
            schoolId,
            sort: sortField,
            direction: sortDirection,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取学员档案，请核对当前权限");
      return data;
    },
  });
  // 计数与列表使用同一学校范围和检索词，但不按状态过滤，供标签页显示。
  const counts = useQuery({
    queryKey: ["archive-student-counts", keyword, schoolId],
    enabled: !!capabilities.data?.canRead,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/archive/students/counts", {
        params: { query: { search: keyword, schoolId } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取学员计数");
      return data;
    },
  });
  const readableSchools = capabilities.data?.readableSchools ?? [];

  useEffect(() => {
    if (!capabilities.data && !capabilities.isError) return;
    const view = listPreferences.data;
    if (preferenceInitialized.current) return;
    if (!view) {
      if (listPreferences.isError) {
        preferenceInitialized.current = true;
        setPreferenceReady(true);
        setError("列表偏好读取失败，当前先使用默认列表设置。");
      }
      return;
    }
    preferenceInitialized.current = true;
    const filters = view.effective.filters ?? {};
    const preferredSchool = filters.schoolId;
    setStatus(filters.status ?? "");
    if (!schoolId)
      setSchoolId(
        preferredSchool &&
          (capabilities.data?.readableSchools ?? []).some(
            (school) => school.id === preferredSchool,
          )
          ? preferredSchool
          : undefined,
      );
    setSortField(view.effective.sort.field);
    setSortDirection(view.effective.sort.direction);
    setSelectedRoleId(view.selectedRoleId ?? undefined);
    setRoleDefaultTargetId(
      view.manageableRoles[0]?.id ?? view.assignedRoles[0]?.id,
    );
    setPreferenceReady(true);
  }, [
    listPreferences.data,
    listPreferences.isError,
    capabilities.data,
    capabilities.isError,
  ]);

  const beginListPreferenceEdit = () => {
    const view = listPreferences.data;
    if (!view) return;
    setListPreferenceDraft({
      ...view.effective,
      columns: view.effective.columns.map((column) => ({ ...column })),
      sort: { ...view.effective.sort },
      filters: {
        ...view.effective.filters,
        status,
        schoolId: schoolId ?? "",
      },
    });
    setSelectedRoleId(view.selectedRoleId ?? undefined);
    setRoleDefaultTargetId(
      view.selectedRoleId ??
        view.manageableRoles[0]?.id ??
        view.assignedRoles[0]?.id,
    );
    setListPreferenceOpen(true);
  };

  const applyListPreferenceView = (view: ListPreferenceView) => {
    queryClient.setQueryData(
      ["list-view-preferences", "archive.students"],
      view,
    );
    setSelectedRoleId(view.selectedRoleId ?? undefined);
    setSortField(view.effective.sort.field);
    setSortDirection(view.effective.sort.direction);
    setStatus(view.effective.filters.status ?? "");
    const preferredSchool = view.effective.filters.schoolId;
    if (!schoolId)
      setSchoolId(
        preferredSchool &&
          readableSchools.some((school) => school.id === preferredSchool)
          ? preferredSchool
          : undefined,
      );
    setPage(0);
  };

  const submitListPreference = async (
    path: string,
    method: "PUT" | "POST",
    body: object,
    successMessage: string,
  ) => {
    if (preferenceBusy) return;
    setPreferenceBusy(true);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch(path, {
        method,
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify(body),
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 409)
        throw new Error("偏好已被其他页面更新，请关闭设置后重新打开。");
      if (!response.ok) throw new Error("保存列表偏好失败");
      const view = (await response.json()) as ListPreferenceView;
      applyListPreferenceView(view);
      setError("");
      setListPreferenceMessage(successMessage);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "保存列表偏好失败");
    } finally {
      setPreferenceBusy(false);
    }
  };

  if (capabilities.error)
    return <Alert title={capabilities.error.message} type="error" />;
  if (capabilities.isPending) return <p role="status">正在读取学员档案权限…</p>;
  if (!capabilities.data?.canRead)
    return <Alert title="账号当前无学员档案读取权限" type="error" />;

  const updateListPreferenceColumn = (
    key: string,
    change: Partial<ListPreferenceColumn>,
  ) => {
    setListPreferenceDraft((current) =>
      current
        ? {
            ...current,
            columns: current.columns.map((column) =>
              column.key === key ? { ...column, ...change } : column,
            ),
          }
        : current,
    );
  };

  const moveListPreferenceColumn = (key: string, step: -1 | 1) => {
    setListPreferenceDraft((current) => {
      if (!current) return current;
      const columns = [...current.columns].sort(
        (left, right) => left.order - right.order,
      );
      const index = columns.findIndex((column) => column.key === key);
      const target = index + step;
      if (index < 0 || target < 0 || target >= columns.length) return current;
      [columns[index], columns[target]] = [columns[target], columns[index]];
      return {
        ...current,
        columns: columns.map((column, order) => ({ ...column, order })),
      };
    });
  };

  const savePersonalListPreference = () => {
    const view = listPreferences.data;
    if (!view || !listPreferenceDraft) return;
    void submitListPreference(
      "/api/list-view-preferences/archive.students/personal",
      "PUT",
      {
        expectedVersion: view.personalVersion,
        selectedRoleId: selectedRoleId ?? null,
        preference: {
          ...listPreferenceDraft,
          filters: {
            ...listPreferenceDraft.filters,
            status,
            schoolId: schoolId ?? "",
          },
        },
      },
      "个人列表偏好已保存。",
    );
  };

  const resetPersonalListPreference = () => {
    const view = listPreferences.data;
    if (!view) return;
    void submitListPreference(
      "/api/list-view-preferences/archive.students/personal/reset",
      "POST",
      {
        expectedVersion: view.personalVersion,
        selectedRoleId: selectedRoleId ?? null,
      },
      "已恢复所选岗位默认偏好。",
    );
  };

  const saveRoleListPreference = () => {
    const view = listPreferences.data;
    const role = [
      ...(view?.manageableRoles ?? []),
      ...(view?.assignedRoles ?? []),
    ].find((item) => item.id === roleDefaultTargetId);
    if (!view || !role || !listPreferenceDraft) return;
    void submitListPreference(
      `/api/list-view-preferences/archive.students/roles/${encodeURIComponent(role.id)}`,
      "PUT",
      {
        expectedVersion: role.preferenceVersion,
        preference: {
          ...listPreferenceDraft,
          filters: {
            ...listPreferenceDraft.filters,
            status,
            schoolId: schoolId ?? "",
          },
        },
      },
      `“${role.name}”岗位默认偏好已保存。`,
    );
  };

  const filtered = !!keyword || !!status || !!reviewStatus || !!schoolId;
  const summary = counts.data;
  const totalForPage = students.data?.total ?? 0;
  const preferenceColumns = [...(listPreferenceDraft?.columns ?? [])]
    .filter(
      (column) => column.key !== "phone" || capabilities.data.canReadSensitive,
    )
    .sort((left, right) => left.order - right.order);
  const preferenceRole = listPreferences.data?.manageableRoles.find(
    (role) => role.id === roleDefaultTargetId,
  );

  return (
    <Page>
      <PageHeader
        title="学员档案"
        description={
          summary
            ? `共 ${summary.total} 名学员，本月新增 ${summary.thisMonth}。敏感信息按权限显示。`
            : "按姓名、学员号或有权限的电话检索；敏感信息按权限显示。"
        }
        actions={
          <>
            {capabilities.data.canManageFormPolicy ? (
              <Button onClick={() => setFormPolicyOpen(true)}>
                建档字段规则
              </Button>
            ) : null}
            {capabilities.data.canRead ? (
              <Button
                disabled={!listPreferences.data}
                onClick={beginListPreferenceEdit}
              >
                列表设置
              </Button>
            ) : null}
            {capabilities.data.canMaintain ? (
              <Button
                type="primary"
                onClick={() => {
                  setError("");
                  setHint([]);
                  setCreating(true);
                }}
              >
                新增学员
              </Button>
            ) : null}
            <PersistentCsvExportButton
              exportType="STUDENT"
              schoolId={exportSchool}
              search={keyword}
              status={status}
              selectedStudentIds={selectedStudentIds}
              disabled={!capabilities.data.canExport}
            />
            <Button
              onClick={() => {
                void students.refetch();
                void counts.refetch();
              }}
              loading={students.isFetching}
            >
              刷新
            </Button>
          </>
        }
      />

      <StatStrip
        items={[
          {
            label: "学员总数",
            value: summary?.total ?? "—",
            detail: "未合并档案",
          },
          {
            label: "在读",
            value: summary?.active ?? "—",
            detail: "状态为在读",
          },
          {
            label: "停用",
            value: summary?.inactive ?? "—",
            detail: "档案保留，可恢复",
          },
          {
            label: "本月新增",
            value: summary?.thisMonth ?? "—",
            detail: "按建档时间",
          },
        ]}
      />

      {error ? <Alert title={error} type="error" showIcon /> : null}
      {listPreferenceMessage ? (
        <Alert
          type="success"
          showIcon
          title={listPreferenceMessage}
          closable
          onClose={() => setListPreferenceMessage("")}
        />
      ) : null}
      {hint.length ? (
        <Alert
          type="warning"
          showIcon
          title="发现可能重复的档案，请人工核验后再决定是否继续登记"
          description={
            <ul>
              {hint.map((item) => (
                <li key={item.studentId}>
                  {item.studentNo} {item.name}（
                  {item.reason === "SAME_NAME_AND_BIRTHDAY"
                    ? "姓名与出生日期相同"
                    : "姓名与电话相同"}
                  ）
                </li>
              ))}
            </ul>
          }
        />
      ) : null}
      <Panel
        ariaLabel="学员列表"
        head={
          <Tabs
            activeKey={status || "ALL"}
            onChange={(key) => {
              setStatus(key === "ALL" ? "" : key);
              setPage(0);
            }}
            items={[
              {
                key: "ALL",
                label: `全部${summary ? ` ${summary.total}` : ""}`,
              },
              {
                key: "ACTIVE",
                label: `在读${summary ? ` ${summary.active}` : ""}`,
              },
              {
                key: "INACTIVE",
                label: `停用${summary ? ` ${summary.inactive}` : ""}`,
              },
            ]}
          />
        }
        headEnd={
          <Space wrap>
            <Input.Search
              placeholder="按姓名、学员号或有权限的电话检索"
              allowClear
              value={search}
              enterButton="搜索"
              aria-label="搜索学员"
              style={{ width: 300, maxWidth: "100%" }}
              onChange={(event) => setSearch(event.target.value)}
              onSearch={(value) => {
                setPage(0);
                setKeyword(value.trim());
              }}
            />
            {!globalSchool && (
              <Select
                aria-label="归属学校"
                allowClear
                placeholder="全部学校"
                style={{ width: 160 }}
                value={schoolId}
                options={readableSchools.map((school) => ({
                  value: school.id,
                  label: school.name,
                }))}
                onChange={(value) => {
                  setSchoolId(value);
                  setPage(0);
                }}
              />
            )}
            <Select
              aria-label="审核状态"
              allowClear
              placeholder="全部审核状态"
              style={{ width: 150 }}
              value={reviewStatus || undefined}
              options={[
                { value: "PENDING", label: "待审核" },
                { value: "APPROVED", label: "已通过" },
                { value: "INVALID", label: "已驳回" },
              ]}
              onChange={(value) => {
                setReviewStatus(value ?? "");
                setPage(0);
              }}
            />
            <Button
              onClick={() => {
                setSearch("");
                setKeyword("");
                setStatus("");
                setReviewStatus("");
                setSchoolId(undefined);
                setPage(0);
              }}
            >
              重置
            </Button>
          </Space>
        }
        footer={
          <TableFooter
            total={totalForPage}
            page={page}
            pageSize={20}
            onChange={setPage}
            unit="名学员"
            noun="学员"
          />
        }
      >
        {students.isPending ? (
          <LoadingBlock>正在读取学员档案…</LoadingBlock>
        ) : students.error ? (
          <StateBlock
            title="学员档案加载失败"
            hint={students.error.message}
            action={
              <Button onClick={() => void students.refetch()}>重试</Button>
            }
          />
        ) : (students.data?.items ?? []).length === 0 ? (
          <StateBlock
            title={filtered ? "没有符合条件的学员" : "还没有学员档案"}
            hint={
              filtered
                ? "试试清空检索词、学校或状态筛选。"
                : "新建第一位学员后，这里会显示档案与在读状态。"
            }
            action={
              filtered ? (
                <Button
                  onClick={() => {
                    setSearch("");
                    setKeyword("");
                    setStatus("");
                    setReviewStatus("");
                    setSchoolId(undefined);
                    setPage(0);
                  }}
                >
                  清空筛选
                </Button>
              ) : capabilities.data.canMaintain ? (
                <Button
                  type="primary"
                  onClick={() => {
                    setError("");
                    setHint([]);
                    setCreating(true);
                  }}
                >
                  新增学员
                </Button>
              ) : undefined
            }
          />
        ) : (
          <Table<StudentSummary>
            rowKey="id"
            scroll={{ x: 820 }}
            dataSource={students.data?.items ?? []}
            rowSelection={{
              preserveSelectedRowKeys: true,
              selectedRowKeys: selectedStudentIds,
              onChange: (keys) =>
                setSelectedStudentIds(
                  keys.filter((key): key is string => typeof key === "string"),
                ),
            }}
            onRow={(row) => ({
              onClick: () => setDetailId(row.id ?? null),
              tabIndex: 0,
              className: "ts-row-clickable",
              "aria-label": `打开${row.name ?? "学员"}档案详情`,
              onKeyDown: (event) => {
                // 只有行本身获得焦点时才响应，避免行内按钮的回车触发两次。
                if (event.target !== event.currentTarget) return;
                if (event.key === "Enter" || event.key === " ") {
                  event.preventDefault();
                  setDetailId(row.id ?? null);
                }
              },
            })}
            columns={studentColumns(
              listPreferences.data?.effective,
              !!capabilities.data.canReadSensitive,
              !!capabilities.data.canReview,
              setDetailId,
              setReviewTarget,
            )}
            pagination={false}
          />
        )}
      </Panel>
      <Modal
        open={listPreferenceOpen}
        title="学员列表显示设置"
        width={680}
        onCancel={() => setListPreferenceOpen(false)}
        footer={
          <Space wrap>
            <Button
              disabled={
                !listPreferences.data?.personalOverride || preferenceBusy
              }
              onClick={resetPersonalListPreference}
            >
              恢复岗位默认
            </Button>
            {listPreferences.data?.canManageRoleDefaults ? (
              <Button
                disabled={!roleDefaultTargetId || preferenceBusy}
                onClick={saveRoleListPreference}
              >
                保存为岗位默认
              </Button>
            ) : null}
            <Button
              type="primary"
              loading={preferenceBusy}
              onClick={savePersonalListPreference}
            >
              保存个人偏好
            </Button>
          </Space>
        }
      >
        {listPreferenceDraft ? (
          <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
            <Alert
              type="info"
              showIcon
              title={
                listPreferences.data?.personalOverride
                  ? "当前个人偏好优先生效；恢复岗位默认后，个人偏好会保留在服务器上但暂不应用。"
                  : "当前使用所选岗位默认；保存个人偏好后，个人设置优先生效。"
              }
              description="保存时会记住当前状态和学校筛选，不保存临时搜索词。刷新或重新登录后仍会应用。"
            />
            <div>
              <Typography.Text strong>岗位默认来源</Typography.Text>
              <Select
                aria-label="列表默认岗位"
                allowClear
                placeholder="选择岗位默认；未选择时使用系统默认"
                style={{ width: "100%", marginTop: 6 }}
                value={selectedRoleId}
                options={(listPreferences.data?.assignedRoles ?? []).map(
                  (role) => ({ value: role.id, label: role.name }),
                )}
                onChange={(value) => setSelectedRoleId(value)}
              />
            </div>
            <div>
              <Typography.Text strong>列显示与顺序</Typography.Text>
              <Space
                orientation="vertical"
                style={{ width: "100%", marginTop: 8 }}
              >
                {preferenceColumns.map((column, index) => (
                  <Space key={column.key} wrap>
                    <Checkbox
                      checked={column.visible}
                      onChange={(event) =>
                        updateListPreferenceColumn(column.key, {
                          visible: event.target.checked,
                        })
                      }
                    >
                      {STUDENT_COLUMN_LABELS[column.key] ?? column.key}
                    </Checkbox>
                    <Button
                      size="small"
                      disabled={index === 0}
                      aria-label={`上移${STUDENT_COLUMN_LABELS[column.key]}`}
                      onClick={() => moveListPreferenceColumn(column.key, -1)}
                    >
                      上移
                    </Button>
                    <Button
                      size="small"
                      disabled={index === preferenceColumns.length - 1}
                      aria-label={`下移${STUDENT_COLUMN_LABELS[column.key]}`}
                      onClick={() => moveListPreferenceColumn(column.key, 1)}
                    >
                      下移
                    </Button>
                    <Typography.Text type="secondary">宽度</Typography.Text>
                    <InputNumber
                      aria-label={`${STUDENT_COLUMN_LABELS[column.key]}列宽`}
                      min={60}
                      max={1200}
                      value={column.width}
                      onChange={(value) =>
                        value !== null &&
                        updateListPreferenceColumn(column.key, { width: value })
                      }
                    />
                  </Space>
                ))}
                {!capabilities.data.canReadSensitive ? (
                  <Typography.Text type="secondary">
                    电话列因当前字段权限隐藏，原有偏好会保留。
                  </Typography.Text>
                ) : null}
                <Typography.Text type="secondary">
                  操作列固定显示，不能隐藏或调整位置。
                </Typography.Text>
              </Space>
            </div>
            <Space wrap>
              <Select
                aria-label="学员默认排序字段"
                value={listPreferenceDraft.sort.field}
                options={[
                  { value: "studentNo", label: "学员号" },
                  { value: "name", label: "姓名" },
                  { value: "status", label: "状态" },
                ]}
                onChange={(field) =>
                  setListPreferenceDraft((current) =>
                    current
                      ? { ...current, sort: { ...current.sort, field } }
                      : current,
                  )
                }
              />
              <Select
                aria-label="学员默认排序方向"
                value={listPreferenceDraft.sort.direction}
                options={[
                  { value: "ASC", label: "升序" },
                  { value: "DESC", label: "降序" },
                ]}
                onChange={(direction) =>
                  setListPreferenceDraft((current) =>
                    current
                      ? { ...current, sort: { ...current.sort, direction } }
                      : current,
                  )
                }
              />
              <Typography.Text type="secondary">
                当前状态和学校筛选会随偏好一起保存。
              </Typography.Text>
            </Space>
            {listPreferences.data?.canManageRoleDefaults ? (
              <div>
                <Typography.Text strong>岗位默认维护范围</Typography.Text>
                <Select
                  aria-label="要维护的岗位默认"
                  placeholder="选择可管理岗位"
                  style={{ width: "100%", marginTop: 6 }}
                  value={roleDefaultTargetId}
                  options={listPreferences.data.manageableRoles.map((role) => ({
                    value: role.id,
                    label: role.name,
                  }))}
                  onChange={(value) => setRoleDefaultTargetId(value)}
                />
                {preferenceRole?.preference ? (
                  <Typography.Text type="secondary">
                    该岗位已有默认设置，保存会按当前版本更新。
                  </Typography.Text>
                ) : null}
              </div>
            ) : null}
          </Space>
        ) : null}
      </Modal>
      {creating ? (
        <StudentCreator
          schools={(capabilities.data.maintainableSchools ?? []).filter(
            (s) => !schoolId || s.id === schoolId,
          )}
          onCancel={() => setCreating(false)}
          onUnauthorized={onUnauthorized}
          onCreated={(profile, duplicates) => {
            setCreating(false);
            setHint(duplicates);
            setPage(0);
            setKeyword("");
            setSearch("");
            setStatus("");
            setSchoolId(undefined);
            void students.refetch();
            void counts.refetch();
            if (profile?.id) setDetailId(profile.id);
          }}
        />
      ) : null}
      {formPolicyOpen ? (
        <StudentProfileFormPolicyManager
          maintainableSchools={capabilities.data.maintainableSchools ?? []}
          canManageTenantDefaults={
            capabilities.data.canManageTenantFormPolicy ?? false
          }
          onClose={() => setFormPolicyOpen(false)}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {reviewTarget ? (
        <StudentReviewDialog
          student={reviewTarget}
          onClose={() => setReviewTarget(null)}
          onReviewed={() => {
            setReviewTarget(null);
            void students.refetch();
            void counts.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {detailId ? (
        <StudentDetail
          id={detailId}
          canMaintain={!!capabilities.data.canMaintain}
          canAssign={!!capabilities.data.canAssign}
          onMerged={setDetailId}
          onClose={() => setDetailId(null)}
          onSaved={() => {
            void students.refetch();
            void counts.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}

/**
 * 新建学员；结果不确定时保留同一个 requestId 重试，换参数会被服务端拒绝。
 */
function StudentProfileFormPolicyManager({
  maintainableSchools,
  canManageTenantDefaults,
  onClose,
  onUnauthorized,
}: {
  maintainableSchools: components["schemas"]["StudentSchoolOption"][];
  canManageTenantDefaults: boolean;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const client = useQueryClient();
  const [scope, setScope] = useState<"TENANT" | "SCHOOL">(
    canManageTenantDefaults ? "TENANT" : "SCHOOL",
  );
  const [schoolId, setSchoolId] = useState(maintainableSchools[0]?.id);
  const [fields, setFields] = useState<StudentFormField[]>([]);
  const [error, setError] = useState("");
  const [saved, setSaved] = useState(false);
  const [busy, setBusy] = useState(false);
  const query = useQuery({
    queryKey: ["student-profile-form-policy-editor", scope, schoolId],
    enabled: scope === "TENANT" || Boolean(schoolId),
    retry: false,
    queryFn: async ({ signal }) => {
      const result =
        scope === "TENANT"
          ? await api.GET("/api/archive/student-profile-form/tenant-defaults", {
              signal,
            })
          : await api.GET("/api/archive/student-profile-form", {
              params: { query: { schoolId: schoolId! } },
              signal,
            });
      if (!result.response.ok || !result.data)
        throw new Error("无法读取学员建档字段规则");
      return result.data as StudentFormPolicyView;
    },
  });

  useEffect(() => setFields(query.data?.fields ?? []), [query.data]);

  async function save() {
    if (!query.data || (scope === "SCHOOL" && !schoolId) || busy) return;
    setBusy(true);
    setError("");
    setSaved(false);
    try {
      const token = await csrf();
      const result =
        scope === "TENANT"
          ? await api.PUT("/api/archive/student-profile-form/tenant-defaults", {
              body: { expectedVersion: query.data.version, fields },
              headers: { [token.headerName!]: token.token! },
            })
          : await api.PUT(
              "/api/archive/student-profile-form/schools/{schoolId}",
              {
                params: { path: { schoolId: schoolId! } },
                body: { expectedVersion: query.data.version, fields },
                headers: { [token.headerName!]: token.token! },
              },
            );
      if (result.response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!result.response.ok || !result.data)
        throw new Error(
          result.response.status === 409
            ? "规则已被其他管理员修改，请刷新后核对。"
            : "保存失败，请核对学校维护权限。",
        );
      setSaved(true);
      await client.invalidateQueries({
        queryKey: ["student-profile-form-policy-editor", scope, schoolId],
      });
      await client.invalidateQueries({
        queryKey: ["student-profile-form-policy", schoolId],
      });
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "保存失败，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function inherit() {
    if (!query.data || !schoolId || !query.data.schoolOverride || busy) return;
    setBusy(true);
    setError("");
    setSaved(false);
    try {
      const token = await csrf();
      const result = await api.POST(
        "/api/archive/student-profile-form/schools/{schoolId}/inherit",
        {
          params: { path: { schoolId } },
          body: { expectedVersion: query.data.version },
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (result.response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!result.response.ok || !result.data)
        throw new Error("恢复租户默认失败，请刷新规则后重试。");
      setSaved(true);
      await client.invalidateQueries({
        queryKey: ["student-profile-form-policy-editor", scope, schoolId],
      });
      await client.invalidateQueries({
        queryKey: ["student-profile-form-policy", schoolId],
      });
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "恢复默认失败。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title="学员建档字段规则"
      onCancel={onClose}
      footer={null}
      width={620}
      destroyOnHidden
    >
      <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
        <Space wrap>
          <Select
            aria-label="规则范围"
            value={scope}
            onChange={(value: "TENANT" | "SCHOOL") => {
              setScope(value);
              setError("");
              setSaved(false);
            }}
            options={[
              ...(canManageTenantDefaults
                ? [{ value: "TENANT", label: "租户默认" }]
                : []),
              { value: "SCHOOL", label: "学校覆盖" },
            ]}
          />
          {scope === "SCHOOL" ? (
            <Select
              aria-label="配置学校"
              value={schoolId}
              onChange={(value: string) => {
                setSchoolId(value);
                setSaved(false);
              }}
              style={{ minWidth: 220 }}
              options={maintainableSchools.map((school) => ({
                value: school.id,
                label: school.name,
              }))}
            />
          ) : null}
        </Space>
        {error ? <Alert type="error" showIcon title={error} /> : null}
        {saved ? <Alert type="success" showIcon title="规则已保存" /> : null}
        {query.error ? (
          <Alert type="error" showIcon title={query.error.message} />
        ) : null}
        {scope === "SCHOOL" && query.data && !query.data.schoolOverride ? (
          <Alert
            type="info"
            showIcon
            title="当前沿用租户默认规则。保存后将创建学校覆盖。"
          />
        ) : null}
        {fields.map((field) => (
          <Space
            key={field.key}
            style={{
              width: "100%",
              justifyContent: "space-between",
              borderBottom: "1px solid #f0f0f0",
              padding: "8px 0",
            }}
          >
            <Typography.Text>{field.label}</Typography.Text>
            <Space>
              <Typography.Text type="secondary">显示</Typography.Text>
              <Switch
                aria-label={`${field.label}显示`}
                checked={field.visible}
                disabled={busy}
                onChange={(visible) =>
                  setFields((current) =>
                    current.map((item) =>
                      item.key === field.key
                        ? {
                            ...item,
                            visible,
                            required: visible && item.required,
                          }
                        : item,
                    ),
                  )
                }
              />
              <Typography.Text type="secondary">必填</Typography.Text>
              <Switch
                aria-label={`${field.label}必填`}
                checked={field.required}
                disabled={busy || !field.visible}
                onChange={(required) =>
                  setFields((current) =>
                    current.map((item) =>
                      item.key === field.key ? { ...item, required } : item,
                    ),
                  )
                }
              />
            </Space>
          </Space>
        ))}
        <Typography.Text type="secondary">
          姓名始终必填。新规则不改写历史档案；打开缺项档案时会提示补录。
        </Typography.Text>
        <Space>
          <Button
            type="primary"
            loading={busy}
            disabled={!query.data || query.isFetching || fields.length === 0}
            onClick={() => void save()}
          >
            保存规则
          </Button>
          {scope === "SCHOOL" && query.data?.schoolOverride ? (
            <Button loading={busy} onClick={() => void inherit()}>
              恢复租户默认
            </Button>
          ) : null}
        </Space>
      </Space>
    </Modal>
  );
}

export function StudentCreator({
  schools,
  onCancel,
  onCreated,
  onUnauthorized,
}: {
  schools: components["schemas"]["StudentSchoolOption"][];
  onCancel: () => void;
  onCreated: (
    profile: StudentProfile | undefined,
    duplicates: DuplicateHint[],
  ) => void;
  onUnauthorized: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();
  const pending = useRef<CreateStudentBody | null>(null);
  const selectedSchool = Form.useWatch("schoolId", form) as string | undefined;
  const formPolicy = useQuery({
    queryKey: ["student-profile-form-policy", selectedSchool],
    enabled: Boolean(selectedSchool),
    retry: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/archive/student-profile-form",
        { params: { query: { schoolId: selectedSchool! } }, signal },
      );
      if (!response.ok || !data)
        throw new Error("无法读取本校学员建档字段规则");
      return data as StudentFormPolicyView;
    },
  });
  const effective = useQuery({
    queryKey: ["effective-display-options", selectedSchool],
    enabled: Boolean(selectedSchool),
    retry: false,
    queryFn: async ({ signal }) => {
      const response = await fetch(
        `/api/settings/effective?schoolId=${encodeURIComponent(selectedSchool!)}`,
        { credentials: "same-origin", signal },
      );
      if (!response.ok) throw new Error("无法读取本校界面与业务选项");
      return (await response.json()) as {
        choice: { studentNoAuto: boolean };
      };
    },
  });
  // 读不到生效值时按自动编号处理，避免把必填编号误当成关闭状态。
  const studentNoAuto = effective.data?.choice.studentNoAuto ?? true;
  const field = (key: string) =>
    formPolicy.data?.fields.find((item) => item.key === key);

  async function save() {
    if (selectedSchool && (!formPolicy.data || formPolicy.isFetching)) {
      setError("正在读取学校建档规则，请稍后再创建。");
      return;
    }
    // 校验失败时 antd 以 reject 返回错误详情；接住它，避免变成未处理的 Promise 拒绝。
    const values = await form.validateFields().catch(() => null);
    if (!values) return;
    const body: CreateStudentBody = {
      requestId: pending.current?.requestId ?? newRequestId(),
      schoolId: values.schoolId,
      studentNo: values.studentNo?.trim() || undefined,
      name: values.name,
      nameEnglish: values.nameEnglish || undefined,
      sex: values.sex,
      birthday: values.birthday || undefined,
      certType: values.certCode ? values.certType : undefined,
      certCode: values.certCode || undefined,
      phone: values.phone || undefined,
      email: values.email || undefined,
      contacts: values.guardianName
        ? [
            {
              name: values.guardianName,
              relation: values.guardianRelation ?? "OTHER",
              phone: values.guardianPhone || undefined,
              primary: true,
            },
          ]
        : [],
      confirmDuplicate: false,
    };
    if (!pending.current) pending.current = body;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST("/api/archive/students", {
        headers: { [token.headerName!]: token.token! },
        body: pending.current,
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        if (response.status >= 500 || response.status === 408) {
          setError("结果尚未确认，请使用相同内容重试。");
        } else if (response.status === 409) {
          pending.current = null;
          setError(
            "该证件号已存在档案，或同一请求号提交了不同内容；请核验后重新填写。",
          );
        } else {
          pending.current = null;
          setError("学员档案创建失败，请核对必填项与权限。");
        }
        return;
      }
      pending.current = null;
      onCreated(data?.profile, data?.possibleDuplicates ?? []);
    } catch (failure) {
      if (failure instanceof SessionExpired) {
        onUnauthorized();
        return;
      }
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="新增学员档案"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      keyboard={!busy}
      footer={null}
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {formPolicy.error ? (
        <Alert
          title={formPolicy.error.message}
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{ sex: "UNKNOWN", certType: "ID_CARD" }}
      >
        <Form.Item
          label="归属学校"
          name="schoolId"
          rules={[{ required: true, message: "请选择学校" }]}
        >
          <Select
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item
          label="学员姓名"
          name="name"
          rules={[
            { required: true, whitespace: true, message: "请输入学员姓名" },
          ]}
        >
          <Input maxLength={50} disabled={busy} />
        </Form.Item>
        {!studentNoAuto ? (
          <Form.Item
            label="学员编号"
            name="studentNo"
            rules={[
              { required: true, whitespace: true, message: "请输入学员编号" },
            ]}
          >
            <Input
              maxLength={160}
              disabled={busy}
              placeholder="本校唯一；管理员已关闭自动编号"
            />
          </Form.Item>
        ) : null}
        {field("nameEnglish")?.visible !== false ? (
          <Form.Item
            label="英文名"
            name="nameEnglish"
            rules={
              field("nameEnglish")?.required
                ? [
                    {
                      required: true,
                      whitespace: true,
                      message: "请输入英文名",
                    },
                  ]
                : []
            }
          >
            <Input maxLength={50} disabled={busy} />
          </Form.Item>
        ) : null}
        <Form.Item label="性别" name="sex">
          <Select
            options={[
              { value: "MALE", label: "男" },
              { value: "FEMALE", label: "女" },
              { value: "UNKNOWN", label: "未填写" },
            ]}
            disabled={busy}
          />
        </Form.Item>
        {field("birthday")?.visible !== false ? (
          <Form.Item
            label="出生日期"
            name="birthday"
            rules={
              field("birthday")?.required
                ? [{ required: true, message: "请输入出生日期" }]
                : []
            }
          >
            <Input placeholder="YYYY-MM-DD" maxLength={10} disabled={busy} />
          </Form.Item>
        ) : null}
        {field("certCode")?.visible !== false ? (
          <>
            <Form.Item label="证件类型" name="certType">
              <Select
                options={[
                  { value: "ID_CARD", label: "身份证" },
                  { value: "PASSPORT", label: "护照" },
                  { value: "OTHER", label: "其他" },
                ]}
                disabled={busy}
              />
            </Form.Item>
            <Form.Item
              label="证件号"
              name="certCode"
              rules={
                field("certCode")?.required
                  ? [
                      {
                        required: true,
                        whitespace: true,
                        message: "请输入证件号",
                      },
                    ]
                  : []
              }
            >
              <Input maxLength={40} disabled={busy} />
            </Form.Item>
          </>
        ) : null}
        {field("phone")?.visible !== false ? (
          <Form.Item
            label="学员电话"
            name="phone"
            rules={
              field("phone")?.required
                ? [
                    {
                      required: true,
                      whitespace: true,
                      message: "请输入学员电话",
                    },
                  ]
                : []
            }
          >
            <Input maxLength={30} disabled={busy} />
          </Form.Item>
        ) : null}
        {field("email")?.visible !== false ? (
          <Form.Item
            label="邮箱"
            name="email"
            rules={
              field("email")?.required
                ? [{ required: true, whitespace: true, message: "请输入邮箱" }]
                : []
            }
          >
            <Input maxLength={100} disabled={busy} />
          </Form.Item>
        ) : null}
        {field("guardianName")?.visible !== false ||
        field("guardianPhone")?.visible !== false ? (
          <>
            <Typography.Text type="secondary">家长/联系人</Typography.Text>
            {field("guardianName")?.visible !== false ? (
              <Form.Item
                label="联系人姓名"
                name="guardianName"
                rules={
                  field("guardianName")?.required
                    ? [
                        {
                          required: true,
                          whitespace: true,
                          message: "请输入联系人姓名",
                        },
                      ]
                    : []
                }
              >
                <Input maxLength={50} disabled={busy} />
              </Form.Item>
            ) : null}
            <Form.Item label="与学员关系" name="guardianRelation">
              <Select
                options={Object.entries(RELATION_LABEL).map(
                  ([value, label]) => ({
                    value,
                    label,
                  }),
                )}
                disabled={busy}
              />
            </Form.Item>
            {field("guardianPhone")?.visible !== false ? (
              <Form.Item
                label="联系人电话"
                name="guardianPhone"
                rules={
                  field("guardianPhone")?.required
                    ? [
                        {
                          required: true,
                          whitespace: true,
                          message: "请输入联系人电话",
                        },
                      ]
                    : []
                }
              >
                <Input maxLength={30} disabled={busy} />
              </Form.Item>
            ) : null}
          </>
        ) : null}
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={
            busy ||
            Boolean(
              selectedSchool && (!formPolicy.data || formPolicy.isFetching),
            )
          }
        >
          创建档案
        </Button>
      </Form>
    </Modal>
  );
}

/** 详情抽屉：展示脱敏状态，并只允许改姓名与状态（带版本，冲突需重新读取）。 */
/**
 * 学员档案审核：通过后才能报名；驳回必须写原因；退回待审只在没有报名事实时可用。
 * 结果不确定（5xx/网络）时保留同一个 requestId 重试，换内容会被服务端拒绝。
 */
function StudentReviewDialog({
  student,
  onClose,
  onReviewed,
  onUnauthorized,
}: {
  student: StudentSummary;
  onClose: () => void;
  onReviewed: () => void;
  onUnauthorized: () => void;
}) {
  const [decision, setDecision] = useState<"APPROVE" | "REJECT" | "RESET">(
    "APPROVE",
  );
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef<string | null>(null);

  async function submit() {
    if (busy) return;
    const trimmed = reason.trim();
    if (decision === "REJECT" && !trimmed) {
      setError("驳回必须填写原因。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const requestId = pending.current ?? newRequestId();
      pending.current = requestId;
      const { response } = await api.POST("/api/archive/students/{id}/review", {
        params: { path: { id: student.id! } },
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId,
          decision,
          reason: trimmed || undefined,
          expectedVersion: student.reviewVersion ?? 0,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409) {
        pending.current = null;
        setError(
          "审核未保存：档案已被他人修改，或该学员已有报名事实、不能退回待审。",
        );
        return;
      }
      if (!response.ok) {
        pending.current = null;
        setError(
          response.status >= 500
            ? "结果尚未确认，请使用相同内容重试。"
            : "审核失败，请核对权限与审核状态。",
        );
        return;
      }
      pending.current = null;
      onReviewed();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title="学员档案审核"
      onCancel={onClose}
      mask={{ closable: !busy }}
      keyboard={!busy}
      footer={
        <Space>
          <Button onClick={onClose} disabled={busy}>
            取消
          </Button>
          <Button type="primary" loading={busy} onClick={() => void submit()}>
            提交审核
          </Button>
        </Space>
      }
    >
      <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
        {error ? <Alert title={error} type="error" showIcon /> : null}
        <Descriptions column={1} size="small">
          <Descriptions.Item label="学员">
            {student.name}（{student.studentNo}）
          </Descriptions.Item>
          <Descriptions.Item label="当前审核状态">
            {REVIEW_LABEL[student.reviewStatus ?? ""] ??
              student.reviewStatus ??
              "—"}
          </Descriptions.Item>
        </Descriptions>
        <div>
          <Typography.Text strong>审核结论</Typography.Text>
          <Radio.Group
            style={{ display: "flex", marginTop: 8 }}
            value={decision}
            onChange={(event) =>
              setDecision(event.target.value as "APPROVE" | "REJECT" | "RESET")
            }
          >
            <Radio value="APPROVE">通过（可报名）</Radio>
            <Radio value="REJECT">驳回（需原因）</Radio>
            <Radio value="RESET">退回待审（须无报名）</Radio>
          </Radio.Group>
        </div>
        <div>
          <Typography.Text strong>审核意见</Typography.Text>
          <Input.TextArea
            aria-label="审核意见"
            style={{ marginTop: 8 }}
            rows={3}
            maxLength={500}
            showCount
            value={reason}
            placeholder={
              decision === "REJECT" ? "驳回原因（必填）" : "可选备注"
            }
            onChange={(event) => setReason(event.target.value)}
          />
        </div>
        <Typography.Text type="secondary">
          审核通过后学员才能创建报名；退回待审只允许在没有任何报名记录时操作。
        </Typography.Text>
      </Space>
    </Modal>
  );
}

export function StudentDetail({
  id,
  canMaintain,
  canAssign,
  onMerged,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  id: string;
  canMaintain: boolean;
  canAssign: boolean;
  onMerged: (studentId: string) => void;
  onClose: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [selectedOwner, setSelectedOwner] = useState<string>();
  const [mergeOpen, setMergeOpen] = useState(false);
  const [editOpen, setEditOpen] = useState(false);
  const [editForm] = Form.useForm();
  const pendingReverse = useRef(
    new Map<string, { fingerprint: string; requestId: string }>(),
  );
  const pendingAssignment = useRef<{
    fingerprint: string;
    requestId: string;
  } | null>(null);
  const detail = useQuery({
    queryKey: ["archive-student", id],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/archive/students/{id}", {
        params: { path: { id } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new Error("当前账号无权查看该学员档案");
      if (!response.ok || !data) throw new Error("无法读取学员档案");
      return data;
    },
  });
  const maskedFields = detail.data?.maskedFields ?? [];
  const primaryContact =
    detail.data?.contacts?.find((contact) => contact.primary) ??
    detail.data?.contacts?.[0];
  const assignees = useQuery({
    queryKey: ["archive-student-assignees", detail.data?.schoolId],
    enabled: canAssign && !!detail.data?.schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/archive/students/assignees",
        {
          params: { query: { schoolId: detail.data!.schoolId! } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取同校有效学员负责人");
      return data;
    },
  });
  const mergeHistory = useQuery({
    queryKey: ["archive-student-merges", id],
    enabled: !!detail.data?.id,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/archive/students/{id}/merges",
        { params: { path: { id } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取学员合并记录");
      return data;
    },
  });
  const formPolicy = useQuery({
    queryKey: ["student-profile-form-policy", detail.data?.schoolId],
    enabled: Boolean(detail.data?.schoolId),
    retry: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/archive/student-profile-form",
        { params: { query: { schoolId: detail.data!.schoolId! } }, signal },
      );
      if (!response.ok || !data) throw new Error("无法读取学员建档字段规则");
      return data as StudentFormPolicyView;
    },
  });
  const requiredGaps =
    detail.data && formPolicy.data
      ? requiredProfileGaps(detail.data, formPolicy.data)
      : { missing: [], masked: [] };

  function openEdit() {
    if (!detail.data || !formPolicy.data || formPolicy.isFetching) return;
    const primary =
      detail.data.contacts?.find((contact) => contact.primary) ??
      detail.data.contacts?.[0];
    editForm.setFieldsValue({
      name: detail.data.name,
      nameEnglish: detail.data.nameEnglish ?? "",
      sex: detail.data.sex ?? "UNKNOWN",
      birthday: detail.data.birthday ?? "",
      certType: detail.data.certType ?? "ID_CARD",
      certCode: detail.data.certCode ?? "",
      phone: detail.data.phone ?? "",
      email: detail.data.email ?? "",
      guardianName: primary?.name ?? "",
      guardianRelation: primary?.relation ?? "OTHER",
      guardianPhone: primary?.phone ?? "",
    });
    setError("");
    setEditOpen(true);
  }

  async function saveProfile() {
    if (!detail.data || !formPolicy.data || busy) return;
    const values = await editForm.validateFields().catch(() => null);
    if (!values) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const visible = (key: string) =>
        formPolicy.data!.fields.find((field) => field.key === key)?.visible !==
        false;
      const currentContacts = detail.data.contacts ?? [];
      const primaryIndex = Math.max(
        0,
        currentContacts.findIndex((contact) => contact.primary),
      );
      const contacts = currentContacts.map((contact, index) =>
        index === primaryIndex
          ? {
              name: visible("guardianName")
                ? values.guardianName
                : contact.name,
              relation: values.guardianRelation || contact.relation,
              phone: visible("guardianPhone")
                ? values.guardianPhone
                : contact.phone,
              phoneAlt: contact.phoneAlt,
              email: contact.email,
              wechat: contact.wechat,
              primary: contact.primary,
            }
          : {
              name: contact.name,
              relation: contact.relation,
              phone: contact.phone,
              phoneAlt: contact.phoneAlt,
              email: contact.email,
              wechat: contact.wechat,
              primary: contact.primary,
            },
      );
      if (
        currentContacts.length === 0 &&
        (values.guardianName?.trim() || values.guardianPhone?.trim())
      ) {
        contacts.push({
          name: values.guardianName,
          relation: values.guardianRelation || "OTHER",
          phone: values.guardianPhone,
          phoneAlt: undefined,
          email: undefined,
          wechat: undefined,
          primary: true,
        });
      }
      const body: components["schemas"]["UpdateStudent"] = {
        expectedVersion: detail.data.version,
        campusId: detail.data.campusId ?? undefined,
        name: values.name,
        nameEnglish: visible("nameEnglish")
          ? values.nameEnglish || undefined
          : detail.data.nameEnglish || undefined,
        sex: values.sex,
        birthday: visible("birthday")
          ? values.birthday || undefined
          : detail.data.birthday || undefined,
        certType: visible("certCode")
          ? values.certType || undefined
          : detail.data.certType || undefined,
        certCode: visible("certCode")
          ? values.certCode || undefined
          : detail.data.certCode || undefined,
        phone: visible("phone")
          ? values.phone || undefined
          : detail.data.phone || undefined,
        email: visible("email")
          ? values.email || undefined
          : detail.data.email || undefined,
        status: detail.data.status,
        contacts,
        confirmDuplicate: false,
      };
      const { response } = await api.POST("/api/archive/students/{id}/update", {
        params: { path: { id } },
        headers: { [token.headerName!]: token.token! },
        body,
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409) {
        setError("档案已被他人修改，请刷新后重新核对。");
        await detail.refetch();
        return;
      }
      if (!response.ok) {
        setError("保存失败：请核对必填资料和字段权限。");
        return;
      }
      setEditOpen(false);
      await detail.refetch();
      onSaved();
    } catch (cause) {
      setError(
        cause instanceof Error ? cause.message : "保存档案失败，请重试。",
      );
    } finally {
      setBusy(false);
    }
  }

  async function setStatus(status: string) {
    if (!detail.data) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/archive/students/{id}/status", {
        params: { path: { id } },
        headers: { [token.headerName!]: token.token! },
        body: { expectedVersion: detail.data.version, status },
      });
      if (response.status === 409) {
        setError("档案已被他人修改，请关闭后重新读取再提交。");
        await detail.refetch();
        return;
      }
      if (!response.ok) {
        setError("更新失败，请核对权限或稍后重试。");
        return;
      }
      await detail.refetch();
      onSaved();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function assignOwner(clearOwner = false) {
    if (
      !detail.data ||
      (clearOwner ? !detail.data.ownerAccountId : !selectedOwner)
    )
      return;
    const reason = window.prompt("请输入学员归属调整原因")?.trim();
    if (!reason) return;
    const fingerprint = `${detail.data.version}|${clearOwner ? "UNASSIGNED" : selectedOwner}|${reason}`;
    const requestId =
      pendingAssignment.current?.fingerprint === fingerprint
        ? pendingAssignment.current.requestId
        : newRequestId();
    pendingAssignment.current = { fingerprint, requestId };
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/archive/students/{id}/owner", {
        params: { path: { id } },
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId,
          expectedVersion: detail.data.version,
          ownerAccountId: clearOwner ? undefined : selectedOwner,
          clearOwner,
          reason,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409) {
        setError("学员档案或请求参数已变化，请重新读取后核对负责人。");
        pendingAssignment.current = null;
        await detail.refetch();
        return;
      }
      if (!response.ok) {
        setError("分派失败：请核对学员分派权限和同校有效负责人。");
        return;
      }
      pendingAssignment.current = null;
      setSelectedOwner(undefined);
      await detail.refetch();
      onSaved();
    } catch {
      setError("分派结果暂时未知，请以相同参数重试后核对负责人。");
    } finally {
      setBusy(false);
    }
  }

  async function reverseMerge(item: StudentMergeHistory) {
    if (!item.sourceStudentId || item.sourceVersion == null) return;
    const reason = window.prompt("请输入撤销合并原因")?.trim();
    if (!reason) return;
    const fingerprint = `${item.sourceVersion}|${reason}`;
    const previous = pendingReverse.current.get(item.sourceStudentId);
    const requestId =
      previous?.fingerprint === fingerprint
        ? previous.requestId
        : newRequestId();
    pendingReverse.current.set(item.sourceStudentId, {
      fingerprint,
      requestId,
    });
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/archive/students/{id}/merge/reverse",
        {
          params: { path: { id: item.sourceStudentId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            expectedSourceVersion: item.sourceVersion,
            reason,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          "撤销失败：请核对源档版本、权限及是否已有新业务关联。原请求可重试。",
        );
        return;
      }
      pendingReverse.current.delete(item.sourceStudentId);
      await Promise.all([detail.refetch(), mergeHistory.refetch()]);
      onSaved();
    } catch {
      setError("撤销结果暂时未知，请用相同原因重试或刷新合并记录核对。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Drawer
      title={detail.data ? `学员 ${detail.data.studentNo}` : "学员档案"}
      open
      size="large"
      onClose={onClose}
    >
      {detail.isPending ? <p role="status">正在读取档案…</p> : null}
      {detail.error ? (
        <Alert title={detail.error.message} type="error" />
      ) : null}
      {error ? <Alert title={error} type="error" /> : null}
      {detail.data ? (
        <>
          {requiredGaps.missing.length > 0 || requiredGaps.masked.length > 0 ? (
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 16 }}
              title={
                requiredGaps.missing.length > 0
                  ? `历史档案需补录：${requiredGaps.missing.map((field) => field.label).join("、")}`
                  : "请核对当前规则的必填资料"
              }
              description={
                requiredGaps.masked.length > 0
                  ? "部分必填字段因字段权限无法检查；如保存时提示缺项，请由具有相应字段权限的账号补录。"
                  : "打开编辑后补齐资料并保存。"
              }
            />
          ) : null}
          {formPolicy.error ? (
            <Alert
              type="error"
              showIcon
              style={{ marginBottom: 16 }}
              title="无法读取建档字段规则，暂时不能检查历史档案缺项。"
            />
          ) : null}
          {detail.data.sensitiveFieldsMasked ? (
            <Alert
              type="info"
              showIcon
              title="当前显示脱敏值"
              description="字段级权限决定每个敏感字段是否可见；下方标「无字段权限」的项需要单独授权。"
            />
          ) : null}
          {detail.data.mergedIntoStudentId ? (
            <Alert
              type="warning"
              showIcon
              title={`该档案已合并至 ${detail.data.mergedIntoStudentId}，当前只保留源档历史，不能再维护。`}
            />
          ) : null}
          <Descriptions column={1} size="small" bordered>
            <Descriptions.Item label="当前负责人">
              {detail.data.ownerAccountId
                ? (assignees.data?.find(
                    (item) => item.accountId === detail.data.ownerAccountId,
                  )?.name ?? "已分派")
                : "未分派"}
            </Descriptions.Item>
            <Descriptions.Item label="姓名">
              {detail.data.name}
            </Descriptions.Item>
            <Descriptions.Item label="英文名">
              {detail.data.nameEnglish ?? "—"}
            </Descriptions.Item>
            <Descriptions.Item label="性别">
              {SEX_LABEL[detail.data.sex ?? ""] ?? "—"}
            </Descriptions.Item>
            <Descriptions.Item label="出生日期">
              {detail.data.birthday ?? "—"}
              {detail.data.maskedFields?.includes("STUDENT_BIRTHDAY") ? (
                <Tag>无字段权限</Tag>
              ) : null}
            </Descriptions.Item>
            <Descriptions.Item label="证件号">
              {detail.data.certCode ?? "—"}
              {detail.data.maskedFields?.includes("STUDENT_CERT") ? (
                <Tag>无字段权限</Tag>
              ) : null}
            </Descriptions.Item>
            <Descriptions.Item label="电话">
              {detail.data.phone ?? "—"}
              {detail.data.maskedFields?.includes("STUDENT_PHONE") ? (
                <Tag>无字段权限</Tag>
              ) : null}
            </Descriptions.Item>
            <Descriptions.Item label="邮箱">
              {detail.data.email ?? "—"}
              {detail.data.maskedFields?.includes("STUDENT_EMAIL") ? (
                <Tag>无字段权限</Tag>
              ) : null}
            </Descriptions.Item>
            <Descriptions.Item label="归属学校">
              {detail.data.schoolName ?? "—"}
            </Descriptions.Item>
            <Descriptions.Item label="状态">
              {detail.data.status === "ACTIVE" ? "在读" : "停用"}
            </Descriptions.Item>
          </Descriptions>
          {canAssign && !detail.data.mergedIntoStudentId ? (
            <Space style={{ marginTop: 16 }}>
              <Select
                aria-label="学员负责人"
                placeholder="选择同校有效负责人"
                value={selectedOwner ?? undefined}
                onChange={setSelectedOwner}
                loading={assignees.isPending}
                options={(assignees.data ?? []).map(
                  (item: EmployeeAssignmentOption) => ({
                    value: item.accountId,
                    label: item.name,
                  }),
                )}
                style={{ width: 240 }}
              />
              <Button
                onClick={() => void assignOwner()}
                loading={busy}
                disabled={busy || !selectedOwner}
              >
                分派负责人
              </Button>
              {detail.data.ownerAccountId ? (
                <Button disabled={busy} onClick={() => void assignOwner(true)}>
                  撤销负责人
                </Button>
              ) : null}
            </Space>
          ) : null}
          {canMaintain && !detail.data.mergedIntoStudentId ? (
            <Space style={{ marginTop: 16 }}>
              <Button
                type="primary"
                disabled={!formPolicy.data || formPolicy.isFetching}
                onClick={openEdit}
              >
                编辑档案
              </Button>
              <Button disabled={busy} onClick={() => setMergeOpen(true)}>
                合并重复档案
              </Button>
              <Typography.Text type="secondary">
                仅同校同负责人且无报名、资金或客户来源事实的源档可合并；不搬迁联系人和历史。
              </Typography.Text>
            </Space>
          ) : null}
          {(mergeHistory.data?.length ?? 0) > 0 ? (
            <>
              <Typography.Title level={5} style={{ marginTop: 16 }}>
                合并记录
              </Typography.Title>
              <Table
                rowKey="mergeId"
                size="small"
                pagination={false}
                dataSource={mergeHistory.data ?? []}
                columns={[
                  { title: "源学员号", dataIndex: "sourceStudentNo" },
                  { title: "源档姓名", dataIndex: "sourceName" },
                  { title: "合并时间", dataIndex: "mergedAt" },
                  {
                    title: "状态",
                    dataIndex: "reversedAt",
                    render: (value: string | null) =>
                      value ? (
                        <Tag>已撤销</Tag>
                      ) : (
                        <Tag color="blue">合并中</Tag>
                      ),
                  },
                  {
                    title: "操作",
                    render: (_: unknown, item: StudentMergeHistory) =>
                      item.reversedAt ? null : (
                        <Button
                          size="small"
                          disabled={busy || !canMaintain}
                          onClick={() => void reverseMerge(item)}
                        >
                          撤销合并
                        </Button>
                      ),
                  },
                ]}
              />
            </>
          ) : null}
          <Typography.Title level={5}>家长与联系人</Typography.Title>
          <Table
            rowKey="id"
            size="small"
            pagination={false}
            dataSource={detail.data.contacts ?? []}
            columns={[
              { title: "姓名", dataIndex: "name" },
              {
                title: "关系",
                dataIndex: "relation",
                render: (relation: string) =>
                  RELATION_LABEL[relation] ?? relation,
              },
              { title: "电话", dataIndex: "phone" },
              {
                title: "主要联系人",
                dataIndex: "primary",
                render: (primary: boolean) => (primary ? "是" : "—"),
              },
            ]}
            locale={{ emptyText: "尚未登记联系人" }}
          />
          {canMaintain && !detail.data.mergedIntoStudentId ? (
            <Space style={{ marginTop: 16 }}>
              <Button
                disabled={busy}
                onClick={() =>
                  void setStatus(
                    detail.data?.status === "ACTIVE" ? "INACTIVE" : "ACTIVE",
                  )
                }
              >
                {detail.data.status === "ACTIVE" ? "停用档案" : "恢复档案"}
              </Button>
              <Typography.Text type="secondary">
                修改会校验版本，冲突时需重新读取
              </Typography.Text>
            </Space>
          ) : null}
          {detail.data.mergedIntoStudentId ? null : (
            <>
              <StudentPortalPanel
                studentId={id}
                schoolId={detail.data.schoolId}
                onUnauthorized={onUnauthorized}
              />
              <StudentFollowupPanel
                studentId={id}
                onUnauthorized={onUnauthorized}
              />
              <InterviewPanel
                compact
                fixedSchoolId={detail.data.schoolId}
                fixedStudentId={id}
                onUnauthorized={onUnauthorized}
              />
              <RenewalPanel
                compact
                fixedSchoolId={detail.data.schoolId}
                fixedStudentId={id}
                onUnauthorized={onUnauthorized}
              />
            </>
          )}
        </>
      ) : null}
      {mergeOpen && detail.data ? (
        <StudentMergeModal
          source={detail.data}
          onCancel={() => setMergeOpen(false)}
          onDone={(primaryStudentId) => {
            setMergeOpen(false);
            onMerged(primaryStudentId);
            onSaved();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {editOpen && detail.data && formPolicy.data ? (
        <Modal
          open
          title="编辑学员档案"
          onCancel={() => setEditOpen(false)}
          footer={null}
          destroyOnHidden
          width={640}
        >
          <Form form={editForm} layout="vertical">
            <Form.Item
              label="学员姓名"
              name="name"
              rules={[{ required: true, whitespace: true }]}
            >
              <Input maxLength={50} disabled={busy} />
            </Form.Item>
            {formPolicy.data.fields.find((field) => field.key === "nameEnglish")
              ?.visible !== false ? (
              <Form.Item
                label="英文名"
                name="nameEnglish"
                rules={
                  requiredGapsField("nameEnglish", formPolicy.data.fields)
                    ? [{ required: true, whitespace: true }]
                    : []
                }
              >
                <Input maxLength={50} disabled={busy} />
              </Form.Item>
            ) : null}
            <Form.Item label="性别" name="sex">
              <Select
                options={[
                  { value: "MALE", label: "男" },
                  { value: "FEMALE", label: "女" },
                  { value: "UNKNOWN", label: "未填写" },
                ]}
                disabled={busy}
              />
            </Form.Item>
            {formPolicy.data.fields.find((field) => field.key === "birthday")
              ?.visible !== false ? (
              <Form.Item
                label="出生日期"
                name="birthday"
                rules={
                  requiredGapsField("birthday", formPolicy.data.fields)
                    ? [{ required: true }]
                    : []
                }
              >
                <Input
                  placeholder="YYYY-MM-DD"
                  maxLength={10}
                  disabled={
                    busy ||
                    (maskedFields.includes("STUDENT_BIRTHDAY") &&
                      Boolean(detail.data.birthday))
                  }
                />
              </Form.Item>
            ) : null}
            {formPolicy.data.fields.find((field) => field.key === "certCode")
              ?.visible !== false ? (
              <>
                <Form.Item label="证件类型" name="certType">
                  <Select
                    options={[
                      { value: "ID_CARD", label: "身份证" },
                      { value: "PASSPORT", label: "护照" },
                      { value: "OTHER", label: "其他" },
                    ]}
                    disabled={
                      busy ||
                      (maskedFields.includes("STUDENT_CERT") &&
                        Boolean(detail.data.certCode))
                    }
                  />
                </Form.Item>
                <Form.Item
                  label="证件号"
                  name="certCode"
                  rules={
                    requiredGapsField("certCode", formPolicy.data.fields)
                      ? [{ required: true, whitespace: true }]
                      : []
                  }
                >
                  <Input
                    maxLength={40}
                    disabled={
                      busy ||
                      (maskedFields.includes("STUDENT_CERT") &&
                        Boolean(detail.data.certCode))
                    }
                  />
                </Form.Item>
              </>
            ) : null}
            {formPolicy.data.fields.find((field) => field.key === "phone")
              ?.visible !== false ? (
              <Form.Item
                label="学员电话"
                name="phone"
                rules={
                  requiredGapsField("phone", formPolicy.data.fields)
                    ? [{ required: true, whitespace: true }]
                    : []
                }
              >
                <Input
                  maxLength={30}
                  disabled={
                    busy ||
                    (maskedFields.includes("STUDENT_PHONE") &&
                      Boolean(detail.data.phone))
                  }
                />
              </Form.Item>
            ) : null}
            {formPolicy.data.fields.find((field) => field.key === "email")
              ?.visible !== false ? (
              <Form.Item
                label="邮箱"
                name="email"
                rules={
                  requiredGapsField("email", formPolicy.data.fields)
                    ? [{ required: true, whitespace: true }]
                    : []
                }
              >
                <Input
                  maxLength={100}
                  disabled={
                    busy ||
                    (maskedFields.includes("STUDENT_EMAIL") &&
                      Boolean(detail.data.email))
                  }
                />
              </Form.Item>
            ) : null}
            {formPolicy.data.fields.some(
              (field) =>
                (field.key === "guardianName" ||
                  field.key === "guardianPhone") &&
                field.visible,
            ) ? (
              <>
                <Typography.Text type="secondary">主要联系人</Typography.Text>
                {formPolicy.data.fields.find(
                  (field) => field.key === "guardianName",
                )?.visible !== false ? (
                  <Form.Item
                    label="联系人姓名"
                    name="guardianName"
                    rules={
                      requiredGapsField("guardianName", formPolicy.data.fields)
                        ? [{ required: true, whitespace: true }]
                        : []
                    }
                  >
                    <Input maxLength={50} disabled={busy} />
                  </Form.Item>
                ) : null}
                <Form.Item label="与学员关系" name="guardianRelation">
                  <Select
                    options={Object.entries(RELATION_LABEL).map(
                      ([value, label]) => ({ value, label }),
                    )}
                    disabled={busy}
                  />
                </Form.Item>
                {formPolicy.data.fields.find(
                  (field) => field.key === "guardianPhone",
                )?.visible !== false ? (
                  <Form.Item
                    label="联系人电话"
                    name="guardianPhone"
                    rules={
                      requiredGapsField("guardianPhone", formPolicy.data.fields)
                        ? [{ required: true, whitespace: true }]
                        : []
                    }
                  >
                    <Input
                      maxLength={30}
                      disabled={
                        busy ||
                        (maskedFields.includes("CONTACT_PHONE") &&
                          Boolean(primaryContact?.phone))
                      }
                    />
                  </Form.Item>
                ) : null}
              </>
            ) : null}
            {requiredGaps.masked.length > 0 ? (
              <Alert
                type="info"
                showIcon
                style={{ marginBottom: 16 }}
                title="部分必填字段没有查看权限，请由有字段权限的账号补录。"
              />
            ) : null}
            <Space>
              <Button
                type="primary"
                loading={busy}
                disabled={busy}
                onClick={() => void saveProfile()}
              >
                保存资料
              </Button>
              <Button disabled={busy} onClick={() => setEditOpen(false)}>
                取消
              </Button>
            </Space>
          </Form>
        </Modal>
      ) : null}
    </Drawer>
  );
}

function StudentMergeModal({
  source,
  onCancel,
  onDone,
  onUnauthorized,
}: {
  source: StudentProfile;
  onCancel: () => void;
  onDone: (primaryStudentId: string) => void;
  onUnauthorized: () => void;
}) {
  const [keyword, setKeyword] = useState("");
  const [primaryId, setPrimaryId] = useState<string>();
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );
  const candidates = useQuery({
    queryKey: [
      "archive-student-merge-candidates",
      source.schoolId,
      keyword.trim(),
    ],
    enabled: keyword.trim().length >= 2,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/archive/students", {
        params: {
          query: {
            search: keyword.trim(),
            // 主档必须同校且可用：把条件交给服务端，避免先取 20 条再在客户端筛掉大半。
            schoolId: source.schoolId,
            status: "ACTIVE",
            page: 0,
            size: 20,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法检索可选主档");
      return (data.items ?? []).filter(
        (item) =>
          item.id !== source.id &&
          item.schoolId === source.schoolId &&
          (item.ownerAccountId ?? null) === (source.ownerAccountId ?? null) &&
          item.status === "ACTIVE",
      );
    },
  });

  async function merge() {
    if (!primaryId || !reason.trim() || busy) return;
    const primary = candidates.data?.find((item) => item.id === primaryId);
    if (!primary || primary.version == null || source.version == null) {
      setError("请重新检索主档并确认版本信息。");
      return;
    }
    const fingerprint = `${primaryId}|${source.version}|${primary.version}|${reason.trim()}`;
    const requestId =
      pending.current?.fingerprint === fingerprint
        ? pending.current.requestId
        : newRequestId();
    pending.current = { fingerprint, requestId };
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/archive/students/{id}/merge", {
        params: { path: { id: source.id! } },
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId,
          primaryStudentId: primaryId,
          expectedSourceVersion: source.version,
          expectedPrimaryVersion: primary.version,
          reason: reason.trim(),
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          response.status === 409
            ? "合并未完成：档案版本已变化，或源档已有报名、收款、资金流水或客户来源记录。"
            : "合并失败，请核对同校同负责人权限及业务状态。",
        );
        return;
      }
      pending.current = null;
      onDone(primaryId);
    } catch {
      setError("合并结果暂时未知，请保持主档与原因不变后使用相同请求重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`合并重复档案 · ${source.studentNo ?? ""} ${source.name ?? ""}`}
      open
      onCancel={onCancel}
      onOk={() => void merge()}
      okText="确认合并"
      cancelText="取消"
      confirmLoading={busy}
      okButtonProps={{ disabled: !primaryId || !reason.trim() || busy }}
      mask={{ closable: !busy }}
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {candidates.error ? (
        <Alert title={candidates.error.message} type="error" showIcon />
      ) : null}
      <Typography.Paragraph type="secondary">
        合并只建立可撤销的档案关系，不搬迁资料；有报名、资金或客户来源事实的源档暂不允许合并。
      </Typography.Paragraph>
      <Form layout="vertical">
        <Form.Item label="主档（姓名、学员号或电话检索）" required>
          <Select
            aria-label="合并主档"
            showSearch
            filterOption={false}
            searchValue={keyword}
            onSearch={setKeyword}
            value={primaryId}
            onChange={setPrimaryId}
            loading={candidates.isFetching}
            placeholder="输入至少 2 个字符，检索同校同负责人的有效档案"
            options={(candidates.data ?? []).map((item: StudentSummary) => ({
              value: item.id!,
              label: `${item.studentNo ?? ""} ${item.name ?? "未命名学员"}`,
            }))}
          />
        </Form.Item>
        <Form.Item label="合并原因" required>
          <Input.TextArea
            value={reason}
            onChange={(event) => setReason(event.target.value)}
            maxLength={200}
            rows={3}
          />
        </Form.Item>
      </Form>
    </Modal>
  );
}
