import { useState, type ReactNode } from "react";
import { App, Button, Select, Result } from "antd";
import { useIsMutating, useQuery } from "@tanstack/react-query";
import { SchoolPermissions, useSession } from "./session";
import { useLocation, useNavigate } from "react-router-dom";
import { myPermissionsQuery } from "../shared/permissions";
import { api } from "../shared/http";
import { LoadingBlock } from "../shared/ui/Page";
import { isSurveyResponse, isPortalAccount, type NavItem } from "./navigation";
import {
  SchoolContext,
  permissionsAtSchool,
  savedSchool,
  rememberSchool,
} from "./school";
import styles from "./app.module.css";

export function useSchoolScope(current: NavItem | undefined) {
  const { session, permissions, permissionsLoading, onUnauthorized, reload } =
    useSession();
  const portal = isPortalAccount(session.accountKind);
  const identity = session.tenantId + "/" + session.accountId;
  const [selected, setSelected] = useState(() => savedSchool(identity));
  const { modal, message } = App.useApp();
  const mutating = useIsMutating();
  const navigate = useNavigate(),
    location = useLocation();
  const mine = useQuery({
    ...myPermissionsQuery(),
    enabled: !!permissions && !portal,
    staleTime: 30000,
    refetchOnWindowFocus: true,
  });
  const directory = useQuery({
    queryKey: ["organization-overview", session.accountId, session.tenantId],
    enabled: !!permissions?.canReadOrganizations && !portal,
    staleTime: 30000,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/organization/overview", {
        signal,
      });
      if (response.status === 401) onUnauthorized();
      if (!data || !response.ok) throw new Error("无法读取学校");
      return data;
    },
  });
  const grants = mine.data?.actions ?? [];
  const ids = new Set([
    ...(permissions?.readableSchoolIds ?? []),
    ...grants.flatMap((g) => g.schoolIds ?? []),
  ]);
  const options = [...ids].map((value, index) => ({
    value,
    label:
      directory.data?.schools?.find((s) => s.id === value)?.name ??
      (ids.size === 1 ? "本人授权学校" : "授权学校 " + (index + 1)),
  }));
  const id =
    selected && ids.has(selected)
      ? selected
      : ids.size === 1
        ? options[0].value
        : undefined;
  const target = new URLSearchParams(location.search).get("schoolId");
  const independent =
    portal ||
    !current ||
    [
      "/permissions",
      "/organization",
      "/settings/branding",
      "/teaching/my-payroll",
    ].includes(current.path) ||
    (current.path === "/surveys" && isSurveyResponse(location.pathname));
  function allowed(value: string) {
    return (
      independent ||
      !current?.visible ||
      (!!permissions &&
        current.visible(
          permissionsAtSchool(permissions, grants, value),
          session.tenantAdmin,
        ))
    );
  }
  function change(value?: string) {
    if (!value || value === id || !ids.has(value)) return;
    if (!allowed(value)) {
      message.warning("目标学校未授予此功能，已保留当前学校。");
      return;
    }
    if (
      mutating ||
      document.querySelector(".ant-btn-loading,.ant-spin-spinning")
    ) {
      message.warning("正在处理，请稍后切换学校");
      return;
    }
    const apply = () => {
      rememberSchool(identity, value);
      setSelected(value);
      if ((id || target) && target !== value && location.search)
        navigate(location.pathname, { replace: true });
    };
    if (!id) {
      apply();
      return;
    }
    modal.confirm({
      focusable: { focusTriggerAfterClose: false },
      title: "切换至" + options.find((o) => o.value === value)?.label + "？",
      content: "当前页面将重新加载，未保存的填写内容和勾选会丢失。",
      okText: "切换学校",
      cancelText: "留在当前学校",
      onOk: apply,
    });
  }
  const loading =
    permissionsLoading ||
    (!portal && !!permissions && (mine.isPending || directory.isLoading));
  const failed = !portal && (!permissions || mine.isError || directory.isError);
  const picker =
    !portal && independent && current ? (
      <span>
        {current.path === "/teaching/my-payroll" ? "本人范围" : "机构范围"}
      </span>
    ) : !portal && options.length ? (
      <Select
        aria-label="当前学校"
        className={styles.schoolPicker}
        showSearch
        optionFilterProp="label"
        placeholder="选择学校"
        value={id}
        options={options.map((o) =>
          allowed(o.value)
            ? o
            : { ...o, disabled: true, label: o.label + "（未授权）" },
        )}
        onChange={change}
      />
    ) : null;
  const scopedPermissions =
    !independent && permissions && id
      ? permissionsAtSchool(permissions, grants, id)
      : null;
  function render(content: ReactNode, denied: boolean) {
    if (loading) return <LoadingBlock>正在确认权限和学校范围…</LoadingBlock>;
    if (failed && current?.path !== "/permissions")
      return (
        <Result
          status="warning"
          title="无法确认学校或权限"
          extra={
            <Button
              onClick={() => {
                reload();
                void mine.refetch();
                if (permissions?.canReadOrganizations) void directory.refetch();
              }}
            >
              重新加载
            </Button>
          }
        />
      );
    if (denied)
      return (
        <Result
          status="403"
          title="当前账号没有此页面的访问权限"
          extra={<Button onClick={() => navigate("/")}>返回首页</Button>}
        />
      );
    if (!independent && !ids.size)
      return (
        <Result
          status="warning"
          title="当前账号没有学校范围"
          subTitle="请联系机构管理员分配学校。"
          extra={
            <Button onClick={() => navigate("/permissions")}>
              查看我的权限
            </Button>
          }
        />
      );
    if (!independent && target && target !== id)
      return (
        <Result
          status="warning"
          title={
            ids.has(target) && allowed(target)
              ? "链接指向另一所学校"
              : "无法访问链接中的学校"
          }
          extra={
            ids.has(target) && allowed(target) ? (
              <Button onClick={() => change(target)}>
                切换至{options.find((o) => o.value === target)?.label}
              </Button>
            ) : (
              <Button onClick={() => navigate("/")}>返回首页</Button>
            )
          }
        />
      );
    if (
      !independent &&
      ids.size > 1 &&
      !id &&
      options.some((o) => allowed(o.value))
    )
      return (
        <Result
          title="请选择本次办理的学校"
          subTitle="请使用顶部学校选择器。切换页面和刷新时将保留选择。不同标签页可分别办理。"
        />
      );
    if (!independent && (!id || !allowed(id)))
      return (
        <Result
          status="403"
          title="当前学校未授予此功能"
          subTitle="请从页面顶部切换学校，或联系机构管理员。"
          extra={
            <Button onClick={() => navigate("/permissions")}>
              查看我的权限
            </Button>
          }
        />
      );
    return (
      <SchoolContext.Provider
        key={identity + id}
        value={independent || !id ? null : [id, change]}
      >
        {scopedPermissions ? (
          <SchoolPermissions permissions={scopedPermissions}>
            {content}
          </SchoolPermissions>
        ) : (
          content
        )}
      </SchoolContext.Provider>
    );
  }
  return { picker, render, portal, scopedPermissions };
}
