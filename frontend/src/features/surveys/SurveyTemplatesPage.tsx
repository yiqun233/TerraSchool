import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, App as AntApp, Button, Input, Select, Table } from "antd";
import type { TableColumnsType } from "antd";
import { useSession } from "../../app/session";
import { newRequestId } from "../../shared/ids";
import {
  Page,
  PageHeader,
  PageState,
  Panel,
  SimplePager,
  StatStrip,
  StatusTag,
} from "../../shared/ui/Page";
import { errorMessage } from "../shared/commercial";
import { SurveyEditorModal } from "./SurveyEditorModal";
import { SurveyPublishModal } from "./SurveyPublishModal";
import { SurveyPublishesDrawer } from "./SurveyPublishesDrawer";
import {
  archiveSurvey,
  createSurveyVersion,
  formatTime,
  getSurvey,
  listSurveys,
  loadCapabilities,
} from "./surveyApi";
import type { Survey, SurveyRow, SurveyStatus } from "./surveyTypes";
import styles from "./surveys.module.css";

const PAGE_SIZE = 20;

const CREATE_KEY = "new";

function statusTag(status: SurveyStatus) {
  if (status === "DRAFT") return <StatusTag tone="warn">草稿</StatusTag>;
  if (status === "PUBLISHED") return <StatusTag tone="ok">已发布</StatusTag>;
  return <StatusTag tone="neutral">已归档</StatusTag>;
}

/** 设置区“问卷模板”：模板列表、题目编辑、下发、结果与导出。 */
export function SurveyTemplatesPage({
  onUnauthorized: onUnauthorizedProp,
}: { onUnauthorized?: () => void } = {}) {
  const { permissions, onUnauthorized: sessionUnauthorized } = useSession();
  const onUnauthorized = onUnauthorizedProp ?? sessionUnauthorized;
  const { message, modal } = AntApp.useApp();
  const canRead = !!permissions?.grantedActions?.includes("SURVEY_READ");
  const canMaintain =
    !!permissions?.grantedActions?.includes("SURVEY_MAINTAIN");

  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [keywordInput, setKeywordInput] = useState("");
  const [keyword, setKeyword] = useState("");
  const [status, setStatus] = useState<SurveyStatus | "">("");
  const [page, setPage] = useState(0);
  const [editorTarget, setEditorTarget] = useState<string | null>(null);
  const [publishFor, setPublishFor] = useState<Survey | null>(null);
  const [publishesFor, setPublishesFor] = useState<Survey | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);

  const capabilities = useQuery({
    queryKey: ["survey-capabilities"],
    queryFn: loadCapabilities,
    enabled: canRead,
    retry: false,
  });
  const list = useQuery({
    queryKey: ["surveys", schoolId ?? "", keyword, status, page],
    queryFn: () =>
      listSurveys({ schoolId, keyword, status, page, size: PAGE_SIZE }),
    enabled: canRead,
    retry: false,
  });
  const schools = capabilities.data?.schools ?? [];
  const rows = list.error ? [] : (list.data?.items ?? []);

  if (!canRead)
    return (
      <PageState
        title="问卷模板"
        description="配置学校级问卷模板并下发收集反馈。"
        stateTitle="没有问卷模板的查看权限"
        stateHint="这个页面需要“问卷模板查看（SURVEY_READ）”权限。请联系机构管理员在角色里授权。"
      />
    );

  async function openPublish(row: SurveyRow) {
    setBusyId(row.id);
    try {
      setPublishFor(await getSurvey(row.id));
    } catch (failure) {
      message.error(errorMessage(failure, onUnauthorized));
    } finally {
      setBusyId(null);
    }
  }

  async function openPublishes(row: SurveyRow) {
    setBusyId(row.id);
    try {
      setPublishesFor(await getSurvey(row.id));
    } catch (failure) {
      message.error(errorMessage(failure, onUnauthorized));
    } finally {
      setBusyId(null);
    }
  }

  async function createVersion(row: SurveyRow) {
    setBusyId(row.id);
    try {
      const created = await createSurveyVersion(row.id, newRequestId());
      message.success(
        `已新建 v${created.version} 草稿，题目已从上一版本复制，可直接编辑。`,
      );
      setEditorTarget(created.id);
      await list.refetch();
    } catch (failure) {
      message.error(errorMessage(failure, onUnauthorized));
    } finally {
      setBusyId(null);
    }
  }

  function confirmArchive(row: SurveyRow) {
    modal.confirm({
      title: `归档“${row.name}”？`,
      content:
        "归档后不能再修改或下发，已下发的填写链接与历史答卷继续可查；操作会写入审计。",
      okText: "归档",
      okButtonProps: { danger: true },
      cancelText: "取消",
      onOk: async () => {
        setBusyId(row.id);
        try {
          await archiveSurvey(row.id, newRequestId());
          message.success("问卷已归档。");
          await list.refetch();
        } catch (failure) {
          message.error(errorMessage(failure, onUnauthorized));
        } finally {
          setBusyId(null);
        }
      },
    });
  }

  const columns: TableColumnsType<SurveyRow> = [
    {
      title: "问卷名称",
      dataIndex: "name",
      width: 220,
      render: (value: string) => <strong>{value}</strong>,
    },
    { title: "学校", dataIndex: "schoolName", width: 140 },
    {
      title: "状态",
      dataIndex: "status",
      width: 96,
      render: (value: SurveyStatus) => statusTag(value),
    },
    {
      title: "版本",
      dataIndex: "version",
      width: 72,
      render: (value: number) => `v${value}`,
    },
    { title: "题目", dataIndex: "questionCount", width: 64 },
    { title: "下发次数", dataIndex: "publishCount", width: 88 },
    { title: "答卷份数", dataIndex: "responseCount", width: 88 },
    {
      title: "最近更新",
      dataIndex: "updatedAt",
      width: 150,
      render: (value: string | null) => formatTime(value),
    },
    {
      title: "操作",
      key: "actions",
      width: 300,
      render: (_value, row) => (
        <span className={styles.actions}>
          {canMaintain && row.status === "DRAFT" ? (
            <Button
              size="small"
              loading={busyId === row.id}
              onClick={() => setEditorTarget(row.id)}
            >
              编辑
            </Button>
          ) : null}
          {canMaintain && row.status === "PUBLISHED" ? (
            <Button
              size="small"
              loading={busyId === row.id}
              onClick={() => void createVersion(row)}
            >
              新版本
            </Button>
          ) : null}
          {canMaintain && row.status !== "ARCHIVED" ? (
            <Button
              size="small"
              type="primary"
              loading={busyId === row.id}
              disabled={!capabilities.isSuccess}
              onClick={() => void openPublish(row)}
            >
              下发
            </Button>
          ) : null}
          <Button
            size="small"
            loading={busyId === row.id}
            onClick={() => void openPublishes(row)}
          >
            下发记录
          </Button>
          {canMaintain && row.status !== "ARCHIVED" ? (
            <Button
              size="small"
              danger
              loading={busyId === row.id}
              onClick={() => confirmArchive(row)}
            >
              归档
            </Button>
          ) : null}
        </span>
      ),
    },
  ];

  return (
    <Page>
      <PageHeader
        title="问卷模板"
        description="配置学校级问卷模板，下发到全校或班级收集满意度、课程评价等反馈；发布后题目固化，改题需新建版本。"
        actions={
          <div className={styles.actions}>
            {!globalSchool && (
              <Select
                allowClear
                placeholder="全部学校"
                style={{ width: 180 }}
                value={schoolId}
                onChange={(value?: string) => {
                  setSchoolId(value);
                  setPage(0);
                }}
                options={schools.map((school) => ({
                  value: school.id,
                  label: school.name,
                }))}
              />
            )}
            <Button
              type="primary"
              disabled={!canMaintain}
              onClick={() => setEditorTarget(CREATE_KEY)}
            >
              新建问卷
            </Button>
          </div>
        }
      />
      <StatStrip
        items={[
          {
            label: "可查看学校",
            value: schools.length,
            detail: "有问卷查看权限的学校",
          },
          {
            label: "本页问卷",
            value: rows.length,
            detail: list.data?.hasMore ? "还有下一页" : "已到最后一页",
          },
          {
            label: "本页已发布",
            value: rows.filter((row) => row.status === "PUBLISHED").length,
            detail: "已固化版本，可反复下发",
          },
          {
            label: "本页回收答卷",
            value: rows.reduce((sum, row) => sum + row.responseCount, 0),
            detail: "按本页问卷累计",
          },
        ]}
      />
      <Panel
        head={<h2 className={styles.sectionTitle}>问卷列表</h2>}
        headEnd={
          <div className={styles.filters}>
            <Input
              allowClear
              placeholder="按名称搜索"
              style={{ width: 200 }}
              value={keywordInput}
              onChange={(event) => setKeywordInput(event.target.value)}
              onPressEnter={() => {
                setKeyword(keywordInput);
                setPage(0);
              }}
            />
            <Select
              style={{ width: 132 }}
              value={status}
              onChange={(value: SurveyStatus | "") => {
                setStatus(value);
                setPage(0);
              }}
              options={[
                { value: "", label: "全部状态" },
                { value: "DRAFT", label: "草稿" },
                { value: "PUBLISHED", label: "已发布" },
                { value: "ARCHIVED", label: "已归档" },
              ]}
            />
            <Button
              onClick={() => {
                if (keyword === keywordInput && page === 0) void list.refetch();
                setKeyword(keywordInput);
                setPage(0);
              }}
            >
              查询
            </Button>
          </div>
        }
        footer={
          <div className={styles.actions}>
            <SimplePager
              page={page}
              hasMore={!!list.data?.hasMore}
              disabled={list.isFetching}
              onPrev={() => setPage((current) => Math.max(0, current - 1))}
              onNext={() => setPage((current) => current + 1)}
            />
          </div>
        }
      >
        {list.isError ? (
          <Alert
            type="error"
            showIcon
            title={errorMessage(list.error, onUnauthorized)}
            action={<Button onClick={() => void list.refetch()}>重试</Button>}
          />
        ) : null}
        {capabilities.isError ? (
          <Alert
            type="warning"
            showIcon
            title="学校与班级列表读取失败"
            action={
              <Button onClick={() => void capabilities.refetch()}>重试</Button>
            }
          />
        ) : null}
        <Table<SurveyRow>
          size="small"
          rowKey="id"
          loading={list.isPending}
          pagination={false}
          columns={columns}
          dataSource={rows}
          scroll={{ x: 1200 }}
          locale={{
            emptyText: list.isPending
              ? "正在加载…"
              : "还没有问卷模板。点右上角“新建问卷”配置第一份问卷。",
          }}
        />
      </Panel>
      <SurveyEditorModal
        open={editorTarget != null}
        surveyId={
          editorTarget === CREATE_KEY ? undefined : (editorTarget ?? undefined)
        }
        schoolId={schoolId}
        schools={schools}
        onClose={() => setEditorTarget(null)}
        onSaved={(saved) => {
          message.success(
            saved.status === "DRAFT"
              ? `已保存草稿“${saved.name}”v${saved.version}。`
              : `已保存“${saved.name}”。`,
          );
          setEditorTarget(null);
          void list.refetch();
        }}
        onUnauthorized={onUnauthorized}
      />
      <SurveyPublishModal
        open={publishFor != null}
        survey={publishFor}
        schools={schools}
        onClose={() => setPublishFor(null)}
        onPublished={(published) => {
          const survey = publishFor;
          setPublishFor(null);
          message.success({
            content: `已下发：填写链接 /surveys/${published.id}`,
            duration: 6,
          });
          if (survey) setPublishesFor(survey);
          void list.refetch();
        }}
        onUnauthorized={onUnauthorized}
      />
      <SurveyPublishesDrawer
        open={publishesFor != null}
        survey={publishesFor}
        canMaintain={canMaintain}
        onClose={() => setPublishesFor(null)}
        onChanged={() => void list.refetch()}
        onUnauthorized={onUnauthorized}
      />
    </Page>
  );
}
