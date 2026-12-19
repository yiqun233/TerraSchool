import { classBatchMode } from "../shared/classBatchAccess";
import { useSchoolScope } from "./useSchoolScope";
import { Suspense, useEffect, useRef, useState } from "react";
import { App as AntApp, Avatar, Button, Dropdown, Modal } from "antd";
import { Link, Outlet, useLocation, useNavigate } from "react-router-dom";
import { useQueryClient } from "@tanstack/react-query";
import { ChangePasswordGate } from "../features/identity/ChangePasswordGate";
import { NotificationCenter } from "../features/notifications/NotificationCenter";
import { useTenantBranding } from "../shared/theme/TenantBrandingProvider";
import { LoadingBlock } from "../shared/ui/Page";
import {
  activeSection,
  isSurveyResponse,
  findNav,
  navigationTree,
  visibleNavigation,
} from "./navigation";
import { endSession, signOut, useSession } from "./session";
import { currentEnvironment } from "../shared/env";
import styles from "./app.module.css";

/**
 * 租户端外壳：只负责身份、导航、顶栏与内容区。
 *
 * 页面不自己画侧栏、顶栏或登录入口；权限显隐只改善体验，接口仍会再校验。
 */
export function AppShell() {
  const { session, permissions, onUnauthorized } = useSession();
  const { branding } = useTenantBranding();
  const { message } = AntApp.useApp();
  const client = useQueryClient();
  const location = useLocation();
  const navigate = useNavigate();
  const [navOpen, setNavOpen] = useState(false);
  const navToggle = useRef<HTMLButtonElement>(null);
  const navigation = useRef<HTMLElement>(null);
  const restoreNavFocus = useRef(false);
  const [passwordOpen, setPasswordOpen] = useState(false);
  const [leaving, setLeaving] = useState(false);
  const env = currentEnvironment();
  const envClass =
    env.tone === "production"
      ? styles.envProduction
      : env.tone === "preview"
        ? styles.envPreview
        : "";
  const current = findNav(location.pathname);
  const scope = useSchoolScope(current);
  const pageTitle =
    current?.path === "/enrollment/class-batches" && scope.scopedPermissions
      ? classBatchMode(
          scope.scopedPermissions.grantedActions ?? [],
          location.search,
        ).title
      : isSurveyResponse(location.pathname)
        ? "填写问卷"
        : current?.title;
  const displayName = branding.displayName || session.tenantName;
  const markText =
    (branding.displayName || session.tenantName || "T").trim().slice(0, 1) ||
    "T";

  useEffect(() => {
    setNavOpen(false);
  }, [location.pathname]);

  useEffect(() => {
    if (!navOpen) {
      if (restoreNavFocus.current) {
        navToggle.current?.focus();
        restoreNavFocus.current = false;
      }
      return;
    }
    const sidebar = navigation.current;
    const link =
      sidebar?.querySelector<HTMLAnchorElement>('a[aria-current="page"]') ??
      sidebar?.querySelector<HTMLAnchorElement>("a");
    link?.focus();
    const narrowScreen = window.matchMedia("(max-width: 960px)");
    function closeOnWideScreen(event: MediaQueryListEvent) {
      if (!event.matches) setNavOpen(false);
    }
    narrowScreen.addEventListener("change", closeOnWideScreen);
    return () => narrowScreen.removeEventListener("change", closeOnWideScreen);
  }, [navOpen]);

  function closeNavigation() {
    restoreNavFocus.current = true;
    setNavOpen(false);
  }

  useEffect(() => {
    document.title = pageTitle
      ? `${pageTitle} · ${displayName}`
      : `${displayName} · TeraSchool`;
  }, [pageTitle, displayName]);

  // favicon 跟随租户方形 Logo；没有 Logo 时保留浏览器默认，不伪造第二套品牌。
  useEffect(() => {
    const href = branding.logoMarkUrl;
    if (!href) return;
    let link = document.querySelector<HTMLLinkElement>("link[rel~='icon']");
    const created = link === null;
    if (!link) {
      link = document.createElement("link");
      link.rel = "icon";
      document.head.appendChild(link);
    }
    const previous = link.getAttribute("href");
    link.setAttribute("href", href);
    return () => {
      if (created) link.remove();
      else if (previous) link.setAttribute("href", previous);
      else link.removeAttribute("href");
    };
  }, [branding.logoMarkUrl]);

  async function leave() {
    setLeaving(true);
    try {
      await signOut(session.tenantId);
    } catch (error) {
      message.error(
        error instanceof Error ? error.message : "退出失败，请重试",
      );
    } finally {
      // 服务端退出成功与否都要回登录页：本地会话留着只会让人卡在已失效的壳层里。
      endSession(client, session.tenantId);
      setLeaving(false);
    }
  }

  function sessionLost() {
    onUnauthorized();
  }

  const items = visibleNavigation(
    permissions,
    session.tenantAdmin,
    session.accountKind,
  );
  const groups = navigationTree(items);
  const active = activeSection(groups, current);
  const denied = !!current && !active && !isSurveyResponse(location.pathname);
  const [expanded, setExpanded] = useState<string[]>([]);
  const [lastPath, setLastPath] = useState("");
  if (location.pathname !== lastPath) {
    setLastPath(location.pathname);
    setExpanded(current ? [current.group] : []);
  }
  return (
    <div
      className={styles.shell}
      onKeyDown={(event) => {
        if (navOpen && event.key === "Escape") closeNavigation();
      }}
    >
      {navOpen ? (
        <div
          className={styles.scrim}
          role="presentation"
          onClick={closeNavigation}
        />
      ) : null}
      <aside
        ref={navigation}
        id="tenant-navigation"
        aria-label="主导航"
        className={`${styles.side} ${navOpen ? styles.sideOpen : ""}`}
        onKeyDown={(event) => {
          if (
            !navOpen ||
            event.key !== "Tab" ||
            !navToggle.current?.getClientRects().length
          )
            return;
          const controls =
            event.currentTarget.querySelectorAll<HTMLElement>(
              "button, a[href]",
            );
          const first = controls[0];
          const last = controls[controls.length - 1];
          if (event.shiftKey && event.target === first) {
            event.preventDefault();
            last?.focus();
          } else if (!event.shiftKey && event.target === last) {
            event.preventDefault();
            first?.focus();
          }
        }}
      >
        <div className={styles.brand}>
          {branding.logoWideUrl ? (
            <img
              className={styles.logoWide}
              src={branding.logoWideUrl}
              alt={displayName}
            />
          ) : (
            <>
              <span className={styles.mark}>
                {branding.logoMarkUrl ? (
                  <img src={branding.logoMarkUrl} alt="" />
                ) : (
                  markText
                )}
              </span>
              <span className={styles.brandText}>
                <b title={displayName}>{displayName}</b>
                <em>{scope.portal ? "学员门户" : "教务管理端"}</em>
              </span>
            </>
          )}
          <Button
            type="text"
            size="small"
            className={styles.navClose}
            aria-label="关闭导航"
            onClick={closeNavigation}
          >
            ×
          </Button>
        </div>
        <div className={styles.navScroll}>
          {groups.map(({ group, sections }) => {
            const open = expanded.includes(group);
            return (
              <div key={group}>
                <button
                  className={styles.groupButton}
                  type="button"
                  aria-expanded={open}
                  onClick={() =>
                    setExpanded((old) =>
                      open ? old.filter((g) => g !== group) : [...old, group],
                    )
                  }
                >
                  <span>{group}</span>
                  <span aria-hidden>{open ? "−" : "＋"}</span>
                </button>
                {open && (
                  <nav className={styles.nav} aria-label={group + "导航"}>
                    {sections.map((section) => {
                      const selected = section === active;
                      return (
                        <Link
                          key={section.name}
                          aria-current={selected ? "page" : undefined}
                          className={
                            styles.navItem +
                            " " +
                            (selected ? styles.navItemActive : "")
                          }
                          to={
                            selected && current
                              ? current.path
                              : section.pages[0].path
                          }
                          onClick={() => {
                            if (navOpen) closeNavigation();
                          }}
                        >
                          <span>{section.name}</span>
                          {section.pages.length > 1 && (
                            <small>{section.pages.length}</small>
                          )}
                        </Link>
                      );
                    })}
                  </nav>
                )}
              </div>
            );
          })}
        </div>
        <div className={styles.sideFoot}>
          TeraSchool · {scope.portal ? "学员门户" : "教务管理端"}
        </div>
      </aside>

      <main className={styles.main} inert={navOpen}>
        <header className={styles.topbar}>
          <div className={styles.crumb}>
            <Button
              ref={navToggle}
              type="text"
              size="small"
              className={styles.navToggle}
              aria-label="打开导航"
              aria-controls="tenant-navigation"
              aria-expanded={navOpen}
              onClick={() => setNavOpen((open) => !open)}
            >
              菜单
            </Button>
            {current ? (
              <>
                <span className={styles.crumbPart}>{current.group}</span>
                <i className={styles.crumbPart}>/</i>
                {current.section !== pageTitle &&
                  current.group !== pageTitle &&
                  !pageTitle?.includes(current.section) && (
                    <span className={styles.crumbPart}>
                      {current.section} /
                    </span>
                  )}
                <b className={styles.crumbPart}>{pageTitle}</b>
              </>
            ) : (
              <b className={styles.crumbPart}>TeraSchool</b>
            )}
          </div>
          <div className={styles.topActions}>
            <span className={`${styles.env} ${envClass}`} title="当前运行环境">
              {env.label}
            </span>
            {scope.picker}
            <NotificationCenter permissions={permissions} />
            {!scope.portal && (
              <Button
                className={styles.permissionButton}
                type="text"
                size="small"
                onClick={() => navigate("/permissions")}
              >
                我的权限
              </Button>
            )}
            <Dropdown
              trigger={["click"]}
              menu={{
                items: [
                  ...(!scope.portal
                    ? [{ key: "permissions", label: "我的权限" }]
                    : []),
                  { key: "password", label: "修改密码" },
                  { type: "divider" },
                  {
                    key: "logout",
                    label: leaving ? "正在退出…" : "退出登录",
                    disabled: leaving,
                  },
                ],
                onClick: ({ key }) => {
                  if (key === "permissions") navigate("/permissions");
                  if (key === "password") setPasswordOpen(true);
                  if (key === "logout") void leave();
                },
              }}
            >
              <button
                type="button"
                className={styles.accountButton}
                aria-label="账号菜单"
              >
                <Avatar
                  size={26}
                  style={{
                    background: "var(--ts-brand-soft)",
                    color: "var(--ts-brand)",
                  }}
                >
                  {(session.displayName || session.login).slice(0, 1)}
                </Avatar>
                <span className={styles.accountName}>
                  {session.displayName || session.login}
                </span>
              </button>
            </Dropdown>
          </div>
        </header>
        {active && active.pages.length > 1 && (
          <div className={styles.tabs} aria-label="同组功能">
            {active.pages.map((page) => (
              <Link
                key={page.path}
                aria-current={current === page ? "location" : undefined}
                to={page.path}
              >
                {page === current && page.path === "/enrollment/class-batches"
                  ? pageTitle
                  : page.label}
              </Link>
            ))}
          </div>
        )}
        <div className={styles.content}>
          <Suspense fallback={<LoadingBlock>正在加载页面…</LoadingBlock>}>
            {scope.render(<Outlet />, denied)}
          </Suspense>
        </div>
      </main>

      <Modal
        open={passwordOpen}
        title="修改密码"
        footer={null}
        onCancel={() => setPasswordOpen(false)}
        destroyOnHidden
      >
        <ChangePasswordGate
          variant="modal"
          onChanged={() => {
            setPasswordOpen(false);
            message.success("密码已更新，请用新密码重新登录。");
            sessionLost();
          }}
          onSessionLost={() => {
            setPasswordOpen(false);
            sessionLost();
          }}
        />
      </Modal>
    </div>
  );
}

/** 启动期只显示最小骨架，避免先闪一下空表格。 */
export function ShellBoot({ label = "正在确认会话…" }: { label?: string }) {
  return (
    <div className={styles.boot}>
      <div className={styles.bootCard}>
        <p>{label}</p>
      </div>
    </div>
  );
}
