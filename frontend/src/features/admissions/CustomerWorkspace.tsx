import { CustomerBasicsDialog } from "./CustomerBasicsDialog";
import { DuplicateReviews } from "./DuplicateReviews";
import stylesEntry from "./customerEntry.module.css";
import { CustomerFilters } from "./CustomerFilters";
import { useSchoolId } from "../../app/school";
import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useSearchParams } from "react-router-dom";
import {
  Alert,
  Button,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  Panel,
  SimplePager,
  QueryContent,
  AccessDenied,
  StateBlock,
} from "../../shared/ui/Page";
import { CustomerRecyclePolicyEditor } from "./CustomerRecyclePolicyEditor";
import { CustomerConsultPolicyEditor } from "./CustomerConsultPolicyEditor";
import { CustomerClaimPolicyEditor } from "./CustomerClaimPolicyEditor";
import { StudentConversionPolicyEditor } from "./StudentConversionPolicyEditor";
import {
  CustomerClaimRequestsCard,
  CustomerPoolCard,
  CustomerRemindersCard,
} from "./CustomerPanels";
import {
  CustomerCreateFields,
  type CustomerDraft,
} from "./CustomerCreateFields";
import { CustomerFollowups } from "./CustomerFollowups";
import { CustomerProfileDialog } from "./CustomerProfileDialog";
import {
  ShareRequestDialog,
  TransferRequestDialog,
} from "./CustomerRequestDialogs";
import { newRequestId } from "../../shared/ids";
import { digestText } from "../../shared/digest";

type Customer = components["schemas"]["Customer"];
type CustomerSourceOption = components["schemas"]["CustomerSourceOption"];
type MergedCustomer = components["schemas"]["MergedCustomer"];
type CustomerStudentLink = components["schemas"]["CustomerStudentLinkView"];
type CustomerConversion = components["schemas"]["CustomerConversionResult"];
type Pending = {
  requestId: string;
  schoolId: string;
  fingerprint: string;
  channelId: string | null;
  sourceCategoryId: string | null;
  campaignId: string | null;
};

/** 浏览器仅保存请求身份与摘要，不持久化客户姓名或电话。 */
async function fingerprint(requestId: string, values: unknown[]) {
  return digestText(JSON.stringify([requestId, ...values]));
}
function readPending(key: string): Pending | null {
  try {
    const raw = localStorage.getItem(key);
    if (!raw) return null;
    const value: unknown = JSON.parse(raw);
    if (
      typeof value === "object" &&
      value !== null &&
      "requestId" in value &&
      "schoolId" in value &&
      "fingerprint" in value &&
      "channelId" in value &&
      typeof value.requestId === "string" &&
      typeof value.schoolId === "string" &&
      typeof value.fingerprint === "string" &&
      (value.channelId === null || typeof value.channelId === "string") &&
      (!("sourceCategoryId" in value) ||
        value.sourceCategoryId === null ||
        typeof value.sourceCategoryId === "string") &&
      (!("campaignId" in value) ||
        value.campaignId === null ||
        typeof value.campaignId === "string")
    )
      return {
        requestId: value.requestId,
        schoolId: value.schoolId,
        fingerprint: value.fingerprint,
        channelId: value.channelId,
        sourceCategoryId:
          "sourceCategoryId" in value &&
          typeof value.sourceCategoryId === "string"
            ? value.sourceCategoryId
            : null,
        campaignId:
          "campaignId" in value && typeof value.campaignId === "string"
            ? value.campaignId
            : null,
      };
  } catch {
    /* 读取失败时后续持久化仍会检查。 */
  }
  return null;
}

export function CustomerWorkspace({
  accountKey,
  accountId,
  grantedActions,
  onUnauthorized,
}: {
  accountKey: string;
  /** 当前登录账号；未传时从 accountKey（租户:账号）解析，供公转私申请指向本人。 */
  accountId?: string;
  /** 会话已授予的动作；未传时按无权限处理，只是不显示申请入口。 */
  grantedActions?: string[];
  onUnauthorized: () => void;
}) {
  const storageKey = `teraschool.customer-create.${accountKey}`;
  const client = useQueryClient();
  const [pending, setPending] = useState<Pending | null>(() =>
    readPending(storageKey),
  );
  const [showEntry, setShowEntry] = useState(false);
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [page, setPage] = useState(0);
  const [poolPage, setPoolPage] = useState(0);
  const [channelPage, setChannelPage] = useState(0);
  const [filterChannelId, setFilterChannelId] = useState<string>();
  const [filterSourceCategoryId, setFilterSourceCategoryId] =
    useState<string>();
  const [filterEffectiveConsult, setFilterEffectiveConsult] =
    useState<boolean>();
  const [channelId, setChannelId] = useState<string | undefined>(
    () => pending?.channelId ?? undefined,
  );
  const [sourceCategoryId, setSourceCategoryId] = useState<string | undefined>(
    () => pending?.sourceCategoryId ?? undefined,
  );
  const [campaignId, setCampaignId] = useState<string | undefined>(
    () => pending?.campaignId ?? undefined,
  );
  const [campaignTarget, setCampaignTarget] = useState<Customer | null>(null);
  const [campaignChoice, setCampaignChoice] = useState<string>();
  const [campaignRequestId, setCampaignRequestId] = useState<string>();
  const [campaignBusy, setCampaignBusy] = useState(false);
  const [duplicate, setDuplicate] = useState<{ token: string } | null>(null);
  const [duplicateOverrideReason, setDuplicateOverrideReason] = useState("");
  const [otherSchoolHint, setOtherSchoolHint] = useState(false);
  const [notice, setNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const [followupTarget, setFollowupTarget] = useState<string | null>(null);
  const [phoneDetail, setPhoneDetail] = useState<string | null>(null);
  const [mergeSource, setMergeSource] = useState<Customer | null>(null);
  const [conversionTarget, setConversionTarget] = useState<Customer | null>(
    null,
  );
  const [studentName, setStudentName] = useState("");
  const [contactRelation, setContactRelation] = useState("GUARDIAN");
  const [conversionError, setConversionError] = useState("");
  const [conversionResult, setConversionResult] =
    useState<CustomerConversion | null>(null);
  const [conversionBusy, setConversionBusy] = useState(false);
  const [conversionPolicySchool, setConversionPolicySchool] =
    useState<string>();
  const [assignmentTarget, setAssignmentTarget] = useState<Customer | null>(
    null,
  );
  const [assignmentAccount, setAssignmentAccount] = useState<string>();
  const [assignmentReason, setAssignmentReason] = useState("");
  const [assignmentRequestId, setAssignmentRequestId] = useState<string>();
  const [selectedCustomers, setSelectedCustomers] = useState<
    Map<string, Customer>
  >(() => new Map());
  const [batchAssignmentOpen, setBatchAssignmentOpen] = useState(false);
  const [batchAssignmentAccount, setBatchAssignmentAccount] =
    useState<string>();
  const [batchAssignmentReason, setBatchAssignmentReason] = useState("");
  const [batchAssignmentRequestId, setBatchAssignmentRequestId] =
    useState<string>();
  const conversionGuard = useRef(false);
  const [mergePrimaryId, setMergePrimaryId] = useState<string>();
  const [mergeHistoryFor, setMergeHistoryFor] = useState<string | null>(null);
  const [basicsTarget, setBasicsTarget] = useState<Customer | null>(null);
  const [profileTarget, setProfileTarget] = useState<Customer | null>(null);
  const [shareTarget, setShareTarget] = useState<Customer | null>(null);
  const [transferTarget, setTransferTarget] = useState<Customer | null>(null);
  const [recyclePolicyOpen, setRecyclePolicyOpen] = useState(false);
  const [consultPolicyOpen, setConsultPolicyOpen] = useState(false);
  const [claimPolicyOpen, setClaimPolicyOpen] = useState(false);
  const claimRequestIds = useRef(new Map<string, string>());
  const guard = useRef(false);
  // 逐字符输入的状态在 CustomerCreateFields 里；主组件只保留最新草稿与重置键。
  const draft = useRef<CustomerDraft>({ name: "", phone: "" });
  const [formKey, setFormKey] = useState(0);
  // 待跟进计划页点行跳转：/customers?schoolId=…&customerId=… 直接打开该客户的跟进记录。
  const [searchParams] = useSearchParams();
  const deepLinkCustomerId = searchParams.get("customerId");
  const deepLinkSchoolId = searchParams.get("schoolId");
  const openedDeepLink = useRef<string | null>(null);
  useEffect(() => {
    if (!deepLinkCustomerId || openedDeepLink.current === deepLinkCustomerId)
      return;
    openedDeepLink.current = deepLinkCustomerId;
    if (deepLinkSchoolId) {
      setSchoolId(deepLinkSchoolId);
      setPage(0);
    }
    setFollowupTarget(deepLinkCustomerId);
  }, [deepLinkCustomerId, deepLinkSchoolId]);
  const schools = useQuery({
    queryKey: ["customer-schools"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/capabilities",
        { signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取客户权限，请联系管理员。");
      return data.schools ?? [];
    },
  });
  const visibleSchools = schools.error ? [] : (schools.data ?? []);
  const current = pending?.schoolId ?? schoolId ?? visibleSchools[0]?.id;
  useEffect(() => setBasicsTarget(null), [current]);
  const currentSchool = visibleSchools.find((item) => item.id === current);
  const reminderDate = new Date();
  const reminderThroughOn = `${reminderDate.getFullYear()}-${String(reminderDate.getMonth() + 1).padStart(2, "0")}-${String(reminderDate.getDate()).padStart(2, "0")}`;
  const reminders = useQuery({
    queryKey: ["customer-reminders", current, reminderThroughOn],
    enabled: !!current && !!currentSchool?.phoneReadable,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/reminders",
        {
          params: {
            query: {
              schoolId: current!,
              throughOn: reminderThroughOn,
              page: 0,
              size: 20,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取跟进提醒，请核对权限。");
      return data;
    },
  });
  const rows = useQuery({
    queryKey: [
      "customers",
      current,
      page,
      filterChannelId,
      filterSourceCategoryId,
      filterEffectiveConsult,
    ],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/admissions/customers", {
        params: {
          query: {
            schoolId: current!,
            page,
            size: 20,
            ...(filterChannelId ? { channelId: filterChannelId } : {}),
            ...(filterSourceCategoryId
              ? { sourceCategoryId: filterSourceCategoryId }
              : {}),
            ...(filterEffectiveConsult === undefined
              ? {}
              : { effectiveConsult: filterEffectiveConsult }),
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (response.status === 403)
        throw new AccessDenied("当前账号无权查看本人客户");
      if (!response.ok || !data)
        throw new Error("无法读取本人客户，请核对权限并刷新。");
      return data;
    },
  });
  const poolRows = useQuery({
    queryKey: [
      "customer-pool",
      current,
      poolPage,
      filterChannelId,
      filterSourceCategoryId,
    ],
    enabled: !!current && !!currentSchool?.poolReadable,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/pool",
        {
          params: {
            query: {
              schoolId: current!,
              page: poolPage,
              size: 20,
              ...(filterChannelId ? { channelId: filterChannelId } : {}),
              ...(filterSourceCategoryId
                ? { sourceCategoryId: filterSourceCategoryId }
                : {}),
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取学校公海客户，请核对权限。");
      return data;
    },
  });
  const claimRequests = useQuery({
    queryKey: ["customer-claim-requests", current],
    enabled:
      !!current &&
      !!currentSchool?.poolReadable &&
      !!currentSchool?.poolManageable,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/claim-requests",
        {
          params: { query: { schoolId: current!, page: 0, size: 20 } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取待处理认领申请，请核对权限。");
      return data;
    },
  });
  const mergedRows = useQuery({
    queryKey: ["customer-merges", mergeHistoryFor],
    enabled: !!mergeHistoryFor,
    queryFn: async ({ signal }): Promise<MergedCustomer[]> => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/{id}/merges",
        { params: { path: { id: mergeHistoryFor! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data) throw new Error("无法读取客户合并记录");
      return data;
    },
  });
  const conversionLink = useQuery({
    queryKey: ["customer-student-link", accountKey, conversionTarget?.id],
    enabled: !!conversionTarget?.id,
    queryFn: async ({ signal }): Promise<CustomerStudentLink | null> => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/{id}/student-link",
        {
          params: { path: { id: conversionTarget!.id! } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取客户转学员关联");
      return data ?? null;
    },
  });
  const canReadChannels = !!grantedActions?.includes("CHANNEL_READ");
  const channels = useQuery({
    queryKey: ["customer-channel-options", current, channelPage],
    enabled: !!current && canReadChannels,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/admissions/channels", {
        params: { query: { schoolId: current!, page: channelPage, size: 20 } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (response.status === 403) return null;
      if (!response.ok || !data)
        throw new Error("无法读取渠道，仍可不选择渠道录入。");
      return data;
    },
  });
  // 活动下拉：只列可归属的活动（计划中/进行中）；没有活动查看权限时不给选项但不阻断录入。
  const canReadCampaigns = !!grantedActions?.includes("CAMPAIGN_READ");
  const canConvert = !!grantedActions?.includes("STUDENT_MAINTAIN");
  const campaigns = useQuery({
    queryKey: ["customer-campaign-options", current],
    enabled: !!current && canReadCampaigns,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/admissions/campaigns", {
        params: { query: { schoolId: current! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (response.status === 403) return null;
      if (!response.ok || !data)
        throw new Error("无法读取市场活动，仍可不关联活动录入。");
      return data.filter((item) => item.status !== "CLOSED");
    },
  });
  const visibleCampaigns =
    !canReadCampaigns || campaigns.error ? null : (campaigns.data ?? []);
  const sourceOptions = useQuery({
    queryKey: ["customer-source-options", current],
    enabled: !!current,
    queryFn: async ({ signal }): Promise<CustomerSourceOption[]> => {
      const { data, response } = await api.GET(
        "/api/admissions/sources/customer-options",
        { params: { query: { schoolId: current! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data) throw new Error("无法读取本校来源可用项。");
      return data;
    },
  });
  const currentAccountId = accountId ?? accountKey.split(":")[1] ?? "";
  const canShare =
    !!currentSchool?.shareApplicable &&
    !!grantedActions?.includes("CUSTOMER_SHARE_APPLY");
  const canTransfer = !!grantedActions?.includes("CUSTOMER_TRANSFER_APPLY");

  const assignees = useQuery({
    queryKey: ["customer-assignees", current],
    enabled: !!current && (!!currentSchool?.assignmentManageable || canShare),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/assignable-employees",
        { params: { query: { schoolId: current! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data) throw new Error("无法读取可转派负责人");
      return data;
    },
  });
  const canEdit =
    !!currentSchool?.maintainable &&
    !!currentSchool.phoneReadable &&
    !schools.error &&
    !rows.error;
  const visibleChannels =
    !canReadChannels || channels.error ? null : channels.data;
  const channelUnavailable = !!channelId && !visibleChannels;
  const visibleSourceOptions =
    sourceOptions.error || !Array.isArray(sourceOptions.data)
      ? []
      : sourceOptions.data;
  const sourceUnavailable =
    !!sourceCategoryId &&
    !visibleSourceOptions.some((item) => item.id === sourceCategoryId);
  useEffect(() => {
    if (!currentSchool?.phoneReadable || schools.error || rows.error) {
      setPhoneDetail(null);
      setFollowupTarget(null);
    }
  }, [currentSchool?.phoneReadable, schools.error, rows.error]);
  useEffect(() => {
    setSelectedCustomers(new Map());
  }, [current]);
  /**
   * 电话失焦时查询命中范围。他校命中只提示核实，不返回也不展示对方客户、
   * 校区或归属人信息；查重失败只收起提示，不阻断录入。
   */
  async function checkPhone() {
    const cleanPhone = draft.current.phone.trim();
    if (!current || !canEdit || !cleanPhone) {
      setOtherSchoolHint(false);
      return;
    }
    try {
      const { data, response } = await api.GET(
        "/api/admissions/customers/duplicate-check",
        {
          params: { query: { schoolId: current, phone: cleanPhone } },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      setOtherSchoolHint(response.ok && data?.scope === "OTHER_SCHOOL");
    } catch {
      setOtherSchoolHint(false);
    }
  }

  async function create(confirmationToken?: string) {
    if (
      guard.current ||
      !current ||
      !canEdit ||
      channelUnavailable ||
      sourceUnavailable
    )
      return;
    const cleanName = draft.current.name.trim(),
      cleanPhone = draft.current.phone.trim();
    if (!cleanName || !cleanPhone) {
      setNotice("请填写客户姓名和联系电话。");
      return;
    }
    guard.current = true;
    setBusy(true);
    setNotice("");
    let sent = false;
    try {
      const requestId = pending?.requestId ?? newRequestId();
      const fingerprintValues: unknown[] = [
        current,
        cleanName,
        cleanPhone,
        channelId ?? null,
      ];
      if (sourceCategoryId) fingerprintValues.push(sourceCategoryId);
      fingerprintValues.push(campaignId ?? "");
      const digest = await fingerprint(requestId, fingerprintValues);
      if (pending && digest !== pending.fingerprint) {
        setNotice(
          "输入与待确认请求不一致，请重新填写原姓名、电话、渠道、来源和活动。",
        );
        return;
      }
      const token = await csrf();
      const next = {
        requestId,
        schoolId: current,
        fingerprint: digest,
        channelId: channelId ?? null,
        sourceCategoryId: sourceCategoryId ?? null,
        campaignId: campaignId ?? null,
      };
      localStorage.setItem(storageKey, JSON.stringify(next));
      setPending(next);
      sent = true;
      const { data, response } = await api.POST("/api/admissions/customers", {
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId,
          schoolId: current,
          name: cleanName,
          phone: cleanPhone,
          channelId,
          ...(sourceCategoryId ? { sourceCategoryId } : {}),
          ...(campaignId ? { campaignId } : {}),
          ...(confirmationToken
            ? { duplicateOverrideReason: duplicateOverrideReason.trim() }
            : {}),
          confirmationToken,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        if (!pending && response.status < 500) {
          localStorage.removeItem(storageKey);
          setPending(null);
          setNotice("录入被拒绝，请核对权限、电话和渠道状态。");
        } else {
          setDuplicate(null);
          setNotice("请求未完成或结果未确认，请保留请求并核对原始内容后重试。");
        }
        return;
      }
      if (
        data?.status === "DUPLICATE_CONFIRMATION_REQUIRED" &&
        data.confirmationToken
      ) {
        setDuplicate({ token: data.confirmationToken });
        setNotice(
          "本校发现相同号码，系统不会显示重复客户的身份信息；如需继续，须由具备例外权限的人员填写原因并提交主管审批。",
        );
        return;
      }
      if (
        data?.status &&
        [
          "DUPLICATE_PENDING",
          "DUPLICATE_APPROVED",
          "DUPLICATE_REJECTED",
        ].includes(data.status)
      ) {
        localStorage.removeItem(storageKey);
        setPending(null);
        draft.current = { name: "", phone: "" };
        setFormKey((key) => key + 1);
        setChannelId(undefined);
        setSourceCategoryId(undefined);
        setCampaignId(undefined);
        setDuplicate(null);
        setDuplicateOverrideReason("");
        setPage(0);
        setOtherSchoolHint(false);
        setNotice(
          data.status === "DUPLICATE_REJECTED"
            ? "申请已拒绝，请查看重复登记审批。"
            : data.status === "DUPLICATE_APPROVED"
              ? "已通过，请到「重复登记审批」完成建档。"
              : "已提交主管审批，尚未建档。请到「重复登记审批」查看并在通过后完成建档。",
        );
        return;
      }
      if (data?.status === "CANCELLED") {
        localStorage.removeItem(storageKey);
        setPending(null);
        setDuplicate(null);
        setDuplicateOverrideReason("");
        setNotice("该请求已取消，未录入客户。");
        return;
      }
      if (data?.status !== "CREATED" || !data.customer) {
        setNotice("请求结果未确认，请使用相同内容重试。");
        return;
      }
      localStorage.removeItem(storageKey);
      setPending(null);
      draft.current = { name: "", phone: "" };
      setFormKey((key) => key + 1);
      setChannelId(undefined);
      setSourceCategoryId(undefined);
      setCampaignId(undefined);
      setDuplicate(null);
      setDuplicateOverrideReason("");
      setPage(0);
      setOtherSchoolHint(false);
      setNotice(
        data.duplicateScope === "OTHER_SCHOOL"
          ? "客户已录入，当前负责人可查看。该号码在本机构其他校区已有客户，请核实是否重复。"
          : "客户已录入，当前负责人可查看。",
      );
      await client.invalidateQueries({ queryKey: ["customers", current] });
    } catch {
      setNotice(
        sent
          ? "请求结果未确认，请使用相同内容重试。"
          : "无法准备安全请求，请检查浏览器及网络后重试。",
      );
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  async function cancel() {
    if (!pending || guard.current) return;
    const cleanName = draft.current.name.trim(),
      cleanPhone = draft.current.phone.trim();
    if (!cleanName || !cleanPhone) {
      setNotice("请先填写原姓名、电话和渠道以核对待取消请求。");
      return;
    }
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const fingerprintValues: unknown[] = [
        pending.schoolId,
        cleanName,
        cleanPhone,
        channelId ?? null,
      ];
      if (pending.sourceCategoryId)
        fingerprintValues.push(pending.sourceCategoryId);
      const digest = await fingerprint(pending.requestId, fingerprintValues);
      if (digest !== pending.fingerprint) {
        setNotice(
          "输入与待确认请求不一致，请重新填写原姓名、电话、渠道和来源。",
        );
        return;
      }
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/customers/cancel",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: pending.requestId,
            schoolId: pending.schoolId,
            name: cleanName,
            phone: cleanPhone,
            channelId,
            ...(pending.sourceCategoryId
              ? { sourceCategoryId: pending.sourceCategoryId }
              : {}),
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (
        !response.ok ||
        !data ||
        !["CANCELLED", "CREATED"].includes(data.status ?? "")
      ) {
        setNotice("取消结果未确认，请保留原请求并稍后重试。");
        return;
      }
      localStorage.removeItem(storageKey);
      setPending(null);
      setDuplicate(null);
      setDuplicateOverrideReason("");
      draft.current = { name: "", phone: "" };
      setFormKey((key) => key + 1);
      setChannelId(undefined);
      setNotice(
        data.status === "CANCELLED"
          ? "该请求已取消，未录入客户。"
          : "原请求已录入客户，请在列表中核对。",
      );
      await client.invalidateQueries({
        queryKey: ["customers", pending.schoolId],
      });
    } catch {
      setNotice("取消结果未确认，请保留原请求并稍后重试。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  async function reveal(id: string) {
    if (guard.current) return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/customers/{id}/phone",
        {
          params: { path: { id } },
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data?.phone) {
        setNotice("无法查看完整电话，请核对当前权限。");
        return;
      }
      setPhoneDetail(data.phone);
    } catch {
      setNotice("查看电话失败，请重试。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  async function poolAction(
    id: string,
    version: number,
    action: "claim" | "release-to-pool",
  ) {
    if (guard.current || !current) return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const requestId =
        action === "claim"
          ? (claimRequestIds.current.get(id) ?? newRequestId())
          : undefined;
      if (requestId) claimRequestIds.current.set(id, requestId);
      let responseStatus: number;
      let responseOk: boolean;
      let pendingApproval = false;
      if (action === "claim") {
        const result = await api.POST("/api/admissions/customers/{id}/claim", {
          params: { path: { id } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId: requestId!, expectedVersion: version },
        });
        responseStatus = result.response.status;
        responseOk = result.response.ok;
        pendingApproval = result.data?.status === "PENDING";
      } else {
        const result = await api.POST(
          "/api/admissions/customers/{id}/release-to-pool",
          {
            params: { path: { id } },
            headers: { [token.headerName!]: token.token! },
            body: { expectedVersion: version },
          },
        );
        responseStatus = result.response.status;
        responseOk = result.response.ok;
      }
      if (responseStatus === 401) {
        onUnauthorized();
        return;
      }
      if (!responseOk) {
        setNotice(
          responseStatus === 409
            ? "客户归属已变化，请刷新列表后重试。"
            : "客户归属调整失败，请核对权限后重试。",
        );
        return;
      }
      if (action === "claim") {
        claimRequestIds.current.delete(id);
        setNotice(
          pendingApproval ? "认领申请已提交，等待主管审批。" : "已认领客户。",
        );
      } else setNotice("客户已转入公海。");
      await Promise.all([
        client.invalidateQueries({ queryKey: ["customers", current] }),
        client.invalidateQueries({ queryKey: ["customer-pool", current] }),
        client.invalidateQueries({
          queryKey: ["customer-claim-requests", current],
        }),
      ]);
    } catch {
      setNotice("操作结果未确认，请刷新本人客户和公海后核对。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  async function decideCustomerClaim(
    request: { id?: string; version?: number },
    approve: boolean,
    reason: string,
  ) {
    if (!request.id || !current || guard.current) return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/customers/claim-requests/{id}/decision",
        {
          params: { path: { id: request.id } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: request.version ?? 0, approve, reason },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setNotice(
          response.status === 409
            ? "申请或客户状态已变化，请刷新后复核。"
            : "审批未完成，请核对权限和原因后重试。",
        );
        return;
      }
      setNotice(approve ? "认领申请已批准。" : "认领申请已驳回。");
      await Promise.all([
        client.invalidateQueries({
          queryKey: ["customer-claim-requests", current],
        }),
        client.invalidateQueries({ queryKey: ["customers", current] }),
        client.invalidateQueries({ queryKey: ["customer-pool", current] }),
      ]);
    } catch {
      setNotice("审批结果未确认，请刷新待处理申请后核对。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  async function assignCustomerOwner() {
    if (
      !assignmentTarget?.id ||
      !assignmentAccount ||
      !current ||
      guard.current
    )
      return;
    const cleanReason = assignmentReason.trim();
    if (!cleanReason) return;
    const requestId = assignmentRequestId ?? newRequestId();
    setAssignmentRequestId(requestId);
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/customers/{id}/assign-owner",
        {
          params: { path: { id: assignmentTarget.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            expectedVersion: assignmentTarget.version ?? 0,
            ownerAccountId: assignmentAccount,
            reason: cleanReason,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setNotice(
          response.status === 409
            ? "客户或负责人状态已变化，请刷新后重新操作。"
            : "转派失败，请核对权限后重试。",
        );
        return;
      }
      setAssignmentTarget(null);
      setAssignmentRequestId(undefined);
      setAssignmentReason("");
      setAssignmentAccount(undefined);
      setNotice("客户负责人已转派。");
      await client.invalidateQueries({ queryKey: ["customers", current] });
    } catch {
      setNotice("转派结果未确认；保留当前请求身份后可安全重试。 ");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  /** 客户归属活动：campaignId 为空即解除关联；版本冲突时提示刷新后重试。 */
  async function assignCustomerCampaign() {
    if (!campaignTarget?.id || !current || campaignBusy) return;
    const requestId = campaignRequestId ?? newRequestId();
    const nextCampaign = campaignChoice ?? null;
    setCampaignRequestId(requestId);
    setCampaignBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { response } = await api.PUT(
        "/api/admissions/customers/{id}/campaign",
        {
          params: { path: { id: campaignTarget.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            expectedVersion: campaignTarget.version ?? 0,
            // 传空即解除关联：生成类型不接受 null，省略字段等价于空。
            campaignId: nextCampaign ?? undefined,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setNotice(
          response.status === 409
            ? "客户或活动状态已变化，请关闭后刷新列表重试。"
            : "活动归属调整失败，请核对权限后重试。",
        );
        return;
      }
      setCampaignTarget(null);
      setCampaignRequestId(undefined);
      setCampaignChoice(undefined);
      setNotice(
        nextCampaign ? "客户已归属该市场活动。" : "客户已解除活动关联。",
      );
      await client.invalidateQueries({ queryKey: ["customers", current] });
    } catch {
      setNotice("活动归属结果未确认，请刷新列表后核对。");
    } finally {
      setCampaignBusy(false);
    }
  }
  async function assignSelectedCustomerOwners() {
    if (
      !current ||
      !batchAssignmentAccount ||
      selectedCustomers.size === 0 ||
      selectedCustomers.size > 100 ||
      guard.current
    )
      return;
    const cleanReason = batchAssignmentReason.trim();
    if (!cleanReason || cleanReason.length > 300) return;
    const requestId = batchAssignmentRequestId ?? newRequestId();
    setBatchAssignmentRequestId(requestId);
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/customers/batch-assign",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            schoolId: current,
            ownerAccountId: batchAssignmentAccount,
            targets: [...selectedCustomers.values()].map((customer) => ({
              customerId: customer.id!,
              expectedVersion: customer.version ?? 0,
            })),
            reason: cleanReason,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setNotice(
          response.status === 409
            ? "客户或负责人状态已变化，本批未转派；刷新后重新选择。"
            : "批量转派未完成，本批未转派；请核对权限和原因。",
        );
        return;
      }
      setSelectedCustomers(new Map());
      setBatchAssignmentOpen(false);
      setBatchAssignmentAccount(undefined);
      setBatchAssignmentReason("");
      setBatchAssignmentRequestId(undefined);
      setNotice(`已将 ${data.assignedCount} 位客户转派给新负责人。`);
      await client.invalidateQueries({ queryKey: ["customers", current] });
    } catch {
      setNotice("批量转派结果未确认，请保留同一内容后重试或刷新核对。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  async function mergeCustomer() {
    if (!mergeSource?.id || !mergePrimaryId || guard.current) return;
    const primary = rows.data?.items?.find(
      (item) => item.id === mergePrimaryId,
    );
    if (!primary?.id || !current) return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/customers/{id}/merge",
        {
          params: { path: { id: mergeSource.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            primaryId: primary.id,
            expectedSourceVersion: mergeSource.version ?? 0,
            expectedPrimaryVersion: primary.version ?? 0,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setNotice("合并未完成，请刷新客户列表并核对版本及负责人权限。");
        return;
      }
      setNotice("客户已合并；原档及跟进历史保留，可从主档的合并记录撤销。");
      setMergeSource(null);
      setMergePrimaryId(undefined);
      await Promise.all([
        client.invalidateQueries({ queryKey: ["customers", current] }),
        client.invalidateQueries({ queryKey: ["customer-merges", primary.id] }),
      ]);
    } catch {
      setNotice("合并结果未确认，请刷新本人客户和合并记录后核对。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  async function reverseCustomerMerge(source: MergedCustomer) {
    if (!source.sourceId || guard.current || !current) return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/customers/{id}/merge/reverse",
        {
          params: { path: { id: source.sourceId } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: source.version ?? 0 },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setNotice("撤销合并失败，请刷新记录后核对版本和负责人权限。");
        return;
      }
      setNotice("已撤销合并，原客户档案已恢复到本人客户列表。");
      await Promise.all([
        client.invalidateQueries({ queryKey: ["customers", current] }),
        client.invalidateQueries({
          queryKey: ["customer-merges", mergeHistoryFor],
        }),
      ]);
    } catch {
      setNotice("撤销结果未确认，请刷新本人客户和合并记录后核对。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  async function convertCustomerToStudent() {
    if (!conversionTarget?.id || !current || conversionGuard.current) return;
    const cleanName = studentName.trim();
    if (!cleanName) {
      setConversionError("请填写学员姓名。");
      return;
    }
    conversionGuard.current = true;
    setConversionBusy(true);
    setConversionError("");
    try {
      const values = [
        conversionTarget.id,
        conversionTarget.version ?? 0,
        cleanName,
        contactRelation,
      ];
      const attemptKey = `teraschool.customer-conversion.${accountKey}.${conversionTarget.id}`;
      const digest = await fingerprint("customer-conversion", values);
      let requestId: string = newRequestId();
      try {
        const saved = JSON.parse(
          localStorage.getItem(attemptKey) ?? "null",
        ) as { requestId?: unknown; fingerprint?: unknown } | null;
        if (
          typeof saved?.requestId === "string" &&
          saved.fingerprint === digest
        )
          requestId = saved.requestId;
      } catch {
        /* 损坏的身份记录按新请求处理，不读取其中其他字段。 */
      }
      localStorage.setItem(
        attemptKey,
        JSON.stringify({ requestId, fingerprint: digest }),
      );
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/customers/{id}/convert-to-student",
        {
          params: { path: { id: conversionTarget.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            expectedCustomerVersion: conversionTarget.version ?? 0,
            campusId: undefined,
            studentName: cleanName,
            studentNameEnglish: undefined,
            sex: "UNKNOWN",
            birthday: undefined,
            certType: undefined,
            certCode: undefined,
            studentPhone: undefined,
            email: undefined,
            customerContactRelation: contactRelation,
            confirmDuplicate: false,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 403) {
        localStorage.removeItem(attemptKey);
        setConversionError(
          "当前无法转学员，请核对客户负责人、学校状态和建档权限。",
        );
        return;
      }
      if (!response.ok || !data?.conversion?.studentId) {
        setConversionError(
          response.status === 409
            ? "客户状态已变化或已转化，请刷新并核对。"
            : "转化结果未确认。请保留本表内容后重试。",
        );
        return;
      }
      localStorage.removeItem(attemptKey);
      setConversionResult(data);
      await Promise.all([
        client.invalidateQueries({ queryKey: ["customers", current] }),
        client.invalidateQueries({
          queryKey: ["customer-student-link", accountKey, conversionTarget.id],
        }),
      ]);
    } catch {
      setConversionError("转化结果未确认。请保留本表内容后重试。");
    } finally {
      conversionGuard.current = false;
      setConversionBusy(false);
    }
  }
  function restartLists(shared: boolean) {
    setPage(0);
    if (shared) setPoolPage(0);
    setSelectedCustomers(new Map());
    setPhoneDetail(null);
  }
  function clearFilters() {
    setFilterChannelId(undefined);
    setFilterSourceCategoryId(undefined);
    setFilterEffectiveConsult(undefined);
    restartLists(true);
  }
  const filtered =
    !!filterChannelId ||
    !!filterSourceCategoryId ||
    filterEffectiveConsult !== undefined;
  return (
    <Page>
      <PageHeader
        title="本人客户"
        description="查看本人负责的客户，按渠道和来源筛选。电话号码默认脱敏。"
        actions={
          <>
            {current &&
              (currentSchool?.canOverrideDuplicate ||
                currentSchool?.assignmentManageable) && (
                <DuplicateReviews
                  key={current}
                  schoolId={current}
                  onUnauthorized={onUnauthorized}
                />
              )}
            {currentSchool?.canManageConversionOwner ? (
              <Button
                onClick={() => setConversionPolicySchool(currentSchool.id)}
              >
                转学员规则
              </Button>
            ) : null}
            {currentSchool?.canManageRecyclePolicy ? (
              <Space wrap>
                <Button onClick={() => setClaimPolicyOpen(true)}>
                  公海认领规则
                </Button>
                <Button onClick={() => setRecyclePolicyOpen(true)}>
                  自动回收规则
                </Button>
                <Button onClick={() => setConsultPolicyOpen(true)}>
                  有效咨询阈值
                </Button>
              </Space>
            ) : null}
            <Button
              disabled={!current || rows.error instanceof AccessDenied}
              onClick={() => void rows.refetch()}
              loading={rows.isFetching}
            >
              刷新
            </Button>
          </>
        }
      />
      {schools.error ? (
        <Alert type="error" title={schools.error.message} showIcon />
      ) : null}
      {currentSchool && !currentSchool.phoneReadable ? (
        <Alert
          type="info"
          title="录入和查重需要该学校的完整电话查看权限；当前只能查看脱敏列表。"
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {pending ? (
        <Alert
          type="warning"
          showIcon
          title="存在待确认的请求。重新进入后请填写原姓名和电话；原渠道与来源已保留，可重试或取消该请求。"
          action={
            <Button disabled={busy} onClick={() => void cancel()}>
              取消此请求
            </Button>
          }
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {notice ? (
        <Alert
          type="info"
          title={notice}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {otherSchoolHint ? (
        <Alert
          type="warning"
          title="该号码在本机构其他校区已有客户，请核实后再建档"
          description="系统只提示命中范围，不展示对方客户、校区或归属人信息。"
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {duplicate ? (
        <Alert
          type="warning"
          title="本校发现相同联系电话。系统不会显示重复客户的身份信息。"
          description={
            currentSchool?.canOverrideDuplicate ? (
              <Space orientation="vertical" style={{ width: "100%" }}>
                <Input
                  aria-label="重复客户例外原因"
                  maxLength={300}
                  placeholder="填写例外录入原因"
                  value={duplicateOverrideReason}
                  onChange={(event) =>
                    setDuplicateOverrideReason(event.target.value)
                  }
                />
                <Space>
                  <Button disabled={busy} onClick={() => void cancel()}>
                    取消录入
                  </Button>
                  <Button
                    onClick={() => void create(duplicate.token)}
                    loading={busy}
                    disabled={
                      !canEdit ||
                      !duplicateOverrideReason.trim() ||
                      channelUnavailable ||
                      sourceUnavailable
                    }
                  >
                    提交主管审批
                  </Button>
                </Space>
              </Space>
            ) : (
              <Space orientation="vertical">
                <Typography.Text>
                  当前账号没有重复录入例外权限，请取消录入或联系主管处理。
                </Typography.Text>
                <Button disabled={busy} onClick={() => void cancel()}>
                  取消录入
                </Button>
              </Space>
            )
          }
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {currentSchool?.phoneReadable ? (
        <CustomerRemindersCard
          items={reminders.data?.items ?? []}
          error={reminders.error}
          fetching={reminders.isFetching}
          onRefresh={() => void reminders.refetch()}
          onOpenFollowup={setFollowupTarget}
        />
      ) : null}
      {globalSchool && canEdit && (
        <div>
          <Button
            type={showEntry ? "default" : "primary"}
            aria-expanded={showEntry || !!pending || !!duplicate}
            disabled={busy || !!pending || !!duplicate}
            onClick={() => setShowEntry((v) => !v)}
          >
            {showEntry ? "收起录入" : "新增客户"}
          </Button>
        </div>
      )}
      <div hidden={globalSchool && !showEntry && !pending && !duplicate}>
        <Panel ariaLabel="客户录入">
          <div className={stylesEntry.grid}>
            {!globalSchool && (
              <div>
                <span>所属学校</span>
                <Select
                  aria-label="客户所属学校"
                  style={{ minWidth: 180 }}
                  value={current}
                  disabled={busy || !!pending}
                  options={visibleSchools.map((item) => ({
                    value: item.id,
                    label: item.name,
                  }))}
                  onChange={(value) => {
                    setSchoolId(value);
                    setPage(0);
                    setChannelPage(0);
                    // 公海分页也要归零：它的 queryKey 含 page，不重置会去请求新学校的第 N 页。
                    setPoolPage(0);
                    setFilterChannelId(undefined);
                    setFilterSourceCategoryId(undefined);
                    setFilterEffectiveConsult(undefined);
                    setChannelId(undefined);
                    setSourceCategoryId(undefined);
                    setCampaignId(undefined);
                    setPhoneDetail(null);
                    setFollowupTarget(null);
                    setDuplicate(null);
                    setSelectedCustomers(new Map());
                  }}
                />
              </div>
            )}
            {canEdit || pending ? (
              <>
                <CustomerCreateFields
                  key={formKey}
                  disabled={busy || !!duplicate}
                  onDraftChange={(next) => {
                    draft.current = next;
                  }}
                  onEdit={() => {
                    setDuplicate(null);
                    setOtherSchoolHint(false);
                  }}
                  onPhoneBlur={() => void checkPhone()}
                />
                {visibleChannels ? (
                  <div>
                    <span>渠道（可选）</span>
                    <Select
                      aria-label="客户渠道"
                      allowClear
                      placeholder="选择渠道"
                      value={channelId}
                      disabled={busy || !!duplicate || !!pending}
                      style={{ width: "100%" }}
                      options={(visibleChannels.items ?? [])
                        .filter((item) => item.active || item.id === channelId)
                        .map((item) => ({ value: item.id, label: item.name }))}
                      onChange={(value) => {
                        setChannelId(value);
                        setDuplicate(null);
                      }}
                    />
                  </div>
                ) : null}
                {!sourceOptions.error ? (
                  <div>
                    <span>来源（可选）</span>
                    <Select
                      aria-label="客户来源"
                      allowClear
                      showSearch
                      optionFilterProp="label"
                      placeholder="选择来源"
                      value={sourceCategoryId}
                      loading={sourceOptions.isPending}
                      disabled={busy || !!duplicate || !!pending}
                      style={{ width: "100%" }}
                      options={visibleSourceOptions.map((item) => ({
                        value: item.id,
                        label: `${"　".repeat(Math.max(0, (item.level ?? 1) - 1))}${item.name}（${item.code}）`,
                      }))}
                      onChange={(value) => {
                        setSourceCategoryId(value);
                        setDuplicate(null);
                      }}
                    />
                  </div>
                ) : null}
                {visibleCampaigns ? (
                  <div>
                    <span>市场活动（可选）</span>
                    <Select
                      aria-label="客户归属活动"
                      allowClear
                      showSearch
                      optionFilterProp="label"
                      placeholder="选择市场活动"
                      value={campaignId}
                      loading={campaigns.isPending}
                      disabled={busy || !!duplicate || !!pending}
                      style={{ width: "100%" }}
                      options={visibleCampaigns.map((item) => ({
                        value: item.id,
                        label: item.name,
                      }))}
                      onChange={(value) => {
                        setCampaignId(value);
                        setDuplicate(null);
                      }}
                    />
                  </div>
                ) : null}
                {channelUnavailable && !pending ? (
                  <Button
                    disabled={busy}
                    onClick={() => {
                      setChannelId(undefined);
                      setDuplicate(null);
                    }}
                  >
                    不选择渠道
                  </Button>
                ) : null}
                {sourceUnavailable && !pending ? (
                  <Button
                    disabled={busy}
                    onClick={() => {
                      setSourceCategoryId(undefined);
                      setDuplicate(null);
                    }}
                  >
                    不选择来源
                  </Button>
                ) : null}
                <Button
                  type="primary"
                  loading={busy}
                  disabled={!canEdit || channelUnavailable || sourceUnavailable}
                  onClick={() => void create()}
                >
                  {pending ? "重试录入" : "录入客户"}
                </Button>
              </>
            ) : null}
          </div>
        </Panel>
      </div>
      {canReadChannels && channels.error ? (
        <Alert
          type="warning"
          title={channels.error.message}
          showIcon
          style={{ marginTop: 12 }}
        />
      ) : null}
      {sourceOptions.error ? (
        <Alert
          type="warning"
          title="来源暂不可用；仍可不选来源录入客户。"
          showIcon
          style={{ marginTop: 12 }}
        />
      ) : null}
      <CustomerFilters
        visibleChannels={visibleChannels}
        visibleSourceOptions={visibleSourceOptions}
        showSources={!sourceOptions.error}
        loadingSources={sourceOptions.isPending}
        filterChannelId={filterChannelId}
        filterSourceCategoryId={filterSourceCategoryId}
        filterEffectiveConsult={filterEffectiveConsult}
        setFilterChannelId={setFilterChannelId}
        setFilterSourceCategoryId={setFilterSourceCategoryId}
        setFilterEffectiveConsult={setFilterEffectiveConsult}
        onFilter={restartLists}
        onReset={clearFilters}
        channelPage={channelPage}
        setChannelPage={setChannelPage}
        locked={busy || !!pending}
        poolReadable={!!currentSchool?.poolReadable}
      />
      <Panel
        ariaLabel="本人客户列表"
        head={<strong>客户名单</strong>}
        headEnd={
          currentSchool?.assignmentManageable ? (
            <Button
              disabled={busy || !rows.isSuccess || selectedCustomers.size === 0}
              onClick={() => {
                setBatchAssignmentAccount(undefined);
                setBatchAssignmentReason("");
                setBatchAssignmentRequestId(undefined);
                setBatchAssignmentOpen(true);
              }}
            >
              批量转派
              {selectedCustomers.size ? `（${selectedCustomers.size}）` : ""}
            </Button>
          ) : null
        }
        footer={
          !rows.isSuccess || schools.error ? null : (
            <SimplePager
              page={page}
              hasMore={!!rows.data?.hasMore}
              onPrev={() => {
                setPage(page - 1);
                setPhoneDetail(null);
                setSelectedCustomers(new Map());
              }}
              onNext={() => {
                setPage(page + 1);
                setPhoneDetail(null);
                setSelectedCustomers(new Map());
              }}
              disabled={busy || !!schools.error}
            />
          )
        }
      >
        <QueryContent
          embedded
          invalid={
            !current && !schools.isPending ? "当前没有可查看的学校" : undefined
          }
          error={rows.error}
          loading={rows.isPending}
          errorTitle="客户列表加载失败"
          onRetry={() => void rows.refetch()}
        >
          <Table<Customer>
            locale={{
              emptyText: (
                <StateBlock
                  title={filtered ? "没有符合条件的客户" : "暂无本人负责的客户"}
                  action={
                    filtered ? (
                      <Button onClick={clearFilters}>清空筛选</Button>
                    ) : undefined
                  }
                />
              ),
            }}
            scroll={{ x: 1280 }}
            rowKey={(row) => row.id!}
            rowSelection={
              currentSchool?.assignmentManageable
                ? {
                    getCheckboxProps: (row) => ({ disabled: row.sharedOnly }),
                    selectedRowKeys: [...selectedCustomers.keys()],
                    onChange: (_keys, selectedRows) =>
                      setSelectedCustomers(
                        new Map(
                          selectedRows
                            .filter((row) => !!row.id)
                            .map((row) => [row.id!, row]),
                        ),
                      ),
                  }
                : undefined
            }
            loading={rows.isFetching}
            dataSource={schools.error ? [] : (rows.data?.items ?? [])}
            pagination={false}
            columns={[
              { title: "客户姓名", dataIndex: "name" },
              { title: "联系电话", dataIndex: "maskedPhone" },
              {
                title: "来源",
                dataIndex: "sourceCategoryName",
                render: (value: string | null | undefined) => value ?? "未填写",
              },
              {
                title: "活动",
                dataIndex: "campaignName",
                render: (value: string | null | undefined) => value ?? "—",
              },
              {
                title: "有效咨询",
                dataIndex: "effectiveConsultAt",
                render: (value: string | null | undefined) =>
                  value ? value.slice(0, 10) : "—",
              },
              {
                title: "操作",
                render: (_, row) =>
                  !rows.error && !schools.error && row.id ? (
                    <Space>
                      {currentSchool?.phoneReadable ? (
                        <>
                          <Button
                            disabled={busy}
                            onClick={() => void reveal(row.id!)}
                          >
                            查看完整电话
                          </Button>
                          <Button
                            disabled={busy}
                            onClick={() => setFollowupTarget(row.id!)}
                          >
                            跟进记录
                          </Button>
                        </>
                      ) : null}
                      {row.sharedOnly ? (
                        <Typography.Text type="secondary">
                          共享只读
                        </Typography.Text>
                      ) : null}
                      {!row.sharedOnly && currentSchool?.poolManageable ? (
                        <Button
                          disabled={busy}
                          onClick={() =>
                            void poolAction(
                              row.id!,
                              row.version ?? 0,
                              "release-to-pool",
                            )
                          }
                        >
                          转入公海
                        </Button>
                      ) : null}
                      {!row.sharedOnly &&
                      currentSchool?.assignmentManageable ? (
                        <Button
                          disabled={busy}
                          onClick={() => {
                            setAssignmentTarget(row);
                            setAssignmentAccount(undefined);
                            setAssignmentReason("");
                            setAssignmentRequestId(newRequestId());
                          }}
                        >
                          转派负责人
                        </Button>
                      ) : null}
                      {!row.sharedOnly &&
                      currentSchool?.maintainable &&
                      canReadCampaigns ? (
                        <Button
                          disabled={busy}
                          onClick={() => {
                            setCampaignTarget(row);
                            setCampaignChoice(row.campaignId);
                            setCampaignRequestId(newRequestId());
                          }}
                        >
                          归属活动
                        </Button>
                      ) : null}
                      {row.ownedByMe &&
                      currentSchool?.maintainable &&
                      currentSchool.phoneReadable ? (
                        <Button
                          disabled={busy}
                          onClick={() => setBasicsTarget(row)}
                        >
                          修改资料
                        </Button>
                      ) : null}
                      {!row.sharedOnly &&
                      currentSchool?.maintainable &&
                      currentSchool.phoneReadable ? (
                        <Button
                          disabled={busy}
                          onClick={() => setProfileTarget(row)}
                        >
                          签约与在读
                        </Button>
                      ) : null}
                      {canShare && row.ownedByMe ? (
                        <Button
                          disabled={busy}
                          onClick={() => setShareTarget(row)}
                        >
                          申请共享
                        </Button>
                      ) : null}
                      {!row.sharedOnly && currentSchool?.maintainable ? (
                        <>
                          {currentSchool.phoneReadable && canConvert ? (
                            <Button
                              disabled={busy}
                              onClick={() => {
                                setConversionTarget(row);
                                setStudentName("");
                                setContactRelation("GUARDIAN");
                                setConversionError("");
                                setConversionResult(null);
                              }}
                            >
                              转为学员
                            </Button>
                          ) : null}
                          <Button
                            disabled={busy}
                            onClick={() => {
                              setMergeSource(row);
                              setMergePrimaryId(undefined);
                            }}
                          >
                            合并客户
                          </Button>
                          <Button
                            disabled={busy}
                            onClick={() => setMergeHistoryFor(row.id!)}
                          >
                            合并记录
                          </Button>
                        </>
                      ) : null}
                    </Space>
                  ) : null,
              },
            ]}
          />
        </QueryContent>
      </Panel>
      {currentSchool?.poolReadable ? (
        <CustomerPoolCard
          items={poolRows.data?.items ?? []}
          error={poolRows.error}
          fetching={poolRows.isFetching}
          busy={busy}
          maintainable={!!currentSchool.maintainable}
          hasMore={!!poolRows.data?.hasMore}
          page={poolPage}
          onPrev={() => setPoolPage(poolPage - 1)}
          onNext={() => setPoolPage(poolPage + 1)}
          onClaim={(row) => void poolAction(row.id!, row.version ?? 0, "claim")}
          onTransfer={canTransfer ? (row) => setTransferTarget(row) : undefined}
        />
      ) : null}
      {currentSchool?.poolReadable && currentSchool.poolManageable ? (
        <CustomerClaimRequestsCard
          items={claimRequests.data?.items ?? []}
          error={claimRequests.error}
          fetching={claimRequests.isFetching}
          busy={busy}
          onRefresh={() => void claimRequests.refetch()}
          onDecide={(request, approve, reason) =>
            void decideCustomerClaim(request, approve, reason)
          }
        />
      ) : null}
      {campaignTarget ? (
        <Modal
          open
          title="归属市场活动"
          okText="保存"
          cancelText="取消"
          confirmLoading={campaignBusy}
          onCancel={() => {
            setCampaignTarget(null);
            setCampaignRequestId(undefined);
            setCampaignChoice(undefined);
          }}
          onOk={() => void assignCustomerCampaign()}
        >
          <Space direction="vertical" style={{ width: "100%" }}>
            <Typography.Text type="secondary">
              客户：{campaignTarget.name ?? "—"}
            </Typography.Text>
            <Select
              aria-label="活动归属选择"
              allowClear
              showSearch
              optionFilterProp="label"
              placeholder="不归属任何活动"
              style={{ width: "100%" }}
              value={campaignChoice}
              options={(visibleCampaigns ?? []).map((item) => ({
                value: item.id,
                label: item.name,
              }))}
              onChange={(value) => setCampaignChoice(value)}
            />
            {!visibleCampaigns ? (
              <Alert
                type="warning"
                title="没有市场活动查看权限，无法在此调整归属。"
                showIcon
              />
            ) : null}
          </Space>
        </Modal>
      ) : null}
      {followupTarget &&
      currentSchool?.phoneReadable &&
      !schools.error &&
      !rows.error ? (
        <CustomerFollowups
          key={followupTarget}
          customerId={followupTarget}
          accountKey={accountKey}
          canEdit={
            canEdit &&
            !rows.data?.items?.some(
              (item) => item.id === followupTarget && item.sharedOnly,
            )
          }
          onClose={() => {
            setFollowupTarget(null);
            // 跟进可能改变有效咨询达成时间，关闭后一并刷新客户列表与提醒。
            void client.invalidateQueries({
              queryKey: ["customer-reminders", current],
            });
            void client.invalidateQueries({ queryKey: ["customers", current] });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {recyclePolicyOpen && currentSchool?.canManageRecyclePolicy ? (
        <CustomerRecyclePolicyEditor
          key={currentSchool.id}
          schoolId={currentSchool.id!}
          onClose={() => setRecyclePolicyOpen(false)}
          onUnauthorized={onUnauthorized}
          onUpdated={() => {
            setRecyclePolicyOpen(false);
            setNotice("自动回收规则已保存；未启用规则不会触发自动回收。");
          }}
        />
      ) : null}
      {consultPolicyOpen && currentSchool?.canManageRecyclePolicy ? (
        <CustomerConsultPolicyEditor
          key={currentSchool.id}
          schoolId={currentSchool.id!}
          onClose={() => setConsultPolicyOpen(false)}
          onUnauthorized={onUnauthorized}
          onUpdated={() => {
            setConsultPolicyOpen(false);
            setNotice("有效咨询阈值已保存，新阈值只影响之后提交的跟进。");
          }}
        />
      ) : null}{" "}
      {claimPolicyOpen && currentSchool?.canManageRecyclePolicy ? (
        <CustomerClaimPolicyEditor
          schoolId={currentSchool.id!}
          onClose={() => setClaimPolicyOpen(false)}
          onUnauthorized={onUnauthorized}
          onUpdated={() => {
            setClaimPolicyOpen(false);
            setNotice("公海认领规则已保存。");
          }}
        />
      ) : null}
      {basicsTarget?.id &&
      basicsTarget.schoolId === current &&
      currentSchool?.maintainable &&
      currentSchool.phoneReadable ? (
        <CustomerBasicsDialog
          key={basicsTarget.id}
          customer={basicsTarget}
          onUnauthorized={onUnauthorized}
          onClose={() => setBasicsTarget(null)}
          onSaved={() => {
            setBasicsTarget(null);
            setNotice("客户基础资料已保存。");
            void client.invalidateQueries({ queryKey: ["customers", current] });
          }}
        />
      ) : null}
      {profileTarget && currentSchool?.id ? (
        <CustomerProfileDialog
          key={profileTarget.id}
          customerId={profileTarget.id!}
          customerName={profileTarget.name ?? ""}
          schoolId={currentSchool.id}
          onClose={() => setProfileTarget(null)}
          onSaved={() => {
            setProfileTarget(null);
            setNotice("客户签约与在读状态已保存。");
            void client.invalidateQueries({ queryKey: ["customers", current] });
          }}
        />
      ) : null}
      {shareTarget && shareTarget.schoolId === current && canShare ? (
        <ShareRequestDialog
          key={shareTarget.id}
          customerId={shareTarget.id!}
          customerName={shareTarget.name ?? ""}
          employees={(assignees.data ?? []).filter(
            (employee) =>
              !!employee.accountId && employee.accountId !== currentAccountId,
          )}
          onClose={() => setShareTarget(null)}
          onCreated={() => {
            setNotice("共享申请已提交，等待审批。");
            void client.invalidateQueries({
              queryKey: ["customer-access-requests"],
            });
          }}
        />
      ) : null}
      {transferTarget && currentSchool?.id ? (
        <TransferRequestDialog
          key={transferTarget.id}
          customerId={transferTarget.id!}
          customerName={transferTarget.name ?? ""}
          applicantId={currentAccountId}
          onClose={() => setTransferTarget(null)}
          onCreated={() => {
            setNotice("公转私申请已提交，等待审批。");
            void client.invalidateQueries({
              queryKey: ["customer-access-requests"],
            });
          }}
        />
      ) : null}
      {conversionPolicySchool &&
      conversionPolicySchool === currentSchool?.id &&
      currentSchool.canManageConversionOwner ? (
        <StudentConversionPolicyEditor
          key={conversionPolicySchool}
          schoolId={conversionPolicySchool}
          onClose={() => setConversionPolicySchool(undefined)}
          onSaved={() => {
            setConversionPolicySchool(undefined);
            setNotice("转学员规则已保存。");
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      <Modal
        title="转派客户负责人"
        open={!!assignmentTarget}
        confirmLoading={busy}
        okText="确认转派"
        okButtonProps={{
          disabled:
            !assignmentAccount ||
            !assignmentReason.trim() ||
            assignmentReason.trim().length > 300,
        }}
        onOk={() => void assignCustomerOwner()}
        onCancel={() => {
          setAssignmentTarget(null);
          setAssignmentRequestId(undefined);
        }}
      >
        <Typography.Paragraph>
          将“{assignmentTarget?.name}
          ”转派给同校在职且已绑定有效账号的员工。客户版本和跟进历史会保留。
        </Typography.Paragraph>
        {assignees.error ? (
          <Alert type="error" title={assignees.error.message} showIcon />
        ) : null}
        <Space orientation="vertical" style={{ width: "100%" }}>
          <Select
            aria-label="新负责人"
            placeholder="选择新负责人"
            loading={assignees.isFetching}
            value={assignmentAccount}
            onChange={(value) => {
              setAssignmentAccount(value);
              setAssignmentRequestId(newRequestId());
            }}
            options={(assignees.data ?? []).map((employee) => ({
              value: employee.accountId!,
              label: employee.name,
            }))}
          />
          <Input.TextArea
            aria-label="转派原因"
            placeholder="填写转派原因"
            maxLength={300}
            value={assignmentReason}
            onChange={(event) => {
              setAssignmentReason(event.target.value);
              setAssignmentRequestId(newRequestId());
            }}
          />
        </Space>
      </Modal>
      <Modal
        title={`批量转派客户（${selectedCustomers.size}）`}
        open={batchAssignmentOpen}
        confirmLoading={busy}
        okText="确认批量转派"
        okButtonProps={{
          disabled:
            !batchAssignmentAccount ||
            !batchAssignmentReason.trim() ||
            batchAssignmentReason.trim().length > 300 ||
            selectedCustomers.size === 0 ||
            selectedCustomers.size > 100,
        }}
        onOk={() => void assignSelectedCustomerOwners()}
        onCancel={() => {
          setBatchAssignmentOpen(false);
          setBatchAssignmentRequestId(undefined);
        }}
      >
        <Typography.Paragraph>
          本次选中的客户会作为一个事务统一转派；任一客户版本或负责人校验失败时整批不生效。每位客户保留原跟进记录并写入转派历史。
        </Typography.Paragraph>
        {assignees.error ? (
          <Alert type="error" title={assignees.error.message} showIcon />
        ) : null}
        <Space orientation="vertical" style={{ width: "100%" }}>
          <Select
            aria-label="批量新负责人"
            placeholder="选择同校负责人"
            loading={assignees.isFetching}
            value={batchAssignmentAccount}
            onChange={(value) => {
              setBatchAssignmentAccount(value);
              setBatchAssignmentRequestId(undefined);
            }}
            options={(assignees.data ?? []).map((employee) => ({
              value: employee.accountId!,
              label: employee.name,
            }))}
          />
          <Input.TextArea
            aria-label="批量转派原因"
            placeholder="填写批量转派原因"
            maxLength={300}
            value={batchAssignmentReason}
            onChange={(event) => {
              setBatchAssignmentReason(event.target.value);
              setBatchAssignmentRequestId(undefined);
            }}
          />
        </Space>
      </Modal>
      <Modal
        title="客户转学员"
        open={!!conversionTarget}
        confirmLoading={conversionBusy}
        okText={conversionResult ? "完成" : "创建学员并关联"}
        okButtonProps={{
          disabled:
            !!conversionLink.data?.studentId ||
            !!conversionResult?.conversion?.studentId,
        }}
        onOk={() => {
          if (conversionResult?.conversion?.studentId) {
            setConversionTarget(null);
            return;
          }
          void convertCustomerToStudent();
        }}
        onCancel={() => {
          setConversionTarget(null);
          setConversionResult(null);
        }}
      >
        <Typography.Paragraph>
          学员档案不会自动沿用客户姓名。请填写学员姓名，并确认客户联系人与学员的关系；客户姓名和电话会保存为主要联系人。重复学员提示只供核对，不会自动合并档案。
        </Typography.Paragraph>
        {conversionLink.error ? (
          <Alert type="error" title={conversionLink.error.message} showIcon />
        ) : null}
        {conversionError ? (
          <Alert
            type="error"
            title={conversionError}
            showIcon
            style={{ marginBottom: 12 }}
          />
        ) : null}
        {conversionResult?.conversion?.studentId ||
        conversionLink.data?.studentId ? (
          <>
            <Typography.Paragraph>
              已关联学员档案：
              {conversionResult?.conversion?.studentId ??
                conversionLink.data?.studentId}
            </Typography.Paragraph>
            {(conversionResult?.creation?.possibleDuplicates?.length ?? 0) >
            0 ? (
              <Alert
                type="warning"
                title={`创建时发现 ${conversionResult!.creation!.possibleDuplicates!.length} 条可能重复的学员档案，请进入学员档案核对。`}
                showIcon
              />
            ) : null}
          </>
        ) : (
          <Space orientation="vertical" style={{ width: "100%" }}>
            <Input
              aria-label="学员姓名"
              placeholder="学员姓名"
              maxLength={50}
              value={studentName}
              onChange={(event) => setStudentName(event.target.value)}
              disabled={conversionBusy}
            />
            <Select
              aria-label="客户联系人与学员关系"
              value={contactRelation}
              onChange={setContactRelation}
              disabled={conversionBusy}
              options={[
                { value: "FATHER", label: "父亲" },
                { value: "MOTHER", label: "母亲" },
                { value: "GUARDIAN", label: "监护人" },
                { value: "OTHER", label: "其他" },
              ]}
            />
          </Space>
        )}
      </Modal>
      <Modal
        title="合并重复客户"
        open={!!mergeSource}
        confirmLoading={busy}
        okText="确认合并"
        okButtonProps={{ disabled: !mergePrimaryId }}
        onOk={() => void mergeCustomer()}
        onCancel={() => {
          setMergeSource(null);
          setMergePrimaryId(undefined);
        }}
      >
        <Typography.Paragraph>
          将“{mergeSource?.name}
          ”作为副档合并到所选主档。副档会从本人客户列表隐藏，原档、跟进和请求记录保留；可从主档撤销合并。此操作不迁移学员或资金。
        </Typography.Paragraph>
        <Select
          aria-label="合并主档客户"
          placeholder="选择保留的主档客户"
          value={mergePrimaryId}
          onChange={setMergePrimaryId}
          style={{ width: "100%" }}
          options={(rows.data?.items ?? [])
            .filter(
              (item) =>
                !item.sharedOnly && item.id && item.id !== mergeSource?.id,
            )
            .map((item) => ({ value: item.id!, label: item.name }))}
        />
      </Modal>
      <Modal
        title="已合并的客户副档"
        open={!!mergeHistoryFor}
        footer={<Button onClick={() => setMergeHistoryFor(null)}>关闭</Button>}
        onCancel={() => setMergeHistoryFor(null)}
      >
        {mergedRows.error ? (
          <Alert type="error" title={mergedRows.error.message} showIcon />
        ) : null}
        <Table<MergedCustomer>
          rowKey={(row) => row.sourceId!}
          size="small"
          loading={mergedRows.isFetching}
          dataSource={mergedRows.data ?? []}
          pagination={false}
          locale={{ emptyText: "该客户暂无合并副档" }}
          columns={[
            { title: "副档客户", dataIndex: "name" },
            { title: "合并时间", dataIndex: "mergedAt" },
            {
              title: "操作",
              render: (_: unknown, row) => (
                <Button
                  disabled={busy}
                  onClick={() => void reverseCustomerMerge(row)}
                >
                  撤销合并
                </Button>
              ),
            },
          ]}
        />
      </Modal>
      <Modal
        title="完整联系电话"
        open={
          phoneDetail !== null &&
          !!currentSchool?.phoneReadable &&
          !schools.error &&
          !rows.error
        }
        onCancel={() => setPhoneDetail(null)}
        footer={<Button onClick={() => setPhoneDetail(null)}>关闭</Button>}
      >
        <Typography.Text>{phoneDetail}</Typography.Text>
      </Modal>
    </Page>
  );
}
