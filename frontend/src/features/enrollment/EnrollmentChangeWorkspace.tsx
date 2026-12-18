import { usePageActions } from "../../app/session";
import { useSchoolId } from "../../app/school";
import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Select, Table } from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StateBlock,
  StatusTag,
  TableFooter,
  Toolbar,
} from "../../shared/ui/Page";
import { checked, errorMessage } from "../shared/commercial";
import {
  CustomQuoteDialog,
  EnrollmentCorrectionDialog,
  EnrollmentDeferralDialog,
  EnrollmentWithdrawalDialog,
  QUOTE_LABEL,
  businessToday,
} from "./EnrollmentChangeDialogs";
import { EnrollmentSuspensionDialog } from "./EnrollmentSuspensionDialog";
import type { EnrollmentView } from "./enrollmentShared";
import { STATUS_LABEL } from "./enrollmentShared";
import type { components } from "../../shared/generated/api";

type CustomQuoteView = components["schemas"]["CustomQuoteView"];

function ChangeStatePage({
  title,
  hint,
  action,
}: {
  title: string;
  hint: string;
  action?: React.ReactNode;
}) {
  return (
    <Page>
      <PageHeader
        title="报名变更"
        description="更正报名档案、按班退班、延期有效期与自选课一次性报价都在这里完成。"
      />
      <Panel>
        <StateBlock title={title} hint={hint} action={action} />
      </Panel>
    </Page>
  );
}

function isActive(status: string | undefined) {
  return status === "ACTIVE";
}

/**
 * 报名变更工作台：D12-01 更正、D12-02 退班、D12-03 延期与 EX08-01 自选课。
 *
 * 金额与时点一律以服务端返回为准：退费只给建议值，延期与应用要消耗审批单，自选课报价一次性核销。
 */
export function EnrollmentChangeWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [page, setPage] = useState(0);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [correcting, setCorrecting] = useState<EnrollmentView>();
  const [withdrawing, setWithdrawing] = useState<EnrollmentView>();
  const [deferring, setDeferring] = useState<EnrollmentView>();
  const [suspending, setSuspending] = useState<EnrollmentView>();
  const [quoting, setQuoting] = useState(false);
  const [confirming, setConfirming] = useState<string>();
  const [enrolling, setEnrolling] = useState<string>();
  const confirmPending = useRef<{ key: string; id: string } | null>(null);
  const enrollPending = useRef<{ key: string; id: string } | null>(null);

  const capabilities = useQuery({
    queryKey: ["enrollment-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/enrollment/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取报名权限");
      return data;
    },
  });
  const actions = usePageActions();
  const allowed = (key: string) =>
    actions === undefined || actions.includes(key);
  const current = schoolId ?? capabilities.data?.schools?.[0]?.id;
  const enrollments = useQuery({
    queryKey: ["enrollment-changes-enrollments", current, page],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/enrollment/enrollments", {
        params: { query: { schoolId: current!, page, size: 20 } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取报名列表，请核对当前权限");
      return data;
    },
  });
  const quotes = useQuery({
    queryKey: ["enrollment-custom-quotes", current],
    enabled: !!current,
    queryFn: async ({ signal }): Promise<CustomQuoteView[]> => {
      const { data, response } = await api.GET(
        "/api/enrollment/custom-quotes",
        {
          params: { query: { schoolId: current! } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取自选课报价单");
      return data;
    },
  });

  async function confirmQuote(quote: CustomQuoteView) {
    if (!quote.id || confirming) return;
    setConfirming(quote.id);
    setError("");
    setNotice("");
    const key = quote.id;
    let requestId =
      confirmPending.current?.key === key ? confirmPending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      confirmPending.current = { key, id: requestId };
    }
    try {
      const token = await csrf();
      const view = checked(
        await api.POST("/api/enrollment/custom-quotes/{id}/confirm", {
          params: { path: { id: quote.id } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId },
        }),
        "确认报价失败，只有草稿报价可以确认。",
      );
      setNotice(
        `报价已确认：${view.studentName ?? "学员"} ${view.amount ?? "—"} 元。`,
      );
      await quotes.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setConfirming(undefined);
    }
  }

  async function enrollQuote(quote: CustomQuoteView) {
    if (!quote.id || !quote.studentId || enrolling) return;
    setEnrolling(quote.id);
    setError("");
    setNotice("");
    const key = quote.id;
    let requestId =
      enrollPending.current?.key === key ? enrollPending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      enrollPending.current = { key, id: requestId };
    }
    try {
      const token = await csrf();
      const view = checked(
        await api.POST("/api/enrollment/enrollments", {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            studentId: quote.studentId,
            customQuoteId: quote.id,
            enrolledOn: businessToday(),
          },
        }),
        "按自选课报价报名失败，请核对报价状态、课程与学员校区。",
      );
      setNotice(
        `已报名：${view.enrollmentNo ?? "报名单"}，金额 ${view.netAmount ?? "—"} 元 / ${view.hours ?? "—"} 课时。`,
      );
      await quotes.refetch();
      await enrollments.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setEnrolling(undefined);
    }
  }

  if (capabilities.error)
    return (
      <ChangeStatePage
        title="无法读取报名权限"
        hint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <Page>
        <PageHeader
          title="报名变更"
          description="正在确认当前账号的报名权限…"
        />
        <LoadingBlock />
      </Page>
    );
  if (!capabilities.data?.canRead)
    return (
      <ChangeStatePage
        title="没有报名读取权限"
        hint="需要 ENROLLMENT_READ 权限；更正、退班、延期与自选课报价另需各自动作。"
      />
    );
  const schools = capabilities.data.schools ?? [];
  if (schools.length === 0)
    return (
      <ChangeStatePage
        title="当前范围内没有可查看的学校"
        hint="请先建校并给账号分配学校范围，报名变更才会可用。"
      />
    );

  return (
    <Page>
      <PageHeader
        title="报名变更"
        description="更正只改档案字段；退班按班结束成员关系；延期消耗审批单；自选课报价一次性核销。"
        actions={
          allowed("ENROLLMENT_CUSTOM_QUOTE") && (
            <Button
              type="primary"
              onClick={() => {
                setError("");
                setNotice("");
                setQuoting(true);
              }}
              disabled={!current}
            >
              新建自选课报价
            </Button>
          )
        }
      />
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {notice ? <Alert title={notice} type="success" showIcon /> : null}
      <Panel
        ariaLabel="报名变更列表"
        head={
          !globalSchool && (
            <Toolbar>
              <Select
                aria-label="归属学校"
                style={{ width: 220 }}
                value={current}
                options={schools.map((item) => ({
                  value: item.id,
                  label: item.name,
                }))}
                onChange={(value) => {
                  setSchoolId(value);
                  setPage(0);
                }}
              />
            </Toolbar>
          )
        }
        headEnd={
          <Button
            onClick={() => {
              void enrollments.refetch();
              void quotes.refetch();
            }}
            loading={enrollments.isFetching || quotes.isFetching}
          >
            刷新
          </Button>
        }
        footer={
          enrollments.error || enrollments.isPending ? null : (
            <TableFooter
              total={enrollments.data?.total ?? 0}
              page={page}
              pageSize={20}
              onChange={setPage}
              unit="条报名"
              noun="报名"
            />
          )
        }
      >
        {enrollments.isPending ? (
          <LoadingBlock>正在读取报名记录…</LoadingBlock>
        ) : enrollments.error ? (
          <StateBlock
            title="报名列表加载失败"
            hint={enrollments.error.message}
            action={
              <Button onClick={() => void enrollments.refetch()}>重试</Button>
            }
          />
        ) : (
          <Table
            rowKey="id"
            loading={enrollments.isFetching}
            scroll={{ x: 820 }}
            dataSource={enrollments.data?.items ?? []}
            columns={[
              { title: "报名号", dataIndex: "enrollmentNo" },
              { title: "学员", dataIndex: "studentName" },
              { title: "产品", dataIndex: "productName" },
              {
                title: "课时",
                dataIndex: "hours",
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "净应收",
                dataIndex: "netAmount",
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "有效期",
                dataIndex: "validUntil",
                render: (value: string | undefined) => value ?? "未设置",
              },
              {
                title: "状态",
                dataIndex: "status",
                render: (status: string) => (
                  <StatusTag
                    tone={
                      status === "ACTIVE"
                        ? "ok"
                        : status === "PENDING_AUDIT"
                          ? "info"
                          : "neutral"
                    }
                  >
                    {STATUS_LABEL[status] ?? status}
                  </StatusTag>
                ),
              },
              {
                title: "操作",
                key: "actions",
                render: (_: unknown, row: EnrollmentView) => (
                  <span className="ts-actions">
                    {allowed("ENROLLMENT_CORRECT") && (
                      <Button
                        size="small"
                        onClick={() => {
                          setError("");
                          setNotice("");
                          setCorrecting(row);
                        }}
                      >
                        更正
                      </Button>
                    )}
                    {allowed("ENROLLMENT_WITHDRAW") && (
                      <Button
                        size="small"
                        disabled={!isActive(row.status)}
                        onClick={() => {
                          setError("");
                          setNotice("");
                          setWithdrawing(row);
                        }}
                      >
                        退班
                      </Button>
                    )}
                    {allowed("ENROLLMENT_DEFER") && (
                      <Button
                        size="small"
                        disabled={!isActive(row.status)}
                        onClick={() => {
                          setError("");
                          setNotice("");
                          setDeferring(row);
                        }}
                      >
                        延期
                      </Button>
                    )}
                    {allowed("ENROLLMENT_SUSPEND") && (
                      <Button
                        size="small"
                        disabled={!isActive(row.status)}
                        onClick={() => {
                          setError("");
                          setNotice("");
                          setSuspending(row);
                        }}
                      >
                        停课
                      </Button>
                    )}
                  </span>
                ),
              },
            ]}
            locale={{ emptyText: "该学校还没有报名记录" }}
            pagination={false}
          />
        )}
      </Panel>
      <Panel
        ariaLabel="自选课报价单"
        head={<Toolbar>自选课报价单（一次性报价，不占用价格版本）</Toolbar>}
        headEnd={
          <Button
            onClick={() => void quotes.refetch()}
            loading={quotes.isFetching}
          >
            刷新报价
          </Button>
        }
      >
        {quotes.isPending ? (
          <LoadingBlock>正在读取自选课报价…</LoadingBlock>
        ) : quotes.error ? (
          <StateBlock
            title="自选课报价加载失败"
            hint={quotes.error.message}
            action={<Button onClick={() => void quotes.refetch()}>重试</Button>}
          />
        ) : (
          <Table
            rowKey={(row) => row.id ?? ""}
            loading={quotes.isFetching}
            scroll={{ x: 820 }}
            dataSource={quotes.data ?? []}
            pagination={false}
            locale={{
              emptyText: allowed("ENROLLMENT_CUSTOM_QUOTE")
                ? "该学校还没有自选课报价，可新建一次性报价"
                : "该学校还没有自选课报价",
            }}
            columns={[
              { title: "学员", dataIndex: "studentName" },
              { title: "课程", dataIndex: "curriculumName" },
              {
                title: "课时",
                dataIndex: "hours",
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "单价",
                dataIndex: "unitPrice",
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "报价金额",
                dataIndex: "amount",
                align: "right",
                className: "ts-numeric",
              },
              { title: "原因", dataIndex: "reason", ellipsis: true },
              {
                title: "状态",
                dataIndex: "status",
                render: (status: string) => (
                  <StatusTag
                    tone={
                      status === "ENROLLED"
                        ? "ok"
                        : status === "CONFIRMED"
                          ? "info"
                          : "neutral"
                    }
                  >
                    {QUOTE_LABEL[status] ?? status}
                  </StatusTag>
                ),
              },
              {
                title: "操作",
                key: "actions",
                render: (_: unknown, row: CustomQuoteView) =>
                  row.status === "DRAFT" &&
                  allowed("ENROLLMENT_CUSTOM_QUOTE") ? (
                    <Button
                      size="small"
                      loading={confirming === row.id}
                      onClick={() => void confirmQuote(row)}
                    >
                      确认报价
                    </Button>
                  ) : row.status === "CONFIRMED" &&
                    allowed("ENROLLMENT_MAINTAIN") ? (
                    <Button
                      size="small"
                      type="primary"
                      loading={enrolling === row.id}
                      onClick={() => void enrollQuote(row)}
                    >
                      按报价报名
                    </Button>
                  ) : null,
              },
            ]}
          />
        )}
      </Panel>
      {correcting ? (
        <EnrollmentCorrectionDialog
          enrollment={correcting}
          onCancel={() => setCorrecting(undefined)}
          onSaved={() => {
            void enrollments.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {withdrawing && current ? (
        <EnrollmentWithdrawalDialog
          schoolId={current}
          enrollment={withdrawing}
          onCancel={() => setWithdrawing(undefined)}
          onSaved={() => {
            void enrollments.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {deferring ? (
        <EnrollmentDeferralDialog
          enrollment={deferring}
          onCancel={() => setDeferring(undefined)}
          onSaved={() => {
            void enrollments.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {suspending ? (
        <EnrollmentSuspensionDialog
          enrollment={suspending}
          onCancel={() => setSuspending(undefined)}
          onSaved={() => {
            void enrollments.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {quoting && current ? (
        <CustomQuoteDialog
          schoolId={current}
          onCancel={() => setQuoting(false)}
          onCreated={(quote) => {
            setQuoting(false);
            setNotice(
              `已创建报价：${quote.studentName ?? "学员"} ${quote.amount ?? "—"} 元，确认后可报名。`,
            );
            void quotes.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}
