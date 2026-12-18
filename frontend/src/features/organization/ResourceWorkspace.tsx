import { useSchoolId } from "../../app/school";
import { useCallback, useEffect, useId, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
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
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  PageState,
  Panel,
  StatusTag,
  TableFooter,
  Toolbar,
} from "../../shared/ui/Page";
import { ResourceDetails } from "./ResourceDetails";
import { PersonnelAttachments } from "./PersonnelAttachments";
import { newRequestId } from "../../shared/ids";
import { useSession } from "../../app/session";
import { typeLabel, typeOptions } from "./personTypes";
import { PersonDetail } from "./PersonDetail";
import { RoomBatchDialog } from "./RoomBatchDialog";
import { TeacherCourseCheckDialog } from "./TeacherCourseCheckDialog";
import { TeacherCourseBatchDialog } from "./TeacherCourseBatchDialog";
import { TeacherShareDialog } from "./TeacherShareDialog";
import { EmployeeShareDialog } from "./EmployeeShareDialog";
import { EmployeeAccountBatchDialog } from "./EmployeeAccountBatchDialog";
import { EmployeeStatusBatchDialog } from "./EmployeeStatusBatchDialog";
import {
  effectivePeriodLabel,
  RoomLifecycleDialog,
} from "./RoomLifecycleDialog";
type Kind = "EMPLOYEE" | "TEACHER" | "ROOM";
type Resource = components["schemas"]["ResourceView"];
type Create = components["schemas"]["CreateResource"];
type RoomImpact = components["schemas"]["RoomCapacityImpact"];
type TeacherLifecyclePreview = components["schemas"]["TeacherLifecyclePreview"];
type OffboardingPreview = components["schemas"]["EmployeeOffboardingPreview"];
type OffboardingBlocker = components["schemas"]["EmployeeOffboardingBlocker"];
type RoomFilters = {
  search?: string;
  schoolId?: string;
  campusId?: string;
  active?: boolean;
  capacityStatus?: string;
  campusMissing?: boolean;
};
type EmployeeFilters = {
  search?: string;
  schoolId?: string;
  campusId?: string;
  departmentId?: string;
  type?: string;
  active?: boolean;
  accountLinked?: boolean;
};
type TeacherFilters = {
  search?: string;
  schoolId?: string;
  type?: string;
  active?: boolean;
};
type AssignmentResult = components["schemas"]["EmployeeAssignmentResult"];
type AssignmentItem = components["schemas"]["EmployeeAssignmentItem"];
type Draft = {
  schoolId: string;
  name: string;
  campusId?: string;
  departmentId?: string;
  employeeId?: string;
  capacity?: number;
  active: boolean;
  code?: string;
  jobNumber?: string;
  type?: string;
  hireDate?: string;
  terminationDate?: string;
};
type SupervisorView = {
  employeeId: string;
  schoolId: string;
  managerEmployeeId?: string | null;
  managerName?: string | null;
  version: number;
};
const SUPERVISOR_ERRORS: Record<string, string> = {
  VERSION_CONFLICT: "直属主管刚被他人修改，已刷新为最新数据，请重新选择",
  IDEMPOTENCY_MISMATCH: "请求编号已用于其它修改，请重新提交",
  SUPERVISOR_SELF: "不能把员工本人设为直属主管",
  SUPERVISOR_CYCLE: "主管链会成环，请改选其它员工",
  SUPERVISOR_OTHER_SCHOOL: "直属主管必须与下属同校",
  SUPERVISOR_INACTIVE: "直属主管须在职",
  SUPERVISOR_CHAIN_TOO_DEEP: "主管链层级过深，请先简化上级关系",
};
const labels: Record<Kind, string> = {
  EMPLOYEE: "员工",
  TEACHER: "教师",
  ROOM: "教室",
};
const moduleLabels: Record<string, string> = {
  ACCOUNT: "账号",
  TEACHER: "教师",
  ADMISSIONS: "招生",
};

/**
 * 资源工作区：员工、教师、教室共用一套列表与表单。
 *
 * <p>schoolId 用于把它嵌进某所学校的页面：只列该校资料、新增时学校固定；
 * embedded 为 true 时不渲染自己的标题与面板，交给外层页面。
 */
export function ResourceWorkspace({
  kind,
  schoolId: fixedSchoolId,
  embedded = false,
}: {
  kind: Kind;
  schoolId?: string;
  embedded?: boolean;
}) {
  const [schoolId] = useSchoolId(fixedSchoolId);
  const [page, setPage] = useState(0),
    [selected, setSelected] = useState<Resource>();
  const [roomFilters, setRoomFilters] = useState<RoomFilters>({}),
    [roomSelection, setRoomSelection] = useState<Resource[]>([]),
    [batchOpen, setBatchOpen] = useState(false),
    [lifecycleOpen, setLifecycleOpen] = useState(false);
  const [employeeFilters, setEmployeeFilters] = useState<EmployeeFilters>({}),
    [employeeSelection, setEmployeeSelection] = useState<Resource[]>([]),
    [assignmentOpen, setAssignmentOpen] = useState(false),
    [employeeStatusOpen, setEmployeeStatusOpen] = useState(false),
    [shareOpen, setShareOpen] = useState(false),
    [onboardingOpen, setOnboardingOpen] = useState(false);
  const [teacherFilters, setTeacherFilters] = useState<TeacherFilters>({}),
    [teacherSelection, setTeacherSelection] = useState<Resource[]>([]),
    [courseCheckOpen, setCourseCheckOpen] = useState(false),
    [teacherCourseBatchOpen, setTeacherCourseBatchOpen] = useState(false),
    [teacherShareOpen, setTeacherShareOpen] = useState(false);
  const [teacherSchoolSearch, setTeacherSchoolSearch] = useState("");
  const [employeeOptionSearch, setEmployeeOptionSearch] = useState({
    SCHOOL: "",
    CAMPUS: "",
    DEPARTMENT: "",
  });
  useEffect(() => {
    // 嵌入的学校切换时，旧筛选和旧勾选都属于上一所学校；一并清理，避免把旧校区条件带到新学校。
    setPage(0);
    setRoomSelection([]);
    setRoomFilters({});
    setBatchOpen(false);
    setLifecycleOpen(false);
    setEmployeeSelection([]);
    setEmployeeFilters({});
    setAssignmentOpen(false);
    setEmployeeStatusOpen(false);
    setOnboardingOpen(false);
    setTeacherFilters({});
    setTeacherSelection([]);
    setCourseCheckOpen(false);
    setTeacherCourseBatchOpen(false);
    setTeacherShareOpen(false);
    setTeacherSchoolSearch("");
    setEmployeeOptionSearch({ SCHOOL: "", CAMPUS: "", DEPARTMENT: "" });
  }, [schoolId]);
  const [open, setOpen] = useState(false),
    [busy, setBusy] = useState(false),
    [locked, setLocked] = useState(false);
  const capability = useQuery({
    queryKey: ["resource-capabilities", kind],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/{kind}/capabilities",
        { signal, params: { path: { kind } } },
      );
      if (!response.ok || !data) throw new Error("当前账号无此资源查看权限");
      return data;
    },
  });
  const filterSchoolId = schoolId ?? roomFilters.schoolId;
  const roomSchools = useQuery({
    queryKey: ["room-filter-schools"],
    enabled: kind === "ROOM" && !schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/ROOM/schools",
        { signal, params: { query: {} } },
      );
      if (!response.ok || !data) throw new Error("无法读取学校范围");
      return data;
    },
  });
  const roomCampuses = useQuery({
    queryKey: ["room-filter-campuses", filterSchoolId],
    enabled: kind === "ROOM" && !!filterSchoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/ROOM/campuses",
        { signal, params: { query: { schoolId: filterSchoolId! } } },
      );
      if (!response.ok || !data) throw new Error("无法读取校区范围");
      return data;
    },
  });
  const employeeFilterSchoolId = schoolId ?? employeeFilters.schoolId;
  function employeeOptionQuery(
    type: "SCHOOL" | "CAMPUS" | "DEPARTMENT",
    enabled: boolean,
    school?: string,
  ) {
    return {
      queryKey: [
        "employee-filter-options",
        type,
        school ?? "all",
        employeeOptionSearch[type],
      ],
      enabled,
      queryFn: async ({ signal }: { signal: AbortSignal }) => {
        const { data, response } = await api.GET(
          "/api/organization/resources/{kind}/options",
          {
            signal,
            params: {
              path: { kind: "EMPLOYEE" },
              query: {
                type,
                schoolId: type === "SCHOOL" ? undefined : school,
                search: employeeOptionSearch[type],
              },
            },
          },
        );
        if (!response.ok || !data) throw new Error("无法读取员工筛选选项");
        return data;
      },
    };
  }
  const employeeSchools = useQuery(
    employeeOptionQuery(
      "SCHOOL",
      kind === "EMPLOYEE" && !schoolId && !!capability.data,
    ),
  );
  const employeeCampuses = useQuery(
    employeeOptionQuery(
      "CAMPUS",
      kind === "EMPLOYEE" && !!capability.data && !!employeeFilterSchoolId,
      employeeFilterSchoolId,
    ),
  );
  const employeeDepartments = useQuery(
    employeeOptionQuery(
      "DEPARTMENT",
      kind === "EMPLOYEE" && !!capability.data && !!employeeFilterSchoolId,
      employeeFilterSchoolId,
    ),
  );
  const teacherFilterSchoolId = schoolId ?? teacherFilters.schoolId;
  const teacherSchools = useQuery({
    queryKey: ["teacher-filter-schools", teacherSchoolSearch],
    enabled: kind === "TEACHER" && !schoolId && !!capability.data,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/{kind}/options",
        {
          signal,
          params: {
            path: { kind: "TEACHER" },
            query: { type: "SCHOOL", search: teacherSchoolSearch },
          },
        },
      );
      if (!response.ok || !data) throw new Error("无法读取教师学校筛选项");
      return data;
    },
  });
  const list = useQuery({
    queryKey: [
      "resources",
      kind,
      schoolId ?? "all",
      page,
      kind === "ROOM"
        ? roomFilters
        : kind === "EMPLOYEE"
          ? employeeFilters
          : kind === "TEACHER"
            ? teacherFilters
            : null,
    ],
    enabled: !!capability.data && !capability.error,
    queryFn: async ({ signal }) => {
      const query =
        kind === "ROOM"
          ? {
              page,
              size: 20,
              schoolId: schoolId ?? roomFilters.schoolId,
              search: roomFilters.search || undefined,
              campusId: roomFilters.campusId,
              active: roomFilters.active,
              capacityStatus: roomFilters.capacityStatus,
              campusMissing: roomFilters.campusMissing,
            }
          : kind === "EMPLOYEE"
            ? {
                page,
                size: 20,
                schoolId: schoolId ?? employeeFilters.schoolId,
                search: employeeFilters.search || undefined,
                campusId: employeeFilters.campusId,
                departmentId: employeeFilters.departmentId,
                type: employeeFilters.type,
                active: employeeFilters.active,
                accountLinked: employeeFilters.accountLinked,
              }
            : kind === "TEACHER"
              ? {
                  page,
                  size: 20,
                  schoolId: teacherFilterSchoolId,
                  search: teacherFilters.search || undefined,
                  type: teacherFilters.type,
                  active: teacherFilters.active,
                }
              : { page, size: 20, schoolId };
      const { data, response } = await api.GET(
        "/api/organization/resources/{kind}",
        { signal, params: { path: { kind }, query } },
      );
      if (!response.ok || !data)
        throw new Error("无法读取资源，请核对当前权限");
      return data;
    },
  });
  const writable = (capability.data?.editableSchoolIds ?? []).filter(
    (id) => !schoolId || id === schoolId,
  );
  function clearSelection() {
    setEmployeeSelection([]);
    setTeacherSelection([]);
    setRoomSelection([]);
  }
  function changeFilters(next: RoomFilters) {
    setPage(0);
    setRoomSelection([]);
    setRoomFilters(next);
  }
  function changeEmployeeFilters(next: EmployeeFilters) {
    setPage(0);
    setEmployeeSelection([]);
    setEmployeeFilters(next);
  }
  function changeTeacherFilters(next: TeacherFilters) {
    setPage(0);
    setTeacherSelection([]);
    setTeacherFilters(next);
  }
  function employeeOptionSearchProps(type: "SCHOOL" | "CAMPUS" | "DEPARTMENT") {
    return {
      filterOption: false,
      onSearch: (value: string) =>
        setEmployeeOptionSearch((current) => ({
          ...current,
          [type]: value,
        })),
    };
  }
  function close() {
    if (!busy && !locked) {
      setOpen(false);
      setSelected(undefined);
    }
  }

  if (capability.isPending)
    return (
      <PageState
        title={labels[kind]}
        description={`正在确认当前账号的${labels[kind]}权限…`}
        loading
      />
    );
  if (capability.error)
    return (
      <PageState
        title={labels[kind]}
        stateTitle={`无法读取${labels[kind]}权限`}
        stateHint={capability.error.message}
        action={<Button onClick={() => void capability.refetch()}>重试</Button>}
      />
    );
  if (list.error)
    return (
      <PageState
        title={labels[kind]}
        stateTitle={`${labels[kind]}列表加载失败`}
        stateHint={list.error.message}
        action={<Button onClick={() => void list.refetch()}>重试</Button>}
      />
    );

  const addButton = (
    <Button
      type="primary"
      disabled={!writable.length || !!capability.error}
      onClick={() => {
        setSelected(undefined);
        setOpen(true);
      }}
    >
      新增{labels[kind]}
    </Button>
  );
  const refreshButton = (
    <Button
      onClick={() => {
        clearSelection();
        void list.refetch();
      }}
      loading={list.isFetching}
      disabled={!capability.data}
    >
      刷新
    </Button>
  );
  const formModal = (
    <Modal
      title={`${selected ? "编辑" : "新增"}${labels[kind]}`}
      open={open}
      onCancel={close}
      closable={!busy && !locked}
      mask={{ closable: !busy && !locked }}
      keyboard={!busy && !locked}
      footer={null}
      destroyOnHidden
    >
      {open ? (
        <ResourceForm
          kind={kind}
          schoolId={schoolId}
          selected={selected}
          onBusy={setBusy}
          onLocked={setLocked}
          onSaved={() => {
            setOpen(false);
            setSelected(undefined);
            setLocked(false);
            void list.refetch();
          }}
          onCancel={close}
        />
      ) : null}
    </Modal>
  );
  const roomFilterBar =
    kind === "ROOM" ? (
      <Space wrap>
        <Input.Search
          allowClear
          aria-label="搜索教室名称或编码"
          placeholder="按名称或编码检索"
          defaultValue={roomFilters.search}
          onSearch={(value) =>
            changeFilters({ ...roomFilters, search: value.trim() || undefined })
          }
          style={{ width: 220 }}
          disabled={list.isFetching}
        />
        {!schoolId ? (
          <Select
            allowClear
            showSearch
            aria-label="按学校筛选"
            optionFilterProp="label"
            placeholder="全部学校"
            style={{ width: 180 }}
            value={roomFilters.schoolId}
            options={(roomSchools.data ?? []).map((item) => ({
              value: item.id!,
              label: item.name!,
            }))}
            onChange={(value) =>
              changeFilters({
                ...roomFilters,
                schoolId: value,
                campusId: undefined,
              })
            }
          />
        ) : null}
        <Select
          allowClear
          showSearch
          aria-label="按校区筛选"
          optionFilterProp="label"
          placeholder="全部校区"
          style={{ width: 180 }}
          value={roomFilters.campusId}
          disabled={!filterSchoolId}
          options={(roomCampuses.data ?? []).map((item) => ({
            value: item.id!,
            label: item.name!,
          }))}
          onChange={(value) =>
            changeFilters({ ...roomFilters, campusId: value })
          }
        />
        <Select
          allowClear
          aria-label="按教室状态筛选"
          placeholder="全部状态"
          style={{ width: 120 }}
          value={roomFilters.active}
          options={[
            { value: true, label: "可用" },
            { value: false, label: "停用" },
          ]}
          onChange={(value) => changeFilters({ ...roomFilters, active: value })}
        />
        <Select
          allowClear
          aria-label="按容量状态筛选"
          placeholder="容量状态"
          style={{ width: 140 }}
          value={roomFilters.capacityStatus}
          options={[
            { value: "MAINTAINED", label: "已维护" },
            { value: "UNMAINTAINED", label: "未维护" },
            { value: "LEGACY_ZERO", label: "旧零值" },
          ]}
          onChange={(value) =>
            changeFilters({ ...roomFilters, capacityStatus: value })
          }
        />
        <Select
          allowClear
          aria-label="按校区归属筛选"
          placeholder="校区归属"
          style={{ width: 140 }}
          value={
            roomFilters.campusMissing == null
              ? undefined
              : roomFilters.campusMissing
                ? "MISSING"
                : "ASSIGNED"
          }
          options={[
            { value: "MISSING", label: "旧缺校区" },
            { value: "ASSIGNED", label: "已归属" },
          ]}
          onChange={(value) =>
            changeFilters({
              ...roomFilters,
              campusMissing: value == null ? undefined : value === "MISSING",
            })
          }
        />
        <Button
          onClick={() => changeFilters({})}
          disabled={
            !roomFilters.search &&
            !roomFilters.schoolId &&
            !roomFilters.campusId &&
            roomFilters.active == null &&
            !roomFilters.capacityStatus &&
            roomFilters.campusMissing == null
          }
        >
          重置
        </Button>
      </Space>
    ) : null;
  const employeeFilterBar =
    kind === "EMPLOYEE" ? (
      <Space wrap>
        <Input.Search
          allowClear
          key={employeeFilters.search ?? ""}
          aria-label="搜索员工名称、编码或工号"
          placeholder="按名称、编码或工号检索"
          defaultValue={employeeFilters.search}
          onSearch={(value) =>
            changeEmployeeFilters({
              ...employeeFilters,
              search: value.trim() || undefined,
            })
          }
          style={{ width: 240 }}
          disabled={list.isFetching}
        />
        {!schoolId ? (
          <Select
            allowClear
            showSearch
            aria-label="按学校筛选"
            placeholder="全部学校"
            style={{ width: 180 }}
            value={employeeFilters.schoolId}
            options={(employeeSchools.data ?? []).map((item) => ({
              value: item.id!,
              label: item.name!,
            }))}
            {...employeeOptionSearchProps("SCHOOL")}
            onChange={(value) =>
              changeEmployeeFilters({
                ...employeeFilters,
                schoolId: value,
                campusId: undefined,
                departmentId: undefined,
              })
            }
          />
        ) : null}
        <Select
          allowClear
          showSearch
          aria-label="按校区筛选"
          placeholder="全部校区"
          style={{ width: 180 }}
          value={employeeFilters.campusId}
          disabled={!employeeFilterSchoolId}
          options={(employeeCampuses.data ?? []).map((item) => ({
            value: item.id!,
            label: item.name!,
          }))}
          {...employeeOptionSearchProps("CAMPUS")}
          onChange={(value) =>
            changeEmployeeFilters({ ...employeeFilters, campusId: value })
          }
        />
        <Select
          allowClear
          showSearch
          aria-label="按部门筛选"
          placeholder="全部部门"
          style={{ width: 180 }}
          value={employeeFilters.departmentId}
          disabled={!employeeFilterSchoolId}
          options={(employeeDepartments.data ?? []).map((item) => ({
            value: item.id!,
            label: item.name!,
          }))}
          {...employeeOptionSearchProps("DEPARTMENT")}
          onChange={(value) =>
            changeEmployeeFilters({ ...employeeFilters, departmentId: value })
          }
        />
        <Select
          allowClear
          aria-label="按员工类型筛选"
          placeholder="全部类型"
          style={{ width: 140 }}
          value={employeeFilters.type}
          options={typeOptions("EMPLOYEE")}
          onChange={(value) =>
            changeEmployeeFilters({ ...employeeFilters, type: value })
          }
        />
        <Select
          allowClear
          aria-label="按员工状态筛选"
          placeholder="全部状态"
          style={{ width: 120 }}
          value={employeeFilters.active}
          options={[
            { value: true, label: "启用" },
            { value: false, label: "停用" },
          ]}
          onChange={(value) =>
            changeEmployeeFilters({ ...employeeFilters, active: value })
          }
        />
        <Select
          allowClear
          aria-label="按账号关联状态筛选"
          placeholder="全部开户状态"
          style={{ width: 140 }}
          value={employeeFilters.accountLinked}
          options={[
            { value: false, label: "未开户" },
            { value: true, label: "已开户" },
          ]}
          onChange={(value) =>
            changeEmployeeFilters({ ...employeeFilters, accountLinked: value })
          }
        />
        <Button
          onClick={() => changeEmployeeFilters({})}
          disabled={
            !employeeFilters.search &&
            !employeeFilters.schoolId &&
            !employeeFilters.campusId &&
            !employeeFilters.departmentId &&
            !employeeFilters.type &&
            employeeFilters.active == null &&
            employeeFilters.accountLinked == null
          }
        >
          重置
        </Button>
      </Space>
    ) : null;
  const teacherFilterBar =
    kind === "TEACHER" ? (
      <Space wrap>
        <Input.Search
          allowClear
          key={teacherFilters.search ?? ""}
          aria-label="搜索教师名称或编码"
          placeholder="按名称或编码检索"
          defaultValue={teacherFilters.search}
          onSearch={(value) =>
            changeTeacherFilters({
              ...teacherFilters,
              search: value.trim() || undefined,
            })
          }
          style={{ width: 220 }}
          disabled={list.isFetching}
        />
        {!schoolId ? (
          <Select
            allowClear
            showSearch
            aria-label="按学校筛选教师"
            optionFilterProp="label"
            placeholder="全部学校"
            style={{ width: 180 }}
            value={teacherFilters.schoolId}
            options={(teacherSchools.data ?? []).map((item) => ({
              value: item.id!,
              label: item.name!,
            }))}
            filterOption={false}
            onSearch={setTeacherSchoolSearch}
            onChange={(value) =>
              changeTeacherFilters({ ...teacherFilters, schoolId: value })
            }
          />
        ) : null}
        <Select
          allowClear
          aria-label="按教师类型筛选"
          placeholder="全部类型"
          style={{ width: 150 }}
          value={teacherFilters.type}
          options={typeOptions("TEACHER")}
          onChange={(value) =>
            changeTeacherFilters({ ...teacherFilters, type: value })
          }
        />
        <Select
          allowClear
          aria-label="按教师状态筛选"
          placeholder="全部状态"
          style={{ width: 120 }}
          value={teacherFilters.active}
          options={[
            { value: true, label: "启用" },
            { value: false, label: "停用" },
          ]}
          onChange={(value) =>
            changeTeacherFilters({ ...teacherFilters, active: value })
          }
        />
        <Button
          onClick={() => changeTeacherFilters({})}
          disabled={
            !teacherFilters.search &&
            !teacherFilters.schoolId &&
            !teacherFilters.type &&
            teacherFilters.active == null
          }
        >
          重置
        </Button>
      </Space>
    ) : null;
  const teacherSettingsSchoolId = schoolId ?? teacherFilters.schoolId;
  const teacherCourseCheckButton =
    kind === "TEACHER" ? (
      <Button
        disabled={
          !teacherSettingsSchoolId ||
          !writable.includes(teacherSettingsSchoolId)
        }
        onClick={() => setCourseCheckOpen(true)}
      >
        学校资质校验
      </Button>
    ) : null;
  const teacherCourseCheckDialog =
    kind === "TEACHER" ? (
      <TeacherCourseCheckDialog
        open={courseCheckOpen}
        schoolId={teacherSettingsSchoolId}
        onClose={() => setCourseCheckOpen(false)}
        onSaved={() => void list.refetch()}
      />
    ) : null;
  const teacherSelectionMaintainable =
    !!teacherSelection.length &&
    teacherSelection.every(
      (row) => !!row.schoolId && writable.includes(row.schoolId),
    );
  const teacherCourseBatchButton =
    kind === "TEACHER" ? (
      <Button
        disabled={
          !teacherSelectionMaintainable || teacherSelection.length > 100
        }
        onClick={() => setTeacherCourseBatchOpen(true)}
      >
        批量增减可授课程
        {teacherSelection.length ? `（${teacherSelection.length}）` : ""}
      </Button>
    ) : null;
  const teacherCourseBatchDialog =
    kind === "TEACHER" ? (
      <TeacherCourseBatchDialog
        open={teacherCourseBatchOpen}
        schoolId={teacherSelection[0]?.schoolId}
        teachers={teacherSelection}
        onClose={() => {
          setTeacherCourseBatchOpen(false);
          setTeacherSelection([]);
        }}
        onSaved={() => {
          void list.refetch();
        }}
      />
    ) : null;
  const teacherShareButton =
    kind === "TEACHER" ? (
      <Button
        disabled={
          teacherSelection.length !== 1 || !teacherSelectionMaintainable
        }
        onClick={() => setTeacherShareOpen(true)}
      >
        跨校共享
        {teacherSelection.length ? `（${teacherSelection.length}）` : ""}
      </Button>
    ) : null;
  const teacherShareDialog =
    kind === "TEACHER" ? (
      <TeacherShareDialog
        open={teacherShareOpen}
        teacher={
          teacherSelection.length === 1 ? teacherSelection[0] : undefined
        }
        onClose={() => setTeacherShareOpen(false)}
        onSaved={() => void list.refetch()}
      />
    ) : null;
  // 容量和生命周期两个批量入口共用同一份同校、可写校验：跨校或不可维护学校不能打开或提交。
  const roomSelectionMaintainable =
    !!roomSelection.length &&
    roomSelection.every(
      (row) => !!row.schoolId && writable.includes(row.schoolId),
    ) &&
    new Set(roomSelection.map((row) => row.schoolId)).size === 1;
  const roomBatchButton =
    kind === "ROOM" ? (
      <Button
        disabled={!roomSelectionMaintainable}
        onClick={() => setBatchOpen(true)}
      >
        批量维护{roomSelection.length ? `（${roomSelection.length}）` : ""}
      </Button>
    ) : null;
  const roomLifecycleButton =
    kind === "ROOM" ? (
      <Button
        disabled={!roomSelectionMaintainable}
        onClick={() => setLifecycleOpen(true)}
      >
        生命周期维护（启停与有效期）
        {roomSelection.length ? `（${roomSelection.length}）` : ""}
      </Button>
    ) : null;
  const roomBatchDialog =
    kind === "ROOM" ? (
      <RoomBatchDialog
        open={batchOpen}
        rooms={roomSelection}
        onClose={() => setBatchOpen(false)}
        onSaved={() => {
          // 成功和部分成功都只刷新列表，保留弹窗里的确认结果与失败续办入口。
          setRoomSelection([]);
          void list.refetch();
        }}
      />
    ) : null;
  const roomLifecycleDialog =
    kind === "ROOM" ? (
      <RoomLifecycleDialog
        open={lifecycleOpen}
        rooms={roomSelection}
        writableSchoolIds={writable}
        onClose={() => setLifecycleOpen(false)}
        onSaved={() => {
          // 成功和部分成功都刷新列表；弹窗自己保留逐项结果和失败续办入口。
          setRoomSelection([]);
          void list.refetch();
        }}
      />
    ) : null;
  // 员工批量只接受显式勾选、同校且当前可维护的员工；上限由服务端再次校验。
  const employeeSelectionMaintainable =
    kind === "EMPLOYEE" &&
    employeeSelection.length > 0 &&
    employeeSelection.length <= 100 &&
    employeeSelection.every(
      (row) => !!row.schoolId && writable.includes(row.schoolId),
    ) &&
    new Set(employeeSelection.map((row) => row.schoolId)).size === 1;
  const employeeBatchButton =
    kind === "EMPLOYEE" ? (
      <Button
        disabled={!employeeSelectionMaintainable}
        onClick={() => setAssignmentOpen(true)}
      >
        批量改校区/部门
        {employeeSelection.length ? `（${employeeSelection.length}）` : ""}
      </Button>
    ) : null;
  const employeeAssignmentDialog =
    kind === "EMPLOYEE" ? (
      <EmployeeAssignmentDialog
        open={assignmentOpen}
        employees={employeeSelection}
        onClose={() => setAssignmentOpen(false)}
        onSaved={() => {
          // 成功和部分成功都刷新列表；弹窗保留逐项结果与失败续办入口。
          setEmployeeSelection([]);
          void list.refetch();
        }}
      />
    ) : null;
  const employeeStatusTargetActive =
    employeeSelection.length > 0 && employeeSelection.every((row) => row.active)
      ? false
      : employeeSelection.length > 0 &&
          employeeSelection.every((row) => row.active === false)
        ? true
        : undefined;
  const employeeStatusButton =
    kind === "EMPLOYEE" ? (
      <Button
        disabled={
          !employeeSelectionMaintainable ||
          employeeStatusTargetActive === undefined
        }
        title={
          employeeSelection.length > 100
            ? "每批最多选择100名员工"
            : employeeStatusTargetActive === undefined &&
                employeeSelection.length > 0
              ? "请只选择状态相同的员工；启用与停用需要分开操作。"
              : "请选择同一所学校中当前可维护的员工"
        }
        onClick={() => setEmployeeStatusOpen(true)}
      >
        {employeeStatusTargetActive === undefined
          ? "批量启停"
          : employeeStatusTargetActive
            ? "批量启用/复聘"
            : "批量停用"}
        {employeeSelection.length ? `（${employeeSelection.length}）` : ""}
      </Button>
    ) : null;
  const employeeStatusDialog =
    kind === "EMPLOYEE" ? (
      <EmployeeStatusBatchDialog
        open={employeeStatusOpen}
        employees={employeeSelection}
        onClose={() => {
          setEmployeeStatusOpen(false);
          setEmployeeSelection([]);
        }}
        onSaved={() => void list.refetch()}
      />
    ) : null;
  const employeeOnboardingEligible =
    kind === "EMPLOYEE" &&
    employeeSelection.length > 0 &&
    employeeSelection.length <= 20 &&
    employeeSelection.every(
      (row) =>
        row.active &&
        !row.accountLogin &&
        !!row.schoolId &&
        writable.includes(row.schoolId),
    );
  const employeeOnboardingButton =
    kind === "EMPLOYEE" ? (
      <Button
        disabled={!employeeOnboardingEligible}
        title={
          employeeSelection.length > 20
            ? "每批最多选择20名员工"
            : employeeSelection.some((row) => !row.active)
              ? "停用员工不能开户"
              : employeeSelection.some((row) => !!row.accountLogin)
                ? "请只选择未开户员工"
                : "请选择当前可维护学校中的未开户员工"
        }
        onClick={() => setOnboardingOpen(true)}
      >
        批量开户
        {employeeSelection.length ? `（${employeeSelection.length}）` : ""}
      </Button>
    ) : null;
  const employeeOnboardingDialog =
    kind === "EMPLOYEE" ? (
      <EmployeeAccountBatchDialog
        open={onboardingOpen}
        employees={employeeSelection}
        onClose={() => setOnboardingOpen(false)}
        onSaved={() => void list.refetch()}
      />
    ) : null;
  const employeeShareButton =
    kind === "EMPLOYEE" ? (
      <Button
        disabled={!employeeSelectionMaintainable}
        onClick={() => setShareOpen(true)}
      >
        跨校共享
        {employeeSelection.length ? `（${employeeSelection.length}）` : ""}
      </Button>
    ) : null;
  const employeeShareDialog =
    kind === "EMPLOYEE" ? (
      <EmployeeShareDialog
        open={shareOpen}
        employees={employeeSelection}
        onClose={() => setShareOpen(false)}
        onSaved={() => {
          setShareOpen(false);
          setEmployeeSelection([]);
          void list.refetch();
        }}
      />
    ) : null;
  const tableNode = (
    <Table<Resource>
      rowKey="id"
      scroll={{
        x: kind === "EMPLOYEE" ? 1120 : kind === "TEACHER" ? 760 : 1080,
      }}
      rowSelection={
        kind === "ROOM"
          ? {
              selectedRowKeys: roomSelection.map((row) => row.id!),
              onChange: (_, rows) => setRoomSelection(rows),
              preserveSelectedRowKeys: false,
            }
          : kind === "EMPLOYEE"
            ? {
                selectedRowKeys: employeeSelection.map((row) => row.id!),
                onChange: (_, rows) => setEmployeeSelection(rows),
                preserveSelectedRowKeys: false,
              }
            : kind === "TEACHER"
              ? {
                  selectedRowKeys: teacherSelection.map((row) => row.id!),
                  onChange: (_, rows) => setTeacherSelection(rows),
                  preserveSelectedRowKeys: false,
                }
              : undefined
      }
      loading={capability.isPending || list.isFetching}
      dataSource={
        capability.error || list.error ? [] : (list.data?.items ?? [])
      }
      columns={[
        ...(kind === "ROOM"
          ? [
              {
                title: "编码",
                dataIndex: "code",
                render: (value: string | null) => value ?? "—",
              },
              { title: "名称", dataIndex: "name" },
              ...(embedded ? [] : [{ title: "学校", dataIndex: "schoolName" }]),
              {
                title: "校区",
                dataIndex: "campusName",
                render: (value: string | null) =>
                  value ?? <StatusTag tone="warn">未归属</StatusTag>,
              },
              {
                title: "有效期",
                key: "effective",
                render: (_: unknown, row: Resource) => {
                  const text = effectivePeriodLabel(
                    row.effectiveFrom,
                    row.effectiveTo,
                    row.effectiveStatus,
                  );
                  return row.effectiveStatus === "INCOMPLETE" ? (
                    <StatusTag tone="warn">{text}</StatusTag>
                  ) : (
                    text
                  );
                },
              },
              {
                title: "容量",
                dataIndex: "capacity",
                render: (value: number | null) =>
                  value == null ? (
                    <StatusTag tone="warn">未维护</StatusTag>
                  ) : value === 0 ? (
                    <Space size={4}>
                      <StatusTag tone="warn">旧零值</StatusTag>0
                    </Space>
                  ) : (
                    value
                  ),
              },
            ]
          : [
              { title: "名称", dataIndex: "name" },
              ...(embedded ? [] : [{ title: "学校", dataIndex: "schoolName" }]),
              {
                title: "编码",
                dataIndex: "code",
                render: (value: string | null) => value ?? "—",
              },
              ...(kind === "EMPLOYEE"
                ? [
                    {
                      title: "校区",
                      dataIndex: "campusName",
                      render: (value: string | null) =>
                        value ?? <StatusTag tone="warn">未归属</StatusTag>,
                    },
                  ]
                : []),
              {
                title: kind === "EMPLOYEE" ? "员工类型" : "教师类型",
                dataIndex: "type",
                render: (value: string) => typeLabel(kind, value),
              },
            ]),
        ...(kind === "EMPLOYEE"
          ? [
              {
                title: "登录账号",
                dataIndex: "accountLogin",
                render: (value: string | null) =>
                  value ?? <StatusTag tone="neutral">未开通</StatusTag>,
              },
              {
                title: "教师",
                dataIndex: "teacherId",
                render: (value: string | null) => (value ? "是" : "—"),
              },
            ]
          : []),
        ...(kind === "TEACHER"
          ? [
              {
                title: "对应员工",
                dataIndex: "employeeName",
                render: (value: string | null) => value ?? "—",
              },
            ]
          : []),
        {
          title: "状态",
          dataIndex: "active",
          render: (active: boolean) =>
            active ? (
              <StatusTag tone="ok">可用</StatusTag>
            ) : (
              <StatusTag tone="neutral">停用</StatusTag>
            ),
        },
        {
          title: "操作",
          width: kind === "EMPLOYEE" ? 380 : kind === "TEACHER" ? 220 : 96,
          render: (_: unknown, row: Resource) => (
            <Space wrap>
              {kind === "EMPLOYEE" ? (
                <PersonDetail row={row} onSaved={() => void list.refetch()} />
              ) : null}
              <Button
                disabled={!row.schoolId || !writable.includes(row.schoolId)}
                onClick={() => {
                  setSelected(row);
                  setOpen(true);
                }}
              >
                编辑
              </Button>
              {kind === "TEACHER" ? (
                <ResourceDetails
                  row={row}
                  mode="qualification"
                  onSaved={() => void list.refetch()}
                />
              ) : null}
              {kind === "EMPLOYEE" ? (
                <>
                  <ResourceDetails
                    row={row}
                    mode="personnel"
                    onSaved={() => void list.refetch()}
                  />
                  <ResourceDetails
                    row={row}
                    mode="account-link"
                    onSaved={() => void list.refetch()}
                  />
                  <ResourceDetails
                    row={row}
                    mode="external"
                    onSaved={() => void list.refetch()}
                  />
                  <PersonnelAttachments row={row} />
                </>
              ) : null}
            </Space>
          ),
        },
      ]}
      pagination={false}
      locale={{ emptyText: "当前范围内暂无资料" }}
    />
  );
  const footerNode = list.isPending ? null : (
    <TableFooter
      total={list.data?.total ?? 0}
      page={page}
      pageSize={20}
      onChange={(next) => {
        setPage(next);
        // 翻页后上一页的勾选不再展示；批量操作只提交当前显式可见选择。
        clearSelection();
      }}
      unit={kind === "ROOM" ? "间教室" : `名${labels[kind]}`}
      noun={labels[kind]}
    />
  );

  if (embedded)
    return (
      <>
        <Toolbar>
          {addButton}
          {employeeOnboardingButton}
          {employeeBatchButton}
          {employeeStatusButton}
          {employeeShareButton}
          {teacherCourseBatchButton}
          {teacherShareButton}
          {teacherCourseCheckButton}
          {roomBatchButton}
          {roomLifecycleButton}
          {refreshButton}
        </Toolbar>
        {employeeFilterBar}
        {teacherFilterBar}
        {roomFilterBar}
        {tableNode}
        {footerNode}
        {formModal}
        {employeeOnboardingDialog}
        {employeeAssignmentDialog}
        {employeeStatusDialog}
        {employeeShareDialog}
        {teacherCourseCheckDialog}
        {teacherCourseBatchDialog}
        {teacherShareDialog}
        {roomBatchDialog}
        {roomLifecycleDialog}
      </>
    );

  return (
    <Page>
      <PageHeader
        title={labels[kind]}
        description={
          kind === "EMPLOYEE"
            ? "员工按学校维护；可绑定登录账号、维护资质附件与外部资料。停用只影响后续选择，历史业务保留。"
            : kind === "TEACHER"
              ? "教师按学校维护；可对应一名员工并维护授课资质。停用后不再参与新排课。"
              : "按校区、编码和容量查找教室。调整容量、启停状态或有效期前，请先预览对未来课次的影响。"
        }
        actions={
          <>
            {addButton}
            {employeeOnboardingButton}
            {employeeBatchButton}
            {employeeStatusButton}
            {employeeShareButton}
            {teacherCourseBatchButton}
            {teacherShareButton}
            {teacherCourseCheckButton}
            {roomBatchButton}
            {roomLifecycleButton}
            {refreshButton}
          </>
        }
      />
      <Panel ariaLabel={`${labels[kind]}列表`} footer={footerNode}>
        {employeeFilterBar}
        {teacherFilterBar}
        {roomFilterBar}
        {tableNode}
      </Panel>
      {formModal}
      {employeeOnboardingDialog}
      {employeeAssignmentDialog}
      {employeeStatusDialog}
      {employeeShareDialog}
      {teacherCourseCheckDialog}
      {teacherCourseBatchDialog}
      {teacherShareDialog}
      {roomBatchDialog}
      {roomLifecycleDialog}
    </Page>
  );
}

/** 初次提交的完整载荷；结果未知或部分失败时原样重放，服务端只续办未成功项。 */
type AssignmentPayload = {
  requestId: string;
  schoolId: string;
  employees: { employeeId: string; expectedVersion: number }[];
  campusSelected: boolean;
  campusId?: string;
  departmentSelected: boolean;
  departmentId?: string;
  expectedCount: number;
};

/**
 * 所选员工的批量校区/部门归属。
 *
 * <p>只提交操作人明确勾选的字段：勾选但未选目标表示清空，未勾选表示保持原值。弹窗先展示员工范围、目标值和人数，
 * 确认后才提交；部分失败保留成功项并允许原样重试，服务端不会再次变更已成功员工。
 */
function EmployeeAssignmentDialog({
  open,
  employees,
  onClose,
  onSaved,
}: {
  open: boolean;
  employees: Resource[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [scopeEmployees, setScopeEmployees] = useState<Resource[]>(employees);
  const [changeCampus, setChangeCampus] = useState(false),
    [campusId, setCampusId] = useState<string>(),
    [changeDepartment, setChangeDepartment] = useState(false),
    [departmentId, setDepartmentId] = useState<string>();
  const [saving, setSaving] = useState(false),
    [locked, setLocked] = useState(false),
    [error, setError] = useState(""),
    [result, setResult] = useState<AssignmentResult | null>(null);
  const [optionSearch, setOptionSearch] = useState({
    CAMPUS: "",
    DEPARTMENT: "",
  });
  const requestId = useRef(newRequestId());
  const payload = useRef<AssignmentPayload | null>(null);
  const session = useRef(0);
  const dialogTitleId = useId();
  const schoolId = scopeEmployees[0]?.schoolId;
  const sameSchool =
    !!schoolId && scopeEmployees.every((row) => row.schoolId === schoolId);
  const campuses = useQuery({
    queryKey: [
      "employee-assignment-options",
      schoolId,
      "CAMPUS",
      optionSearch.CAMPUS,
    ],
    enabled: open && !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/{kind}/options",
        {
          signal,
          params: {
            path: { kind: "EMPLOYEE" },
            query: {
              type: "CAMPUS",
              schoolId: schoolId!,
              search: optionSearch.CAMPUS,
            },
          },
        },
      );
      if (!response.ok || !data) throw new Error("无法读取本校校区");
      return data;
    },
  });
  const departments = useQuery({
    queryKey: [
      "employee-assignment-options",
      schoolId,
      "DEPARTMENT",
      optionSearch.DEPARTMENT,
    ],
    enabled: open && !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/{kind}/options",
        {
          signal,
          params: {
            path: { kind: "EMPLOYEE" },
            query: {
              type: "DEPARTMENT",
              schoolId: schoolId!,
              search: optionSearch.DEPARTMENT,
            },
          },
        },
      );
      if (!response.ok || !data) throw new Error("无法读取本校部门");
      return data;
    },
  });

  useEffect(() => {
    session.current += 1;
    if (!open) return;
    setScopeEmployees(employees);
    setChangeCampus(false);
    setCampusId(undefined);
    setChangeDepartment(false);
    setDepartmentId(undefined);
    setSaving(false);
    setLocked(false);
    setError("");
    setResult(null);
    setOptionSearch({ CAMPUS: "", DEPARTMENT: "" });
    requestId.current = newRequestId();
    payload.current = null;
    return () => {
      session.current += 1;
    };
  }, [open]);

  function close() {
    if (saving || locked) return;
    session.current += 1;
    onClose();
  }

  function optionName(
    items: components["schemas"]["ResourceOption"][] | undefined,
    id?: string,
  ) {
    return (items ?? []).find((item) => item.id === id)?.name;
  }

  function buildPayload(): AssignmentPayload | null {
    if (!sameSchool || !schoolId) {
      setError("批量归属只能选择同一所学校的员工。");
      return null;
    }
    if (!changeCampus && !changeDepartment) {
      setError("请先勾选要修改的校区或部门。");
      return null;
    }
    return {
      requestId: requestId.current,
      schoolId,
      employees: scopeEmployees.map((row) => ({
        employeeId: row.id!,
        expectedVersion: row.version ?? 0,
      })),
      campusSelected: changeCampus,
      campusId: changeCampus ? campusId : undefined,
      departmentSelected: changeDepartment,
      departmentId: changeDepartment ? departmentId : undefined,
      expectedCount: scopeEmployees.length,
    };
  }

  async function submit(frozen: AssignmentPayload) {
    if (saving) return;
    const sessionAtStart = session.current;
    setSaving(true);
    setError("");
    try {
      const token = await csrf();
      if (sessionAtStart !== session.current) return;
      const { data, error, response } = await api.POST(
        "/api/organization/resources/EMPLOYEE/batch-assignment",
        {
          headers: { [token.headerName!]: token.token! },
          body: frozen,
        },
      );
      if (sessionAtStart !== session.current) return;
      if (!response.ok || !data) {
        const status = response.status;
        const code = (error as { code?: string } | undefined)?.code;
        if (status >= 500 || status === 408) {
          setLocked(true);
          setError(
            "提交结果尚未确认（不是确定失败），可继续点击“重试相同请求”核对逐项结果。",
          );
        } else {
          payload.current = null;
          requestId.current = newRequestId();
          setLocked(false);
          setError(
            status === 403 || code === "ACCESS_DENIED"
              ? "权限已撤销或目标归属不可用，本次未执行；请刷新后重新选择。"
              : code === "DEPARTMENT_INACTIVE"
                ? "目标部门已停用，请选择可用部门。"
                : code === "IDEMPOTENCY_MISMATCH"
                  ? "请求参数已变化，请关闭后重新确认。"
                  : "批量归属被拒绝，请核对目标值和员工范围后重试。",
          );
        }
        return;
      }
      setResult(data);
      setLocked(false);
      onSaved();
    } catch {
      if (sessionAtStart !== session.current) return;
      setLocked(true);
      setError(
        "提交结果尚未确认（不是确定失败），可继续点击“重试相同请求”核对逐项结果。",
      );
    } finally {
      if (sessionAtStart === session.current) setSaving(false);
    }
  }

  function confirm() {
    if (saving) return;
    if (locked || result) {
      if (!payload.current) {
        setError("没有可重放的原始请求，请关闭后重新选择。");
        return;
      }
      void submit(payload.current);
      return;
    }
    const frozen = buildPayload();
    if (!frozen) return;
    payload.current = frozen;
    void submit(frozen);
  }

  const failed = result?.items?.filter((item) => !item.ok) ?? [];
  const campusTarget = changeCampus
    ? campusId
      ? (optionName(campuses.data, campusId) ?? "已选校区")
      : "清空校区"
    : "保持不变";
  const departmentTarget = changeDepartment
    ? departmentId
      ? (optionName(departments.data, departmentId) ?? "已选部门")
      : "清空部门"
    : "保持不变";
  const bindDialogTitle = useCallback(
    (node: HTMLDivElement | null) => {
      if (!node) return;
      const title = node.querySelector<HTMLElement>(".ant-modal-title");
      if (!title) return;
      // Ant Design 6 在测试环境把组件内部 useId 固定为 test-id；本页直接渲染的筛选下拉没有
      // Form.Item 注入的字段 id，也会占用 test-id。若沿用默认 aria-labelledby，弹窗的可访问
      // 名称会解析到排在前面的筛选输入框，而不是真正可见的标题。这里给标题一个稳定 id 并重建
      // 关联，保证按标题定位、朗读和自动化测试查询都指向本弹窗。
      title.id = dialogTitleId;
      node.setAttribute("aria-labelledby", dialogTitleId);
    },
    [dialogTitleId],
  );

  return (
    <Modal
      panelRef={bindDialogTitle}
      title={`批量改校区/部门 ${scopeEmployees.length} 名员工`}
      open={open}
      onCancel={close}
      closable={!saving && !locked}
      keyboard={!saving && !locked}
      mask={{ closable: !saving && !locked }}
      width={900}
      destroyOnHidden
      footer={
        result ? (
          <>
            {(failed.length || locked) && payload.current ? (
              <Button type="primary" loading={saving} onClick={confirm}>
                重试相同请求（只续办失败项）
              </Button>
            ) : null}
            <Button onClick={close} disabled={saving || locked}>
              关闭
            </Button>
          </>
        ) : (
          <>
            <Button onClick={close} disabled={saving || locked}>
              取消
            </Button>
            <Button
              type="primary"
              loading={saving}
              onClick={confirm}
              disabled={
                saving ||
                !sameSchool ||
                (!changeCampus && !changeDepartment) ||
                (locked && !payload.current)
              }
            >
              {locked
                ? "重试相同请求"
                : `确认更新 ${scopeEmployees.length} 名员工`}
            </Button>
          </>
        )
      }
    >
      {!sameSchool ? (
        <Alert
          type="error"
          showIcon
          title="批量归属只能选择同一所学校的员工，请缩小选择范围。"
        />
      ) : null}
      {error ? (
        <Alert type={locked ? "warning" : "error"} showIcon title={error} />
      ) : null}
      {result ? (
        <>
          <Alert
            type={failed.length ? "warning" : "success"}
            showIcon
            title={`共 ${result.scopeCount ?? 0} 名，成功 ${result.succeeded ?? 0} 名，失败 ${result.failed ?? 0} 名。`}
            description={
              failed.length
                ? "已成功员工不会因重试再次变更；服务端只续办未成功项。若失败原因是版本冲突，请关闭后刷新并重新选择。"
                : "目标归属已写入，列表已刷新。"
            }
          />
          <Table<AssignmentItem>
            scroll={{ x: 680 }}
            rowKey="employeeId"
            dataSource={result.items ?? []}
            pagination={false}
            size="small"
            columns={[
              {
                title: "员工",
                dataIndex: "employeeId",
                render: (id: string) =>
                  scopeEmployees.find((row) => row.id === id)?.name ?? id,
              },
              {
                title: "结果",
                dataIndex: "ok",
                render: (ok: boolean) =>
                  ok ? "成功" : "未成功，可重试或重新选择",
              },
              {
                title: "原因",
                dataIndex: "code",
                render: (code: string | null) => code ?? "—",
              },
              {
                title: "版本",
                dataIndex: "version",
                render: (value: number | null) => value ?? "—",
              },
            ]}
          />
        </>
      ) : (
        <Space orientation="vertical" style={{ width: "100%" }} size="middle">
          <Alert
            type="info"
            showIcon
            title={`本次将更新 ${scopeEmployees.length} 名员工；只修改勾选字段，未勾选字段保持原值。`}
          />
          <Table<Resource>
            scroll={{ x: 700 }}
            rowKey="id"
            dataSource={scopeEmployees}
            pagination={false}
            size="small"
            columns={[
              { title: "员工", dataIndex: "name" },
              {
                title: "编码",
                dataIndex: "code",
                render: (value: string | null) => value ?? "—",
              },
              {
                title: "当前校区",
                dataIndex: "campusName",
                render: (value: string | null) => value ?? "未归属",
              },
              {
                title: "当前部门",
                dataIndex: "departmentId",
                render: (value: string | null) =>
                  optionName(departments.data, value ?? undefined) ??
                  (value ? "已设置" : "未设置"),
              },
            ]}
          />
          <Space align="start" wrap>
            <Checkbox
              checked={changeCampus}
              disabled={saving || locked}
              onChange={(event) => setChangeCampus(event.target.checked)}
            >
              修改校区
            </Checkbox>
            <Select
              allowClear
              showSearch
              filterOption={false}
              aria-label="目标校区"
              style={{ minWidth: 220 }}
              value={campusId}
              onChange={setCampusId}
              onSearch={(value) =>
                setOptionSearch((current) => ({ ...current, CAMPUS: value }))
              }
              disabled={!changeCampus || saving || locked}
              placeholder={
                changeCampus ? "不选表示清空校区" : "请先勾选修改校区"
              }
              options={(campuses.data ?? []).map((item) => ({
                value: item.id!,
                label: item.name!,
              }))}
            />
            <Checkbox
              checked={changeDepartment}
              disabled={saving || locked}
              onChange={(event) => setChangeDepartment(event.target.checked)}
            >
              修改部门
            </Checkbox>
            <Select
              allowClear
              showSearch
              filterOption={false}
              aria-label="目标部门"
              style={{ minWidth: 220 }}
              value={departmentId}
              onChange={setDepartmentId}
              onSearch={(value) =>
                setOptionSearch((current) => ({
                  ...current,
                  DEPARTMENT: value,
                }))
              }
              disabled={!changeDepartment || saving || locked}
              placeholder={
                changeDepartment ? "不选表示清空部门" : "请先勾选修改部门"
              }
              options={(departments.data ?? []).map((item) => ({
                value: item.id!,
                label: item.name!,
              }))}
            />
          </Space>
          <Typography.Text type="secondary">
            目标值：校区 {campusTarget}；部门 {departmentTarget}
            。未勾选的字段不会写入，清空也只影响本次勾选的归属。
          </Typography.Text>
        </Space>
      )}
    </Modal>
  );
}

export function ResourceForm({
  kind,
  selected,
  schoolId,
  onBusy,
  onLocked,
  onSaved,
  onCancel,
}: {
  kind: Kind;
  selected?: Resource;
  schoolId?: string;
  onBusy: (value: boolean) => void;
  onLocked: (value: boolean) => void;
  onSaved: () => void;
  onCancel: () => void;
}) {
  const [form] = Form.useForm<Draft>();
  const { permissions, onUnauthorized } = useSession();
  // 直属主管单独走维护端点：它不属于员工资料版本，保存即时生效并写审计。
  const canSupervise =
    kind === "EMPLOYEE" &&
    !!selected &&
    (permissions?.grantedActions?.includes("EMPLOYEE_SUPERVISOR_MAINTAIN") ??
      false);
  const [supervisor, setSupervisor] = useState<SupervisorView | null>(null);
  const [supervisorManagerId, setSupervisorManagerId] = useState<string>();
  const [supervisorLoading, setSupervisorLoading] = useState(false);
  const [supervisorSaving, setSupervisorSaving] = useState(false);
  const [supervisorError, setSupervisorError] = useState("");
  const [supervisorNotice, setSupervisorNotice] = useState("");
  const [searches, setSearches] = useState({
    SCHOOL: "",
    CAMPUS: "",
    DEPARTMENT: "",
    EMPLOYEE: "",
  });
  const searchProps = (type: keyof typeof searches) => ({
    filterOption: false,
    onSearch: (value: string) =>
      setSearches((current) => ({ ...current, [type]: value })),
  });
  const school = Form.useWatch("schoolId", form);
  const active = Form.useWatch("active", form);
  const [busy, setBusy] = useState(false),
    [locked, setLocked] = useState(false),
    [blocked, setBlocked] = useState(false),
    [error, setError] = useState(""),
    [impact, setImpact] = useState<RoomImpact | null>(null),
    [impactValues, setImpactValues] = useState<Draft | null>(null),
    [impactLoading, setImpactLoading] = useState(false),
    [teacherLifecyclePreview, setTeacherLifecyclePreview] =
      useState<TeacherLifecyclePreview | null>(null),
    [offboarding, setOffboarding] = useState<OffboardingPreview | null>(null),
    [offboardingLoading, setOffboardingLoading] = useState(false),
    [offboardingError, setOffboardingError] = useState(""),
    [offboardingNotice, setOffboardingNotice] = useState("");
  const inFlight = useRef(false),
    pending = useRef<Create | null>(null),
    snapshot = useRef(
      selected
        ? {
            id: selected.id!,
            version: selected.version!,
            schoolId: selected.schoolId!,
            capacity: selected.capacity,
            active: selected.active,
          }
        : null,
    );
  const employeeDeactivating =
    kind === "EMPLOYEE" && selected?.active === true && active === false;
  const employeeRehiring =
    kind === "EMPLOYEE" && selected?.active === false && active === true;
  // 预览绑定生成时的员工版本；父组件刷新出更高版本时，旧摘要不能继续指示“可直接停用”。
  const offboardingStale =
    !!offboarding && !!selected && offboarding.version !== selected.version;

  const checkOffboarding = useCallback(
    async (conflict = false) => {
      if (!snapshot.current || kind !== "EMPLOYEE") return;
      setOffboardingLoading(true);
      setOffboardingError("");
      if (!conflict) setOffboardingNotice("");
      try {
        const { data, response } = await api.GET(
          "/api/organization/resources/EMPLOYEE/{id}/offboarding",
          { params: { path: { id: snapshot.current.id } } },
        );
        if (!response.ok || !data) {
          setOffboarding(null);
          setOffboardingError(
            "无法获取停用检查，不能直接停用；请核对员工维护权限后重新检查。",
          );
          return;
        }
        setOffboarding(data);
        if (conflict)
          setOffboardingNotice(
            "服务端刚拒绝了这次停用，已按最新数据刷新阻断摘要；请按处理方向清理后再保存。",
          );
      } catch {
        setOffboarding(null);
        setOffboardingError(
          "停用检查失败，不能直接停用；请检查网络和员工维护权限后重新检查。",
        );
      } finally {
        setOffboardingLoading(false);
      }
    },
    [kind],
  );

  useEffect(() => {
    if (!employeeDeactivating) {
      setOffboarding(null);
      setOffboardingLoading(false);
      setOffboardingError("");
      setOffboardingNotice("");
      return;
    }
    // 状态切为停用时自动拉取；提交仍由服务端在机构锁内复核，不能把预览当凭证。
    void checkOffboarding();
  }, [checkOffboarding, employeeDeactivating, selected?.id, selected?.version]);

  const supervisorEmployeeId = selected?.id;
  const supervisorVersion = selected?.version;

  const loadSupervisor = useCallback(
    async (employeeId: string) => {
      setSupervisorLoading(true);
      setSupervisorError("");
      try {
        const response = await fetch(
          `/api/organization/employees/${encodeURIComponent(employeeId)}/supervisor`,
          { credentials: "same-origin" },
        );
        if (response.status === 401) {
          onUnauthorized();
          return;
        }
        if (!response.ok) {
          setSupervisor(null);
          setSupervisorError("无法读取直属主管，请核对员工查看权限");
          return;
        }
        const data = (await response.json()) as SupervisorView;
        setSupervisor(data);
        setSupervisorManagerId(data.managerEmployeeId ?? undefined);
      } catch {
        setSupervisor(null);
        setSupervisorError("直属主管读取失败，请检查网络后重试");
      } finally {
        setSupervisorLoading(false);
      }
    },
    [onUnauthorized],
  );

  useEffect(() => {
    if (!canSupervise || !supervisorEmployeeId || supervisorVersion == null) {
      setSupervisor(null);
      setSupervisorManagerId(undefined);
      setSupervisorError("");
      setSupervisorNotice("");
      return;
    }
    void loadSupervisor(supervisorEmployeeId);
  }, [canSupervise, loadSupervisor, supervisorEmployeeId, supervisorVersion]);

  async function saveSupervisor() {
    if (!supervisor || !supervisorEmployeeId) return;
    setSupervisorSaving(true);
    setSupervisorError("");
    setSupervisorNotice("");
    try {
      const token = await csrf();
      const response = await fetch(
        `/api/organization/employees/${encodeURIComponent(supervisorEmployeeId)}/supervisor`,
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "content-type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({
            requestId: newRequestId(),
            expectedVersion: supervisor.version,
            managerEmployeeId: supervisorManagerId ?? null,
            reason: "员工详情维护直属主管",
          }),
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        const body = (await response.json().catch(() => null)) as {
          code?: string;
          detail?: string;
        } | null;
        const mapped = body?.code ? SUPERVISOR_ERRORS[body.code] : undefined;
        setSupervisorError(
          mapped ??
            body?.detail ??
            "保存直属主管失败，请核对主管同校在职后重试",
        );
        if (body?.code === "VERSION_CONFLICT")
          void loadSupervisor(supervisorEmployeeId);
        return;
      }
      const data = (await response.json()) as SupervisorView;
      setSupervisor(data);
      setSupervisorManagerId(data.managerEmployeeId ?? undefined);
      setSupervisorNotice(
        data.managerName
          ? `已保存：直属主管 ${data.managerName}`
          : "已保存：无直属主管",
      );
    } catch {
      setSupervisorError("保存直属主管失败，请检查网络后重试");
    } finally {
      setSupervisorSaving(false);
    }
  }

  function useOptions(
    type: "SCHOOL" | "CAMPUS" | "DEPARTMENT" | "EMPLOYEE",
    enabled: boolean,
  ) {
    return useQuery({
      queryKey: ["resource-options", kind, type, school, searches[type]],
      enabled,
      queryFn: async ({ signal }) => {
        const { data, response } = await api.GET(
          "/api/organization/resources/{kind}/options",
          {
            signal,
            params: {
              path: { kind },
              query: {
                type,
                schoolId: type === "SCHOOL" ? undefined : school,
                search: searches[type],
              },
            },
          },
        );
        if (!response.ok || !data)
          throw new Error(
            type === "EMPLOYEE"
              ? "无法读取可关联员工，请核对员工查看权限"
              : "无法读取学校或组织选项",
          );
        return data;
      },
    });
  }
  const schools = useOptions("SCHOOL", !selected),
    campuses = useOptions(
      "CAMPUS",
      !!school && (kind === "EMPLOYEE" || kind === "ROOM"),
    ),
    departments = useOptions("DEPARTMENT", !!school && kind === "EMPLOYEE"),
    employees = useOptions(
      "EMPLOYEE",
      !!school && (kind === "TEACHER" || canSupervise),
    );
  const opts = (items: components["schemas"]["ResourceOption"][] | undefined) =>
    (items ?? []).map((item) => ({ value: item.id!, label: item.name! }));
  function fields(values: Draft) {
    return {
      name: values.name,
      ...(kind === "EMPLOYEE"
        ? {
            campusId: values.campusId,
            departmentId: values.departmentId,
            code: values.code?.trim() || undefined,
            jobNumber: values.jobNumber?.trim() || undefined,
            type: values.type,
          }
        : kind === "TEACHER"
          ? {
              employeeId: values.employeeId,
              code: values.code?.trim() || undefined,
              type: values.type,
            }
          : {
              campusId: values.campusId,
              capacity: values.capacity,
              code: values.code?.trim() || undefined,
            }),
    };
  }
  async function previewCapacity(values: Draft) {
    if (impactLoading || !snapshot.current || values.capacity == null) return;
    setImpactLoading(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/organization/resources/ROOM/batch/preview",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            schoolId: values.schoolId,
            roomIds: [snapshot.current.id],
            capacity: values.capacity,
          },
        },
      );
      if (!response.ok || !data) {
        setError("无法预览容量影响，请核对教室与权限后重试。");
        return;
      }
      const item = data.items?.[0];
      if (!item) {
        setError("预览结果为空，请关闭后刷新核对。");
        return;
      }
      if (!item.impactToken) {
        // 服务端确认没有需要核对的影响时不返回令牌；按同一份表单值直接保存，不额外要求确认。
        setImpact(null);
        setImpactValues(null);
        void save(values, null, true);
        return;
      }
      setImpact(item);
      setImpactValues(values);
    } catch {
      setError("无法获取安全令牌或容量预览，请重试。");
    } finally {
      setImpactLoading(false);
    }
  }

  async function previewTeacherDeactivation(values: Draft, conflict = false) {
    if (impactLoading || !snapshot.current || kind !== "TEACHER") return;
    setImpactLoading(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/organization/teachers/{id}/lifecycle/preview",
        {
          params: { path: { id: snapshot.current.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: snapshot.current.version,
            targetActive: false,
          },
        },
      );
      if (!response.ok || !data) {
        if (response.status === 409) setBlocked(true);
        setError(
          response.status === 409
            ? "教师资料版本已变化，请关闭后重新读取。"
            : "无法检查教师的未来课次，暂不能停用；请核对权限后重试。",
        );
        return;
      }
      if (data.hasAffectedLessons) {
        setTeacherLifecyclePreview(data);
        setError(
          conflict
            ? "保存时发现新增的未来课次，已刷新阻断明细；请先调整课次。"
            : "教师仍有未来课次，须先调整课次后才能停用。",
        );
        return;
      }
      setTeacherLifecyclePreview(null);
      if (!conflict) void save(values, null, true);
    } catch {
      setError("无法获取安全令牌或教师未来课次，请重试。");
    } finally {
      setImpactLoading(false);
    }
  }

  function discardImpact() {
    if (busy) return;
    setImpact(null);
    setImpactValues(null);
  }

  function confirmImpact() {
    // 只提交预览时冻结的表单值和令牌，避免用户在其他位置改表单后把未预览的值带进保存。
    if (!impact || !impactValues) return;
    void save(impactValues, impact.impactToken ?? null, true);
  }

  const offboardingBlocksSave =
    employeeDeactivating &&
    (offboardingLoading ||
      !offboarding ||
      offboardingStale ||
      !offboarding.deactivatable ||
      !!offboardingError);

  async function save(
    values: Draft,
    capacityImpactToken: string | null = null,
    skipImpactPreview = false,
  ) {
    if (inFlight.current || blocked) return;
    if (offboardingBlocksSave) {
      setError("请先完成停用检查并处理全部阻断，再保存停用。");
      return;
    }
    if (
      !skipImpactPreview &&
      kind === "TEACHER" &&
      snapshot.current?.active === true &&
      values.active === false
    ) {
      void previewTeacherDeactivation(values);
      return;
    }
    if (!skipImpactPreview && kind === "ROOM" && snapshot.current) {
      const currentCapacity = snapshot.current.capacity;
      const firstCapacity =
        currentCapacity == null &&
        values.capacity != null &&
        values.capacity > 0;
      const loweringCapacity =
        currentCapacity != null &&
        currentCapacity > 0 &&
        values.capacity != null &&
        values.capacity < currentCapacity;
      if (firstCapacity || loweringCapacity) {
        void previewCapacity(values);
        return;
      }
    }
    inFlight.current = true;
    setBusy(true);
    onBusy(true);
    setError("");
    let sent = false;
    try {
      if (!snapshot.current && !pending.current)
        pending.current = {
          requestId: newRequestId(),
          schoolId: values.schoolId,
          ...fields(values),
          ...(kind === "EMPLOYEE"
            ? { hireDate: values.hireDate?.trim() || undefined }
            : {}),
        };
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      sent = true;
      const result = snapshot.current
        ? await api.POST("/api/organization/resources/{kind}/{id}/update", {
            params: { path: { kind, id: snapshot.current.id } },
            headers,
            body: {
              expectedVersion: snapshot.current.version,
              active: values.active,
              capacityImpactToken: capacityImpactToken ?? undefined,
              ...(kind === "EMPLOYEE" &&
              snapshot.current?.active !== values.active
                ? values.active
                  ? { hireDate: values.hireDate?.trim() || undefined }
                  : {
                      terminationDate:
                        values.terminationDate?.trim() || undefined,
                    }
                : {}),
              ...fields(values),
            },
          })
        : await api.POST("/api/organization/resources/{kind}", {
            params: { path: { kind } },
            headers,
            body: pending.current!,
          });
      if (!result.response.ok) {
        const status = result.response.status,
          code = (result.error as { code?: string } | undefined)?.code;
        if (status >= 500 || status === 408) {
          setImpact(null);
          setImpactValues(null);
          if (snapshot.current) setBlocked(true);
          else {
            setLocked(true);
            onLocked(true);
          }
          setError(
            snapshot.current
              ? "保存结果尚未确认，请关闭后刷新核对。"
              : "创建结果尚未确认，请重试相同请求。",
          );
        } else if (locked) {
          setLocked(false);
          onLocked(false);
          setBlocked(true);
          setError(
            "之前的创建结果仍未确认，请关闭后先核对资源目录，勿直接重复创建。",
          );
        } else if (status === 409 && code === "EMPLOYEE_DEACTIVATION_BLOCKED") {
          // 预览之后可能新增了账号/教师/客户阻断；失败后立即按服务端最新事实刷新摘要。
          setImpact(null);
          setImpactValues(null);
          setError(
            "停用被服务端阻断，已刷新最新检查摘要；请按处理方向清理后再保存。",
          );
          void checkOffboarding(true);
        } else if (status === 409 && code === "TEACHER_HAS_FUTURE_LESSONS") {
          setTeacherLifecyclePreview(null);
          setError("教师仍有未来课次，已刷新检查；请先调整课次后再停用。");
          void previewTeacherDeactivation(form.getFieldsValue(), true);
        } else if (
          status === 409 &&
          (code === "VERSION_CONFLICT" || code === "IDEMPOTENCY_MISMATCH")
        ) {
          setImpact(null);
          setImpactValues(null);
          setBlocked(true);
          setError(
            "资料版本已变化，请关闭后刷新；容量调整需重新预览后再保存。",
          );
        } else if (status === 403) {
          setImpact(null);
          setImpactValues(null);
          setBlocked(true);
          setError("无权操作或关联资源不可使用，请关闭后核对。");
        } else {
          if (!snapshot.current) pending.current = null;
          const capacityImpactChanged =
            code === "CAPACITY_IMPACT_REQUIRED" ||
            code === "CAPACITY_IMPACT_CHANGED";
          if (capacityImpactChanged) {
            // 预览令牌已不再对应当前教室或课次：关闭影响确认，返回表单重新走一次真实预览。
            setImpact(null);
            setImpactValues(null);
          }
          setError(
            code === "EMPLOYEE_ALREADY_TEACHER"
              ? "该员工已关联教师，请核对。"
              : code === "CODE_DUPLICATED"
                ? "教室编码在本校已存在，请换一个编码。"
                : code === "CAMPUS_REQUIRED"
                  ? "实体教室必须归属校区，请选择校区。"
                  : code === "CAMPUS_INACTIVE"
                    ? "目标校区已停用，请选择可用校区。"
                    : capacityImpactChanged
                      ? "容量影响已变化，请重新预览后再保存。"
                      : "保存失败，请核对字段及关联。",
          );
        }
        return;
      }
      pending.current = null;
      setImpact(null);
      setImpactValues(null);
      setLocked(false);
      onLocked(false);
      onSaved();
    } catch {
      if (sent) {
        setImpact(null);
        setImpactValues(null);
        if (snapshot.current) setBlocked(true);
        else {
          setLocked(true);
          onLocked(true);
        }
      } else if (!locked) pending.current = null;
      setError(
        sent
          ? snapshot.current
            ? "保存结果尚未确认，请关闭后刷新核对。"
            : "创建结果尚未确认，请重试相同请求。"
          : "无法获取安全令牌，请重试。",
      );
    } finally {
      inFlight.current = false;
      setBusy(false);
      onBusy(false);
    }
  }
  const disabled = busy || locked || blocked || impactLoading;
  const visibleOffboardingBlockers =
    !offboardingLoading && !offboardingError && !offboardingStale
      ? (offboarding?.blockers ?? [])
      : [];
  return (
    <>
      <Form
        form={form}
        layout="vertical"
        initialValues={{
          schoolId: selected?.schoolId ?? schoolId,
          name: selected?.name ?? "",
          campusId: selected?.campusId,
          departmentId: selected?.departmentId,
          employeeId: selected?.employeeId,
          capacity: selected?.capacity,
          active: selected?.active ?? true,
          code: selected?.code ?? "",
          jobNumber: selected?.jobNumber ?? "",
          hireDate: selected?.hireDate,
          terminationDate: selected?.terminationDate,
          // 教师类型不写默认值：全职/专职/兼职/实习/非全日制必须由维护人选定。
          type:
            selected?.type ?? (kind === "EMPLOYEE" ? "OFFICIAL" : undefined),
        }}
        onValuesChange={(changed) => {
          if (kind === "EMPLOYEE" && changed.active !== undefined)
            form.setFieldsValue({
              hireDate: undefined,
              terminationDate: undefined,
            });
        }}
        onFinish={save}
      >
        {error ? <Alert title={error} type="error" /> : null}
        {impactLoading ? (
          <Alert
            type="info"
            showIcon
            title={
              kind === "TEACHER"
                ? "正在检查教师的未来课次；结果返回前不会保存。"
                : "正在预览容量调整后的未来课次；结果返回前不会保存。"
            }
          />
        ) : null}
        {employeeDeactivating ? (
          <section aria-label="停用检查">
            <Typography.Text strong>离职停用检查</Typography.Text>
            {offboardingNotice ? (
              <Alert type="info" showIcon title={offboardingNotice} />
            ) : null}
            {offboardingLoading ? (
              <Alert
                type="info"
                showIcon
                title="正在检查关联账号、教师和招生客户；检查返回前不能保存停用。"
              />
            ) : offboardingError ? (
              <Alert type="error" showIcon title={offboardingError} />
            ) : offboardingStale ? (
              <Alert
                type="warning"
                showIcon
                title="停用检查已过期或员工版本已变化，不能直接停用；请重新检查。"
              />
            ) : visibleOffboardingBlockers.length ? (
              <Alert
                type="warning"
                showIcon
                title={`停用被阻断：${visibleOffboardingBlockers.length} 类事项`}
                description="请按各模块的处理方向清理，清除后点“重新检查”。保存时服务端仍会按最新事实复核，预览不能代替提交凭证。"
              />
            ) : offboarding?.deactivatable ? (
              <Alert
                type="success"
                showIcon
                title="停用检查通过；保存时服务端会再次复核账号、教师和客户归属。"
              />
            ) : (
              <Alert
                type="warning"
                showIcon
                title="当前检查结果不能确认可直接停用，请重新检查。"
              />
            )}
            {visibleOffboardingBlockers.length ? (
              <Table<OffboardingBlocker>
                scroll={{ x: 780 }}
                rowKey={(item) => `${item.category}:${item.code}`}
                dataSource={visibleOffboardingBlockers}
                pagination={false}
                size="small"
                columns={[
                  {
                    title: "模块",
                    dataIndex: "module",
                    render: (value: string) => moduleLabels[value] ?? value,
                  },
                  { title: "阻断说明", dataIndex: "summary" },
                  {
                    title: "数量",
                    dataIndex: "count",
                    render: (value: number) => value ?? "—",
                  },
                  { title: "处理方向", dataIndex: "direction" },
                ]}
              />
            ) : null}
            <Button
              onClick={() => void checkOffboarding()}
              loading={offboardingLoading}
              disabled={busy}
            >
              重新检查
            </Button>
          </section>
        ) : null}
        {schools.error ||
        campuses.error ||
        departments.error ||
        employees.error ? (
          <Alert
            type="warning"
            title={
              (
                schools.error ||
                campuses.error ||
                departments.error ||
                employees.error
              )?.message
            }
          />
        ) : null}
        {selected || schoolId ? (
          <>
            <p>所属学校：{selected?.schoolName ?? "当前学校"}</p>
            <Form.Item name="schoolId" hidden>
              <Input type="hidden" />
            </Form.Item>
          </>
        ) : (
          <Form.Item
            name="schoolId"
            label="学校"
            rules={[{ required: true, message: "请选择学校" }]}
          >
            <Select
              disabled={disabled}
              options={opts(schools.data)}
              showSearch={searchProps("SCHOOL")}
              onChange={() =>
                form.setFieldsValue({
                  campusId: undefined,
                  departmentId: undefined,
                  employeeId: undefined,
                })
              }
            />
          </Form.Item>
        )}
        <Form.Item
          name="name"
          label={`${labels[kind]}名称`}
          rules={[{ required: true, whitespace: true, message: "请输入名称" }]}
        >
          <Input maxLength={100} disabled={disabled} />
        </Form.Item>
        <Form.Item
          name="code"
          label={kind === "ROOM" ? "教室编码（可选）" : "编码（可选）"}
          extra={
            kind === "ROOM"
              ? "同一学校内编码唯一；留空表示未维护，不把名称或旧文本当编码。"
              : "旧系统员工编码/教师编码；留空表示不参与对账。"
          }
        >
          <Input maxLength={50} disabled={disabled} />
        </Form.Item>
        {kind !== "ROOM" ? (
          <>
            {kind === "EMPLOYEE" ? (
              <Form.Item name="jobNumber" label="工号（可选）">
                <Input maxLength={50} disabled={disabled} />
              </Form.Item>
            ) : null}
            {kind === "EMPLOYEE" && !selected ? (
              <Form.Item
                name="hireDate"
                label="入职日期"
                rules={[{ required: true, message: "请选择入职日期" }]}
              >
                <Input type="date" disabled={disabled} />
              </Form.Item>
            ) : null}
            {employeeDeactivating ? (
              <Form.Item
                name="terminationDate"
                label="离职日期"
                rules={[{ required: true, message: "请选择离职日期" }]}
                extra="离职日期不能早于当前任职期间的入职日期。"
              >
                <Input type="date" disabled={disabled} />
              </Form.Item>
            ) : null}
            {employeeRehiring ? (
              <>
                <Form.Item
                  name="hireDate"
                  label="重新入职日期"
                  rules={[{ required: true, message: "请选择重新入职日期" }]}
                  extra="重新入职日期须晚于上次离职日期；关联账号及角色授权不会自动恢复，需另行办理。"
                >
                  <Input type="date" disabled={disabled} />
                </Form.Item>
                <Alert
                  type="info"
                  showIcon
                  title="重新入职只恢复员工档案状态，不会自动启用登录账号、教师档案或角色授权。"
                />
              </>
            ) : null}
            <Form.Item
              name="type"
              label={kind === "EMPLOYEE" ? "员工类型" : "教师类型"}
              rules={[{ required: true, message: "请选择类型" }]}
              extra={
                kind === "EMPLOYEE"
                  ? "雇佣关系：正式 / 试用期 / 临时。"
                  : "授课身份：全职 / 专职 / 兼职 / 实习 / 非全日制，与员工类型互不影响。"
              }
            >
              <Select
                disabled={disabled}
                options={typeOptions(kind)}
                placeholder={
                  kind === "EMPLOYEE" ? "请选择员工类型" : "请选择教师类型"
                }
              />
            </Form.Item>
          </>
        ) : null}
        {kind !== "TEACHER" ? (
          <Form.Item
            name="campusId"
            label={kind === "ROOM" ? "所属校区" : "所属校区（可选）"}
            rules={
              kind === "ROOM" && !selected
                ? [{ required: true, message: "请选择实体教室所属校区" }]
                : undefined
            }
            extra={
              kind === "ROOM"
                ? "实体教室必须归属本校启用校区；历史无校区记录可读取，补归属时按这里选择。"
                : undefined
            }
          >
            <Select
              allowClear={kind !== "ROOM"}
              disabled={disabled || !school}
              options={opts(campuses.data)}
              showSearch={searchProps("CAMPUS")}
            />
          </Form.Item>
        ) : null}
        {kind === "EMPLOYEE" ? (
          <Form.Item name="departmentId" label="所属部门（可选）">
            <Select
              allowClear
              disabled={disabled || !school}
              options={opts(departments.data)}
              showSearch={searchProps("DEPARTMENT")}
            />
          </Form.Item>
        ) : null}
        {kind === "EMPLOYEE" && selected && canSupervise ? (
          <Form.Item
            label="直属主管（可选）"
            extra="主管须与下属同校且在职；保存即时生效并写审计，写入时检测主管链成环。"
          >
            <Space.Compact style={{ width: "100%" }}>
              <Select
                aria-label="直属主管"
                allowClear
                value={supervisorManagerId}
                placeholder={supervisorLoading ? "正在读取…" : "未设置"}
                disabled={busy || supervisorLoading || supervisorSaving}
                options={opts(employees.data).filter(
                  (item) => item.value !== selected.id,
                )}
                showSearch={searchProps("EMPLOYEE")}
                onChange={(value) => setSupervisorManagerId(value)}
              />
              <Button
                onClick={() => void saveSupervisor()}
                loading={supervisorSaving}
                disabled={
                  busy || supervisorLoading || supervisorSaving || !supervisor
                }
              >
                保存直属主管
              </Button>
            </Space.Compact>
            {supervisorError ? (
              <Typography.Text type="danger">{supervisorError}</Typography.Text>
            ) : null}
            {supervisorNotice ? (
              <Typography.Text type="secondary">
                {supervisorNotice}
              </Typography.Text>
            ) : null}
          </Form.Item>
        ) : null}
        {kind === "TEACHER" ? (
          <Form.Item
            name="employeeId"
            label="对应员工（可选）"
            extra="只用来把授课教师和员工档案对上号；外聘、兼职老师可以留空，不影响排课。"
          >
            <Select
              allowClear
              disabled={disabled || !school}
              options={opts(employees.data)}
              showSearch={searchProps("EMPLOYEE")}
            />
          </Form.Item>
        ) : null}
        {kind === "ROOM" ? (
          <Form.Item
            name="capacity"
            label="容量"
            extra="留空显示未维护并在排课使用时提示；新填容量须为正整数。历史 0 值需核对后修改；首次填写或降低容量会先列出未来超容课次。"
            rules={[
              {
                validator: (_, value) =>
                  value == null ||
                  value > 0 ||
                  (selected != null && value === selected.capacity)
                    ? Promise.resolve()
                    : Promise.reject(new Error("容量须为正整数")),
              },
            ]}
          >
            <InputNumber
              min={0}
              max={100000}
              precision={0}
              disabled={disabled}
              style={{ width: "100%" }}
            />
          </Form.Item>
        ) : null}
        {selected ? (
          <Form.Item
            name="active"
            label={kind === "EMPLOYEE" ? "在职" : "可用"}
            valuePropName="checked"
            extra={
              kind === "EMPLOYEE"
                ? "关闭后保存会先检查关联账号、教师和招生客户；清除全部阻断后才能停用。"
                : kind === "TEACHER"
                  ? "停用前检查未来草稿和已发布课次；有课次时须先调整后才能停用。"
                  : undefined
            }
          >
            <Switch disabled={disabled} />
          </Form.Item>
        ) : null}
        {kind === "EMPLOYEE" &&
        selected &&
        !employeeDeactivating &&
        !employeeRehiring ? (
          <Typography.Paragraph type="secondary">
            当前任职期间：入职 {selected.hireDate ?? "未记录"}；离职{" "}
            {selected.terminationDate ?? "—"}
          </Typography.Paragraph>
        ) : null}
        <Space>
          <Button
            type="primary"
            htmlType="submit"
            loading={busy || impactLoading}
            disabled={blocked || offboardingBlocksSave}
          >
            {locked ? "重试相同创建" : "保存"}
          </Button>
          <Button onClick={onCancel} disabled={busy || locked}>
            取消
          </Button>
        </Space>
      </Form>
      <Modal
        title="教师停用检查：未来课次"
        open={teacherLifecyclePreview !== null}
        zIndex={1100}
        onCancel={() => setTeacherLifecyclePreview(null)}
        closable
        keyboard
        footer={
          <Button onClick={() => setTeacherLifecyclePreview(null)}>关闭</Button>
        }
      >
        {teacherLifecyclePreview ? (
          <>
            <Alert
              type="warning"
              showIcon
              title="教师仍有未来草稿或已发布课次，必须先调整课次后才能停用。"
            />
            {teacherLifecyclePreview.detailsVisible ? (
              <>
                <p>
                  受影响课次：{teacherLifecyclePreview.affectedLessonCount ?? 0}
                  节
                  {teacherLifecyclePreview.truncated
                    ? "（仅展示前 200 节）"
                    : ""}
                </p>
                {(teacherLifecyclePreview.lessons ?? []).length ? (
                  <ul style={{ margin: "8px 0 0", paddingLeft: 18 }}>
                    {(teacherLifecyclePreview.lessons ?? []).map((lesson) => (
                      <li key={lesson.lessonId}>
                        {lesson.lessonDate} {lesson.startsAt}–{lesson.endsAt} ·{" "}
                        {lesson.className} · {lesson.curriculumName}
                        {lesson.status ? ` · ${lesson.status}` : ""}
                      </li>
                    ))}
                  </ul>
                ) : null}
              </>
            ) : (
              <Alert
                type="info"
                showIcon
                title="当前账号没有该学校的教务读取权限，不返回课次数量或班级、课次明细；请由有教务权限的人员先调整课次。"
              />
            )}
          </>
        ) : null}
      </Modal>
      <Modal
        title={
          impact?.currentCapacity == null ? "确认容量调整" : "确认容量降低"
        }
        open={impact !== null}
        // 与编辑弹窗同为 Portal，显式抬高一层，确保影响明细和确认按钮不被父编辑弹窗遮挡。
        zIndex={1100}
        onCancel={discardImpact}
        closable={!busy}
        mask={{ closable: !busy }}
        keyboard={!busy}
        onOk={confirmImpact}
        okText="确认调整并保存"
        cancelText="取消"
        okButtonProps={{
          loading: busy,
          disabled:
            !impactValues ||
            (snapshot.current != null &&
              impact != null &&
              impact.version !== snapshot.current.version),
        }}
      >
        {impact ? (
          <>
            <Alert
              type="warning"
              showIcon
              title={`容量将由 ${impact.currentCapacity ?? "未维护"} 调整为 ${impact.targetCapacity ?? "未维护"}，保存时服务端会按当前版本复核。`}
            />
            <p>
              当前版本 v{impact.version}
              。确认后只提交本次预览的表单值与容量影响令牌；取消不会写入。
            </p>
            {snapshot.current && impact.version !== snapshot.current.version ? (
              <Alert
                type="error"
                showIcon
                title={`预览基于版本 v${impact.version}，与本次编辑的版本 v${snapshot.current.version} 不一致；确认会被拒绝，请取消后重新预览。`}
              />
            ) : null}
            <p>
              未来超容课次：
              {impact.affectedLessonCount == null
                ? "需教务复核（未提供数量）"
                : `${impact.affectedLessonCount} 节`}
              {impact.detailsVisible && impact.truncated
                ? "（明细仅展示前 200 节）"
                : ""}
            </p>
            {!impact.detailsVisible ? (
              <Alert
                type="info"
                showIcon
                title="当前账号没有该学校的教务读取权限，不返回超容数量、截断信息或班级/课次明细；提交前请由有教务权限的人员复核。"
              />
            ) : (impact.lessons ?? []).length ? (
              <ul style={{ margin: "8px 0 0", paddingLeft: 18 }}>
                {(impact.lessons ?? []).map((lesson) => (
                  <li key={lesson.lessonId}>
                    {lesson.lessonDate} {lesson.startsAt}–{lesson.endsAt} ·{" "}
                    {lesson.className} · {lesson.memberCount} 人
                    {lesson.status ? ` · ${lesson.status}` : ""}
                  </li>
                ))}
              </ul>
            ) : impact.affectedLessonCount != null &&
              impact.affectedLessonCount > 0 ? (
              <Alert
                type="warning"
                showIcon
                title="服务端返回了超容数量但未返回课次明细，请取消后重新预览或联系管理员核对。"
              />
            ) : (
              <Alert type="success" showIcon title="未发现未来超容课次。" />
            )}
          </>
        ) : null}
      </Modal>
    </>
  );
}
