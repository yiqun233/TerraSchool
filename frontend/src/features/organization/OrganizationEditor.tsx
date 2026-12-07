import { useRef, useState } from "react";
import {
  Alert,
  Button,
  Col,
  Divider,
  Form,
  Input,
  Modal,
  Row,
  Select,
  Space,
} from "antd";
import { useQuery } from "@tanstack/react-query";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";

type Unit = components["schemas"]["OrganizationUnit"];
type Create = components["schemas"]["CreateOrganizationUnit"];
type Draft = {
  schoolId: string;
  kind: string;
  name: string;
  code: string;
  shortName: string;
  address: string;
  postalCode: string;
  busRoutes: string;
  managerName: string;
  longitude: string;
  latitude: string;
  schoolLicenseNumber: string;
  taxpayerName: string;
  approvalAuthority: string;
  registrationAuthority: string;
  phone: string;
  fax: string;
  schoolLicenseValidFrom: string;
  schoolLicenseValidTo: string;
  icpRecordNumber: string;
  unifiedSocialCreditCode: string;
  businessLicenseValidFrom: string;
  businessLicenseValidTo: string;
  businessHours: string;
  district: string;
  contractTemplateType: string;
  areaGroupId: string;
};

/** 旧系统内置的 9 个合同模板类型，不由客户维护，所以写死在这里。 */
const CONTRACT_TEMPLATES = [
  { value: "1", label: "1 一对一全款" },
  { value: "2", label: "2 一对一定金" },
  { value: "3", label: "3 作业班" },
  { value: "4", label: "4 班课" },
  { value: "5", label: "5 市场活动产品" },
  { value: "6", label: "6 备用合同" },
  { value: "7", label: "7 AI 英语合同" },
  { value: "8", label: "8 校区合同模板（大连）" },
  { value: "9", label: "9 校区合同模板（苏州）" },
];

const DATE_FORMAT = "YYYY-MM-DD";
const DATE_RULE = {
  pattern: /^\d{4}-\d{2}-\d{2}$/,
  message: `日期格式为 ${DATE_FORMAT}`,
};

function coordinateRule(limit: number) {
  return {
    validator: async (_rule: unknown, value: string | undefined) => {
      const text = value?.trim();
      if (
        text &&
        (!/^[+-]?\d{1,3}(?:\.\d{1,8})?$/.test(text) ||
          Math.abs(Number(text)) > limit)
      )
        throw new Error(`请输入 -${limit} 到 ${limit} 的坐标，最多 8 位小数`);
    },
  };
}

function traceReference(response: Response) {
  const trace = response.headers?.get("X-Trace-Id");
  return trace &&
    /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(
      trace,
    )
    ? `（追踪编号：${trace}）`
    : "";
}

/** 修改通过完整业务动作提交，不使用查询重试或乐观名称覆盖。 */
/**
 * 新增或修改校区 / 部门。
 *
 * <p>传 schoolId 与 kind 时两者固定：挂在学校页的某个 tab 上用时，所属学校与类型由上下文决定，
 * 不再让人每次重选；不传则沿用原来的“先选学校再选类型”。
 *
 * <p>校区资料按旧系统校区编辑框分三组：基本信息、证照与资质、其他。
 * 新增时只建节点，资料在编辑里补，避免表单里填了却不落库。
 */
export function OrganizationEditor({
  selected,
  onSaved,
  identityKey,
  schoolId,
  kind,
  label,
}: {
  selected?: Unit;
  onSaved: () => void;
  identityKey: string;
  schoolId?: string;
  kind?: "CAMPUS" | "DEPARTMENT";
  label?: string;
}) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [schoolSearch, setSchoolSearch] = useState("");
  const [locked, setLocked] = useState(false);
  const [groupOpen, setGroupOpen] = useState(false);
  const [groupName, setGroupName] = useState("");
  const [groupBusy, setGroupBusy] = useState(false);
  const [groupError, setGroupError] = useState("");
  const [form] = Form.useForm<Draft>();
  const pending = useRef<Create | null>(null);
  const inFlight = useRef(false);
  const renameSnapshot = useRef<{
    id: string;
    version: number | undefined;
  } | null>(null);
  const grants = useQuery({
    queryKey: ["organization-capabilities", identityKey],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/capabilities",
        { signal },
      );
      if (!response.ok) throw new Error("无法读取维护权限");
      return data;
    },
  });
  const schools = grants.data?.editableSchoolIds ?? [];
  const schoolOptions = useQuery({
    queryKey: ["organization-school-options", identityKey, schoolSearch],
    enabled: open && !selected && !schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/school-options",
        { signal, params: { query: { search: schoolSearch } } },
      );
      if (!response.ok) throw new Error("无法读取学校选项");
      return data;
    },
  });
  const groupSchoolId = selected?.schoolId ?? schoolId;
  const areaGroups = useQuery({
    queryKey: ["organization-area-groups", identityKey, groupSchoolId],
    enabled: open && selected?.kind === "CAMPUS" && Boolean(groupSchoolId),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/schools/{schoolId}/area-groups",
        { signal, params: { path: { schoolId: groupSchoolId! } } },
      );
      if (!response.ok) throw new Error("无法读取校区大区分组");
      return data;
    },
  });
  const allowed = selected
    ? selected.kind !== "SCHOOL" && schools.includes(selected.schoolId ?? "")
    : schoolId
      ? schools.includes(schoolId)
      : schools.length > 0;
  if (!allowed || grants.error) return null;
  function begin() {
    setError("");
    setLocked(false);
    pending.current = null;
    renameSnapshot.current = selected
      ? { id: selected.id!, version: selected.version }
      : null;
    form.setFieldsValue({
      schoolId: selected?.schoolId ?? schoolId,
      kind: selected?.kind ?? kind ?? "CAMPUS",
      name: selected?.name ?? "",
      code: selected?.code ?? "",
      shortName: selected?.shortName ?? "",
      address: selected?.address ?? "",
      postalCode: selected?.postalCode ?? "",
      busRoutes: selected?.busRoutes ?? "",
      managerName: selected?.managerName ?? "",
      longitude: selected?.longitude ?? "",
      latitude: selected?.latitude ?? "",
      schoolLicenseNumber: selected?.schoolLicenseNumber ?? "",
      taxpayerName: selected?.taxpayerName ?? "",
      approvalAuthority: selected?.approvalAuthority ?? "",
      registrationAuthority: selected?.registrationAuthority ?? "",
      phone: selected?.phone ?? "",
      fax: selected?.fax ?? "",
      schoolLicenseValidFrom: selected?.schoolLicenseValidFrom ?? "",
      schoolLicenseValidTo: selected?.schoolLicenseValidTo ?? "",
      icpRecordNumber: selected?.icpRecordNumber ?? "",
      unifiedSocialCreditCode: selected?.unifiedSocialCreditCode ?? "",
      businessLicenseValidFrom: selected?.businessLicenseValidFrom ?? "",
      businessLicenseValidTo: selected?.businessLicenseValidTo ?? "",
      businessHours: selected?.businessHours ?? "",
      district: selected?.district ?? "",
      contractTemplateType: selected?.contractTemplateType ?? "",
      areaGroupId: selected?.areaGroupId ?? "",
    });
    setOpen(true);
  }
  async function createGroup() {
    const name = groupName.trim();
    if (!name) {
      setGroupError("请输入分组名称");
      return;
    }
    setGroupBusy(true);
    setGroupError("");
    try {
      const token = await csrf();
      const result = await api.POST("/api/organization/area-groups", {
        headers: { [token.headerName!]: token.token! },
        body: { requestId: newRequestId(), schoolId: groupSchoolId!, name },
      });
      if (!result.response.ok)
        throw new Error(
          result.response.status === 409
            ? "这所学校已有同名分组"
            : "新建分组被拒绝，请核对权限和输入",
        );
      setGroupOpen(false);
      setGroupName("");
      const refreshed = await areaGroups.refetch();
      const created = refreshed.data?.find((item) => item.name === name);
      if (created?.id) form.setFieldValue("areaGroupId", created.id);
    } catch (e) {
      setGroupError((e as Error).message);
    } finally {
      setGroupBusy(false);
    }
  }
  async function save(values: Draft) {
    if (inFlight.current) return;
    if (
      selected?.kind === "CAMPUS" &&
      Boolean(values.longitude?.trim()) !== Boolean(values.latitude?.trim())
    ) {
      setError("请同时填写或清空经度和纬度");
      return;
    }
    inFlight.current = true;
    setBusy(true);
    setError("");
    let reference = "";
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      if (selected) {
        const snapshot = renameSnapshot.current!;
        const result = await api.POST("/api/organization/units/{id}/rename", {
          params: { path: { id: snapshot.id } },
          headers,
          body: {
            expectedVersion: snapshot.version,
            name: values.name,
            ...(selected.kind === "CAMPUS"
              ? {
                  code: values.code,
                  shortName: values.shortName,
                  address: values.address,
                  postalCode: values.postalCode,
                  busRoutes: values.busRoutes,
                  managerName: values.managerName,
                  longitude: values.longitude,
                  latitude: values.latitude,
                  schoolLicenseNumber: values.schoolLicenseNumber,
                  taxpayerName: values.taxpayerName,
                  approvalAuthority: values.approvalAuthority,
                  registrationAuthority: values.registrationAuthority,
                  phone: values.phone,
                  fax: values.fax,
                  schoolLicenseValidFrom: values.schoolLicenseValidFrom,
                  schoolLicenseValidTo: values.schoolLicenseValidTo,
                  icpRecordNumber: values.icpRecordNumber,
                  unifiedSocialCreditCode: values.unifiedSocialCreditCode,
                  businessLicenseValidFrom: values.businessLicenseValidFrom,
                  businessLicenseValidTo: values.businessLicenseValidTo,
                  businessHours: values.businessHours,
                  district: values.district,
                  contractTemplateType: values.contractTemplateType,
                  areaGroupId: values.areaGroupId,
                }
              : {}),
          },
        });
        reference = traceReference(result.response);
        if (!result.response.ok)
          throw new Error(
            result.response.status === 409
              ? "版本已变更或编号重复，请关闭窗口并刷新后核对资料"
              : "保存被拒绝，请核对权限和输入",
          );
      } else {
        pending.current ??= {
          requestId: newRequestId(),
          schoolId: values.schoolId,
          kind: values.kind,
          name: values.name,
        };
        setLocked(true);
        const result = await api.POST("/api/organization/units", {
          headers,
          body: pending.current,
        });
        reference = traceReference(result.response);
        if (!result.response.ok) {
          // 网关错误或服务器响应失败不能证明事务未提交，必须保留同一请求身份。
          if (result.response.status >= 500 || result.response.status === 408)
            throw new Error("提交结果尚未确认");
          pending.current = null;
          setLocked(false);
          throw new Error(
            result.response.status === 409
              ? "请求身份与原提交不一致"
              : "新增被拒绝，请核对权限和输入",
          );
        }
      }
      setOpen(false);
      pending.current = null;
      setLocked(false);
      onSaved();
    } catch (e) {
      setError(
        (pending.current
          ? "提交结果尚未确认，输入已保留，请点击保存重试同一请求。"
          : (e as Error).message) + reference,
      );
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }
  const campusForm = selected?.kind === "CAMPUS";
  return (
    <>
      <Button
        size={selected ? "small" : undefined}
        onClick={begin}
        disabled={open || busy}
      >
        {selected
          ? selected.kind === "CAMPUS"
            ? "编辑校区资料"
            : "改名"
          : (label ?? "新增校区 / 部门")}
      </Button>
      <Modal
        title={
          selected
            ? selected.kind === "CAMPUS"
              ? "校区资料"
              : "组织改名"
            : "新增校区 / 部门"
        }
        width={campusForm ? 880 : 520}
        open={open}
        onCancel={() => {
          if (!locked && !busy) setOpen(false);
        }}
        closable={!locked && !busy}
        keyboard={!locked && !busy}
        mask={{ closable: false }}
        footer={
          <Space>
            <Button disabled={locked || busy} onClick={() => setOpen(false)}>
              取消
            </Button>
            <Button type="primary" loading={busy} onClick={() => form.submit()}>
              保存
            </Button>
          </Space>
        }
      >
        {error ? <Alert title={error} type="error" showIcon /> : null}
        <Form
          form={form}
          layout="vertical"
          onFinish={save}
          disabled={busy || locked}
        >
          {!selected && !schoolId ? (
            <Form.Item
              name="schoolId"
              label="所属学校"
              rules={[{ required: true, message: "请选择学校" }]}
            >
              <Select
                disabled={locked || busy}
                showSearch={{
                  filterOption: false,
                  onSearch: setSchoolSearch,
                }}
                placeholder="输入学校名称查找"
                loading={schoolOptions.isFetching}
                options={(schoolOptions.data ?? []).map((unit) => ({
                  value: unit.id,
                  label: unit.name,
                }))}
              />
            </Form.Item>
          ) : (
            <Form.Item name="schoolId" hidden>
              <Input type="hidden" />
            </Form.Item>
          )}
          {!selected && !kind ? (
            <Form.Item name="kind" label="类型" rules={[{ required: true }]}>
              <Select
                disabled={locked || busy}
                options={[
                  { value: "CAMPUS", label: "校区" },
                  { value: "DEPARTMENT", label: "部门" },
                ]}
              />
            </Form.Item>
          ) : (
            <Form.Item name="kind" hidden>
              <Input type="hidden" />
            </Form.Item>
          )}
          <Form.Item
            name="name"
            label="名称"
            rules={[
              { required: true, whitespace: true, message: "请输入名称" },
              { max: 100, message: "名称最多100字符" },
            ]}
          >
            <Input disabled={locked || busy} maxLength={100} />
          </Form.Item>
          {campusForm ? (
            <>
              <Divider plain>基本信息</Divider>
              <Row gutter={16}>
                <Col span={12}>
                  <Form.Item
                    name="code"
                    label="编号"
                    rules={[
                      {
                        pattern: /^[A-Za-z0-9]{1,20}$/,
                        message: "编号由数字和字母组成，长度不能超过20位",
                      },
                    ]}
                  >
                    <Input maxLength={20} placeholder="可留空" />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="shortName"
                    label="简称"
                    rules={[{ max: 20 }]}
                  >
                    <Input maxLength={20} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="areaGroupId"
                    label={
                      <Space size={4}>
                        校区分组
                        <Button
                          type="link"
                          size="small"
                          style={{ padding: 0, height: "auto" }}
                          disabled={busy || locked || !groupSchoolId}
                          onClick={() => {
                            setGroupError("");
                            setGroupOpen(true);
                          }}
                        >
                          新建
                        </Button>
                      </Space>
                    }
                  >
                    <Select
                      allowClear
                      placeholder="未分组"
                      loading={areaGroups.isFetching}
                      options={(areaGroups.data ?? []).map((group) => ({
                        value: group.id,
                        label: group.name,
                      }))}
                    />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="managerName"
                    label="负责人"
                    rules={[{ max: 100 }]}
                  >
                    <Input maxLength={100} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item name="phone" label="电话" rules={[{ max: 50 }]}>
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item name="fax" label="传真" rules={[{ max: 50 }]}>
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="businessHours"
                    label="营业时间"
                    rules={[{ max: 100 }]}
                  >
                    <Input maxLength={100} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="postalCode"
                    label="邮编"
                    rules={[{ max: 50 }]}
                  >
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="district"
                    label="区/县"
                    rules={[{ max: 50 }]}
                  >
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="longitude"
                    label="经度"
                    rules={[coordinateRule(180)]}
                  >
                    <Input inputMode="decimal" />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="latitude"
                    label="纬度"
                    rules={[coordinateRule(90)]}
                  >
                    <Input inputMode="decimal" />
                  </Form.Item>
                </Col>
                <Col span={24}>
                  <Form.Item name="address" label="地址" rules={[{ max: 200 }]}>
                    <Input maxLength={200} />
                  </Form.Item>
                </Col>
                <Col span={24}>
                  <Form.Item
                    name="busRoutes"
                    label="乘车路线"
                    rules={[{ max: 300 }]}
                  >
                    <Input.TextArea rows={2} maxLength={300} />
                  </Form.Item>
                </Col>
              </Row>
              <Divider plain>证照与资质</Divider>
              <Row gutter={16}>
                <Col span={12}>
                  <Form.Item
                    name="taxpayerName"
                    label="纳税人主体"
                    rules={[{ max: 50 }]}
                  >
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="approvalAuthority"
                    label="审批机关"
                    rules={[{ max: 50 }]}
                  >
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="registrationAuthority"
                    label="登记注册机关"
                    rules={[{ max: 50 }]}
                  >
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="schoolLicenseNumber"
                    label="办学许可证编号"
                    rules={[{ max: 50 }]}
                  >
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="schoolLicenseValidFrom"
                    label="办学许可证有效期（起）"
                    rules={[DATE_RULE]}
                  >
                    <Input placeholder={DATE_FORMAT} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="schoolLicenseValidTo"
                    label="办学许可证有效期（止）"
                    rules={[DATE_RULE]}
                  >
                    <Input placeholder={DATE_FORMAT} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="businessLicenseValidFrom"
                    label="营业执照有效期（起）"
                    rules={[DATE_RULE]}
                  >
                    <Input placeholder={DATE_FORMAT} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="businessLicenseValidTo"
                    label="营业执照有效期（止）"
                    rules={[DATE_RULE]}
                  >
                    <Input placeholder={DATE_FORMAT} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="unifiedSocialCreditCode"
                    label="统一社会信用代码"
                    rules={[{ max: 50 }]}
                  >
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item
                    name="icpRecordNumber"
                    label="线上机构 ICP 备案号"
                    rules={[{ max: 50 }]}
                  >
                    <Input maxLength={50} />
                  </Form.Item>
                </Col>
              </Row>
              <Divider plain>其他</Divider>
              <Row gutter={16}>
                <Col span={12}>
                  <Form.Item name="contractTemplateType" label="合同模板类型">
                    <Select allowClear options={CONTRACT_TEMPLATES} />
                  </Form.Item>
                </Col>
              </Row>
            </>
          ) : null}
        </Form>
      </Modal>
      <Modal
        title="新建校区分组"
        open={groupOpen}
        onCancel={() => {
          if (!groupBusy) setGroupOpen(false);
        }}
        closable={!groupBusy}
        mask={{ closable: false }}
        footer={
          <Space>
            <Button disabled={groupBusy} onClick={() => setGroupOpen(false)}>
              取消
            </Button>
            <Button type="primary" loading={groupBusy} onClick={createGroup}>
              新建
            </Button>
          </Space>
        }
      >
        {groupError ? <Alert title={groupError} type="error" showIcon /> : null}
        <Input
          value={groupName}
          onChange={(event) => setGroupName(event.target.value)}
          placeholder="分组名称，最多 20 字"
          maxLength={20}
          disabled={groupBusy}
        />
      </Modal>
    </>
  );
}
