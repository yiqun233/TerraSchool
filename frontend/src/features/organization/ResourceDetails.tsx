import { useId, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Form, Input, Modal, Select } from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import styles from "./ResourceDetails.module.css";

type Resource = components["schemas"]["ResourceView"];
type Personnel = components["schemas"]["PersonnelData"];
type External = components["schemas"]["ExternalIdentifiers"];
type QualificationPreview = components["schemas"]["QualificationPreview"];
type QualificationValues = Personnel &
  External & {
    qualification?: string;
    curriculumIds?: string[];
    accountId?: string;
  };
type Mode = "qualification" | "account-link" | "personnel" | "external";
const externalFields: { key: keyof External; label: string }[] = [
  { key: "alternateName", label: "其他名称" },
  { key: "legacyNumber", label: "原系统编号" },
  { key: "qq", label: "QQ" },
  { key: "wechatAccount", label: "微信号" },
  { key: "wechatOpenId", label: "微信 OpenID" },
  { key: "workWechatUserId", label: "企业微信用户 ID" },
  { key: "dingTalkUserId", label: "钉钉用户 ID" },
  { key: "meetingUserId", label: "腾讯会议用户 ID" },
  { key: "telemarketingUserId", label: "外呼系统用户 ID" },
  { key: "seatSystemType", label: "外呼系统类型" },
  { key: "seatNumber", label: "坐席号" },
  { key: "seatExtension", label: "坐席分机" },
  { key: "teachingItemCode", label: "教学项目标识" },
];
const personnelSections: {
  title: string;
  fields: { key: keyof Personnel; label: string; date?: boolean }[];
}[] = [
  {
    title: "任职与合同",
    fields: [
      { key: "employeeNumber", label: "工号" },
      { key: "employeeType", label: "员工类型" },
      { key: "post", label: "岗位" },
      { key: "jobStatus", label: "任职状态" },
      { key: "entryDate", label: "入职日期", date: true },
      { key: "leaveDate", label: "离职日期", date: true },
      { key: "contractStart", label: "合同开始日期", date: true },
      { key: "contractEnd", label: "合同结束日期", date: true },
      { key: "probationStart", label: "试用期开始", date: true },
      { key: "probationEnd", label: "试用期结束", date: true },
      { key: "teacherCertificateStatus", label: "教师资格证状态" },
    ],
  },
  {
    title: "个人与联系方式",
    fields: [
      { key: "gender", label: "性别" },
      { key: "birthday", label: "出生日期", date: true },
      { key: "idNumber", label: "身份证件号码" },
      { key: "personalPhone", label: "手机号" },
      { key: "officePhone", label: "办公电话" },
      { key: "personalEmail", label: "个人邮箱" },
      { key: "enterpriseEmail", label: "企业邮箱" },
      { key: "emergencyContactName", label: "紧急联系人" },
      { key: "emergencyContactRelation", label: "联系人关系" },
      { key: "emergencyContactPhone", label: "联系人电话" },
    ],
  },
  {
    title: "教育与户籍",
    fields: [
      { key: "education", label: "学历" },
      { key: "graduateSchool", label: "毕业学校" },
      { key: "major", label: "专业" },
      { key: "householdCity", label: "户籍城市" },
      { key: "householdType", label: "户籍类型" },
      { key: "householdAddress", label: "户籍地址" },
      { key: "residenceCity", label: "居住城市" },
      { key: "residenceStreet", label: "居住街道" },
      { key: "residenceAddress", label: "居住地址" },
      { key: "maritalStatus", label: "婚姻状况" },
      { key: "politicalStatus", label: "政治面貌" },
    ],
  },
  {
    title: "薪资与社保",
    fields: [
      { key: "bankName", label: "开户银行" },
      { key: "bankAccount", label: "银行账号" },
      { key: "housingFundAccount", label: "公积金账号" },
      { key: "baseSalary", label: "基本工资" },
      { key: "employerSocialInsurance", label: "单位承担社保金额" },
      { key: "employerHousingFund", label: "单位承担公积金金额" },
    ],
  },
];
const titles: Record<Mode, string> = {
  qualification: "教师资质与可授课程",
  "account-link": "账号绑定",
  personnel: "人事档案",
  external: "通讯资料",
};

export function ResourceDetails({
  row,
  mode,
  onSaved,
}: {
  row: Resource;
  mode: Mode;
  onSaved: () => void;
}) {
  const queryClient = useQueryClient();
  const formId = useId();
  const [open, setOpen] = useState(false),
    [busy, setBusy] = useState(false),
    [blocked, setBlocked] = useState(false),
    [error, setError] = useState("");
  const [qualificationPreview, setQualificationPreview] =
    useState<QualificationPreview>();
  const [pendingQualificationValues, setPendingQualificationValues] =
    useState<QualificationValues>();
  const [search, setSearch] = useState("");
  const sending = useRef(false);
  const id = row.id!;
  const details = useQuery({
    queryKey: ["resource-detail", mode, id],
    enabled: open,
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      if (mode === "qualification") {
        const result = await api.GET(
          "/api/organization/teachers/{id}/qualification",
          { signal, params: { path: { id } } },
        );
        if (!result.response.ok || !result.data)
          throw new Error("无法读取教师资质，请核对权限。");
        return result.data;
      }
      if (mode === "account-link") {
        const result = await api.GET(
          "/api/organization/employees/{id}/account-link",
          { signal, params: { path: { id } } },
        );
        if (!result.response.ok || !result.data)
          throw new Error("需要员工维护及账号授权管理权限。");
        return result.data;
      }
      if (mode === "external") {
        const result = await api.GET(
          "/api/organization/employees/{id}/external-identifiers",
          { signal, params: { path: { id } } },
        );
        if (!result.response.ok || !result.data)
          throw new Error("需要单独的人事档案查看权限。");
        return result.data;
      }
      const result = await api.GET(
        "/api/organization/employees/{id}/personnel",
        { signal, params: { path: { id } } },
      );
      if (!result.response.ok || !result.data)
        throw new Error("需要单独的人事档案查看权限。");
      return result.data;
    },
  });
  const accounts = useQuery({
    queryKey: ["link-account-options", id, search],
    enabled: open && mode === "account-link" && !!details.data,
    queryFn: async ({ signal }) => {
      const result = await api.GET("/api/authorization/accounts", {
        signal,
        params: { query: { search } },
      });
      if (!result.response.ok || !result.data)
        throw new Error("无法读取可管理账号。");
      return result.data;
    },
  });
  function close() {
    if (!busy) {
      setOpen(false);
      setBlocked(false);
      setError("");
      setQualificationPreview(undefined);
      setPendingQualificationValues(undefined);
      setSearch("");
      queryClient.removeQueries({
        queryKey: ["resource-detail", mode, id],
        exact: true,
      });
    }
  }
  async function save(values: QualificationValues) {
    if (sending.current || blocked || !details.data) return;
    sending.current = true;
    setBusy(true);
    setError("");
    let sent = false;
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      const version = details.data.version!;
      if (
        mode === "qualification" &&
        !pendingQualificationValues &&
        JSON.stringify([...(values.curriculumIds ?? [])].sort()) !==
          JSON.stringify(
            [
              ...("curriculumIds" in details.data
                ? (details.data.curriculumIds ?? [])
                : []),
            ].sort(),
          )
      ) {
        const previewResult = await api.POST(
          "/api/organization/teachers/{id}/qualification/preview",
          {
            params: { path: { id } },
            headers,
            body: {
              expectedVersion: version,
              curriculumIds: values.curriculumIds ?? [],
            },
          },
        );
        if (!previewResult.response.ok || !previewResult.data) {
          const code = (previewResult.error as { code?: string } | undefined)
            ?.code;
          if (previewResult.response.status === 409) setBlocked(true);
          setError(
            code === "VERSION_CONFLICT"
              ? "教师资质已被修改，请关闭后重新读取。"
              : previewResult.response.status === 403
                ? "当前权限不足或教师所属学校已停用。"
                : "无法完成未来课次影响预览，请重试。",
          );
          return;
        }
        if (previewResult.data.hasAffectedLessons) {
          setQualificationPreview(previewResult.data);
          setPendingQualificationValues(values);
          return;
        }
      }
      sent = true;
      let response: Response;
      let failureCode: string | undefined;
      if (mode === "qualification") {
        const result = await api.POST(
          "/api/organization/teachers/{id}/qualification",
          {
            params: { path: { id } },
            headers,
            body: {
              expectedVersion: version,
              qualification: values.qualification ?? "",
              curriculumIds: values.curriculumIds,
            },
          },
        );
        response = result.response;
        failureCode = (result.error as { code?: string } | undefined)?.code;
      } else if (mode === "account-link") {
        ({ response } = await api.POST(
          "/api/organization/employees/{id}/account-link",
          {
            params: { path: { id } },
            headers,
            body: {
              expectedVersion: version,
              accountId: values.accountId || undefined,
            },
          },
        ));
      } else if (mode === "external") {
        ({ response } = await api.POST(
          "/api/organization/employees/{id}/external-identifiers",
          {
            params: { path: { id } },
            headers,
            body: { expectedVersion: version, data: values },
          },
        ));
      } else {
        ({ response } = await api.POST(
          "/api/organization/employees/{id}/personnel",
          {
            params: { path: { id } },
            headers,
            body: { expectedVersion: version, data: values },
          },
        ));
      }
      if (!response.ok) {
        if (
          response.status === 403 ||
          response.status === 409 ||
          response.status >= 500 ||
          response.status === 408
        )
          setBlocked(true);
        setError(
          failureCode === "TEACHER_COURSE_HAS_FUTURE_LESSONS"
            ? "资质校验开启时，移除可授课程会影响未来课次；请先调整课次后重新读取。"
            : response.status === 409
              ? "资料版本或账号绑定已变化，请关闭后重新读取。"
              : response.status === 403
                ? "当前权限不足或学校已停用。"
                : response.status >= 500
                  ? "保存结果尚未确认，请关闭后重新核对。"
                  : "保存失败，请核对字段及日期。",
        );
        return;
      }
      setOpen(false);
      queryClient.removeQueries({
        queryKey: ["resource-detail", mode, id],
        exact: true,
      });
      onSaved();
    } catch {
      if (sent) setBlocked(true);
      setError(
        sent
          ? "保存结果尚未确认，请关闭后重新核对。"
          : "无法获取安全令牌，请重试。",
      );
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }
  const info = details.data;
  const initial = info
    ? mode === "qualification"
      ? {
          qualification: "qualification" in info ? info.qualification : "",
          curriculumIds:
            "curriculumIds" in info ? info.curriculumIds : undefined,
        }
      : mode === "account-link"
        ? { accountId: "accountId" in info ? info.accountId : undefined }
        : "data" in info
          ? (info.data ?? {})
          : {}
    : {};
  return (
    <>
      <Button
        onClick={() => {
          setOpen(true);
          setBlocked(false);
          setError("");
          setQualificationPreview(undefined);
          setPendingQualificationValues(undefined);
          void details.refetch();
        }}
      >
        {titles[mode]}
      </Button>
      <Modal
        title={`${titles[mode]}：${row.name}`}
        open={open}
        onCancel={close}
        closable={!busy}
        keyboard={!busy}
        mask={{ closable: !busy }}
        centered
        classNames={{ container: styles.dialog, body: styles.dialogBody }}
        footer={
          <>
            {error ? (
              <Alert className={styles.saveError} type="error" title={error} />
            ) : null}
            <Button onClick={close} disabled={busy}>
              关闭
            </Button>
            {info && !details.error ? (
              <Button
                type="primary"
                htmlType="submit"
                form={formId}
                loading={busy}
                disabled={
                  blocked ||
                  details.isFetching ||
                  (!!pendingQualificationValues &&
                    !!qualificationPreview?.courseCheck &&
                    qualificationPreview.hasAffectedLessons)
                }
              >
                {pendingQualificationValues ? "确认保存" : "保存"}
              </Button>
            ) : null}
          </>
        }
        destroyOnHidden
        width={mode === "personnel" ? 800 : mode === "external" ? 640 : 520}
      >
        {details.isFetching ? (
          <p>正在读取…</p>
        ) : details.error ? (
          <Alert type="error" title={details.error.message} />
        ) : info ? (
          <>
            {mode === "personnel" && "legacyReviewStatus" in info ? (
              <Alert
                type="info"
                showIcon
                title={`旧系统员工审核状态：${
                  info.legacyReviewStatus == null
                    ? "未迁入或未知"
                    : info.legacyReviewStatus
                      ? "已审核"
                      : "未审核"
                }。该历史状态只作保留，不代表当前员工启停状态。`}
              />
            ) : null}
            {qualificationPreview?.hasAffectedLessons ? (
              <Alert
                type={qualificationPreview.courseCheck ? "warning" : "info"}
                showIcon
                title={
                  qualificationPreview.affectedLessonCount == null
                    ? qualificationPreview.courseCheck
                      ? "移除课程会影响未来课次。资质校验已开启，先调整课次后再保存。"
                      : "移除课程会影响未来课次；当前学校资质校验未开启，确认后可继续保存。"
                    : `移除课程会影响 ${qualificationPreview.affectedLessonCount} 个未来课次。${qualificationPreview.courseCheck ? "资质校验已开启，须先调整课次。" : "当前校验未开启，请核对影响后确认保存。"}`
                }
                description={
                  qualificationPreview.detailsVisible ? (
                    <ul>
                      {(qualificationPreview.lessons ?? []).map((lesson) => (
                        <li key={lesson.lessonId}>
                          {lesson.lessonDate} {lesson.startsAt}–{lesson.endsAt}
                          ，{lesson.className} / {lesson.curriculumName}
                        </li>
                      ))}
                      {qualificationPreview.truncated ? (
                        <li>其余课次已省略。</li>
                      ) : null}
                    </ul>
                  ) : (
                    "当前账号没有教务读取范围，课次明细已隐藏。"
                  )
                }
              />
            ) : null}
            {accounts.error ? (
              <Alert type="warning" title={(accounts.error as Error).message} />
            ) : null}
            <Form
              id={formId}
              name={formId}
              key={`${id}-${mode}-${info.version}`}
              layout="vertical"
              initialValues={initial}
              onFinish={save}
              scrollToFirstError={{ focus: true }}
              disabled={busy || blocked || !!pendingQualificationValues}
            >
              {mode === "qualification" ? (
                <>
                  {"courses" in info ? (
                    <Form.Item
                      name="curriculumIds"
                      label="可授课程"
                      extra={
                        info.courseCheck
                          ? "本学校已启用排课资质校验。"
                          : "本学校排课资质校验当前未开启；维护可授课程不会自动启用。"
                      }
                    >
                      <Select
                        mode="multiple"
                        optionFilterProp="label"
                        options={(info.courses ?? []).map((course) => ({
                          value: course.id,
                          label: course.active
                            ? course.name
                            : `${course.name}（停用）`,
                        }))}
                      />
                    </Form.Item>
                  ) : null}
                  <Form.Item name="qualification" label="资质简介">
                    <Input.TextArea rows={6} maxLength={10000} showCount />
                  </Form.Item>
                </>
              ) : null}
              {mode === "account-link" ? (
                <Form.Item name="accountId" label="关联账号">
                  <Select
                    allowClear
                    options={[
                      ...("accountId" in info &&
                      info.accountId &&
                      info.accountLogin &&
                      !(accounts.data ?? []).some(
                        (item) => item.id === info.accountId,
                      )
                        ? [{ value: info.accountId, label: info.accountLogin }]
                        : []),
                      ...(accounts.data ?? []).map((item) => ({
                        value: item.id!,
                        label: item.name!,
                      })),
                    ]}
                    showSearch={{ filterOption: false, onSearch: setSearch }}
                    placeholder="搜索账号，清空表示解绑"
                  />
                </Form.Item>
              ) : null}
              {mode === "external" ? (
                <>
                  <p>这些标识仅用于人员资料，不会自动开通外部登录或权限。</p>
                  <div className={styles.fields}>
                    {externalFields.map((field) => (
                      <Form.Item
                        key={field.key}
                        name={field.key}
                        label={field.label}
                      >
                        <Input maxLength={200} />
                      </Form.Item>
                    ))}
                  </div>
                </>
              ) : null}
              {mode === "personnel"
                ? personnelSections.map(({ title, fields }) => (
                    <section className={styles.section} key={title}>
                      <h3>{title}</h3>
                      <div className={styles.fields}>
                        {fields.map((field) => (
                          <Form.Item
                            key={field.key}
                            name={field.key}
                            label={field.label}
                          >
                            <Input
                              type={field.date ? "date" : "text"}
                              maxLength={200}
                            />
                          </Form.Item>
                        ))}
                      </div>
                    </section>
                  ))
                : null}
              {mode === "personnel" ? (
                <>
                  <Form.List name="children">
                    {(fields, { add, remove }) => (
                      <section className={styles.section}>
                        <h3>子女资料</h3>
                        {fields.map((field) => (
                          <div key={field.key} className={styles.detailRow}>
                            <Form.Item
                              name={[field.name, "name"]}
                              label="姓名"
                              rules={[{ required: true }]}
                            >
                              <Input maxLength={100} />
                            </Form.Item>
                            <Form.Item
                              name={[field.name, "gender"]}
                              label="性别"
                            >
                              <Input maxLength={100} />
                            </Form.Item>
                            <Form.Item
                              name={[field.name, "birthday"]}
                              label="出生日期"
                            >
                              <Input type="date" />
                            </Form.Item>
                            <Button onClick={() => remove(field.name)}>
                              移除
                            </Button>
                          </div>
                        ))}
                        <Button onClick={() => add()}>添加子女</Button>
                      </section>
                    )}
                  </Form.List>
                  <Form.List name="contributionPeriods">
                    {(fields, { add, remove }) => (
                      <section className={styles.section}>
                        <h3>社保和公积金金额阶段</h3>
                        {fields.map((field) => (
                          <div key={field.key} className={styles.detailRow}>
                            <Form.Item
                              name={[field.name, "type"]}
                              label="类型"
                              rules={[{ required: true }]}
                            >
                              <Select
                                options={[
                                  {
                                    value: "SOCIAL_INSURANCE",
                                    label: "单位承担社保",
                                  },
                                  {
                                    value: "HOUSING_FUND",
                                    label: "单位承担公积金",
                                  },
                                ]}
                              />
                            </Form.Item>
                            <Form.Item
                              name={[field.name, "startMonth"]}
                              label="开始月份"
                              rules={[{ required: true }]}
                            >
                              <Input type="month" />
                            </Form.Item>
                            <Form.Item
                              name={[field.name, "amount"]}
                              label="金额"
                              rules={[{ required: true }]}
                            >
                              <Input placeholder="0.00" />
                            </Form.Item>
                            <Button onClick={() => remove(field.name)}>
                              移除
                            </Button>
                          </div>
                        ))}
                        <Button onClick={() => add()}>添加金额阶段</Button>
                      </section>
                    )}
                  </Form.List>
                  <Form.Item
                    className={styles.section}
                    name="memo"
                    label="备注"
                  >
                    <Input.TextArea
                      autoSize={{ minRows: 2, maxRows: 5 }}
                      maxLength={2000}
                      showCount
                    />
                  </Form.Item>
                </>
              ) : null}
            </Form>
          </>
        ) : null}
      </Modal>
    </>
  );
}
