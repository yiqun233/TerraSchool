import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, App as AntApp, Button, Drawer, Table, Typography } from "antd";
import type { TableColumnsType } from "antd";
import { newRequestId } from "../../shared/ids";
import { LoadingBlock, StatusTag, StateBlock } from "../../shared/ui/Page";
import { errorMessage } from "../shared/commercial";
import { closePublish, formatTime, listPublishes } from "./surveyApi";
import { SurveyResultView } from "./SurveyResultView";
import type { Survey, SurveyPublishView } from "./surveyTypes";
import styles from "./surveys.module.css";

/** 下发记录：查看某份问卷的每次下发、填写链接、关闭与答卷结果。 */
export function SurveyPublishesDrawer({
  open,
  survey,
  canMaintain,
  onClose,
  onChanged,
  onUnauthorized,
}: {
  open: boolean;
  survey: Survey | null;
  canMaintain: boolean;
  onClose: () => void;
  onChanged: () => void;
  onUnauthorized: () => void;
}) {
  const { message, modal } = AntApp.useApp();
  const [resultId, setResultId] = useState<string | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);

  const query = useQuery({
    queryKey: ["survey-publishes", survey?.id],
    queryFn: () => listPublishes(survey!.id),
    enabled: open && !!survey,
  });

  function fillLink(publishId: string) {
    return `${window.location.origin}/surveys/${publishId}`;
  }

  function requestClose(publish: SurveyPublishView) {
    modal.confirm({
      title: "关闭这次下发？",
      content:
        "关闭后答卷人不能再提交；已回收的答卷与统计结果保留，可随时查看或导出。",
      okText: "关闭下发",
      cancelText: "取消",
      onOk: async () => {
        setBusyId(publish.id);
        try {
          await closePublish(publish.id, newRequestId());
          message.success("下发已关闭。");
          await query.refetch();
          onChanged();
        } catch (failure) {
          message.error(errorMessage(failure, onUnauthorized));
        } finally {
          setBusyId(null);
        }
      },
    });
  }

  const columns: TableColumnsType<SurveyPublishView> = [
    {
      title: "版本",
      dataIndex: "version",
      width: 72,
      render: (value: number) => `v${value}`,
    },
    {
      title: "下发范围",
      dataIndex: "targetType",
      width: 160,
      render: (_value, row) =>
        row.targetType === "CLASS"
          ? `班级：${row.className ?? "—"}`
          : row.targetType === "STUDENTS"
            ? `学员名单：${row.studentCount} 人`
            : "全校",
    },
    {
      title: "开放窗口",
      dataIndex: "opensAt",
      width: 220,
      render: (_value, row) =>
        `${formatTime(row.opensAt)} ~ ${formatTime(row.closesAt)}`,
    },
    {
      title: "填写方式",
      dataIndex: "anonymous",
      width: 88,
      render: (value: boolean) => (value ? "匿名" : "实名"),
    },
    {
      title: "状态",
      dataIndex: "status",
      width: 96,
      render: (value: string) =>
        value === "OPEN" ? (
          <StatusTag tone="ok">开放中</StatusTag>
        ) : (
          <StatusTag tone="neutral">已关闭</StatusTag>
        ),
    },
    { title: "答卷", dataIndex: "responseCount", width: 72 },
    {
      title: "填写链接",
      dataIndex: "id",
      width: 200,
      render: (value: string) => (
        <Typography.Text copyable={{ text: fillLink(value) }} code>
          {`/surveys/${value}`}
        </Typography.Text>
      ),
    },
    {
      title: "操作",
      key: "actions",
      width: 150,
      render: (_value, row) => (
        <span className={styles.actions}>
          <Button size="small" onClick={() => setResultId(row.id)}>
            结果
          </Button>
          {canMaintain && row.status === "OPEN" ? (
            <Button
              size="small"
              danger
              loading={busyId === row.id}
              onClick={() => requestClose(row)}
            >
              关闭
            </Button>
          ) : null}
        </span>
      ),
    },
  ];

  return (
    <Drawer
      title={resultId ? "答卷结果" : `下发记录：${survey?.name ?? ""}`}
      open={open}
      size="large"
      onClose={() => {
        setResultId(null);
        onClose();
      }}
    >
      {resultId ? (
        <div className={styles.section}>
          <div className={styles.actions}>
            <Button size="small" onClick={() => setResultId(null)}>
              返回下发记录
            </Button>
          </div>
          <SurveyResultView
            publishId={resultId}
            onUnauthorized={onUnauthorized}
          />
        </div>
      ) : (
        <div className={styles.section}>
          {query.isPending ? <LoadingBlock /> : null}
          {query.isError ? (
            <Alert
              type="error"
              showIcon
              title={errorMessage(query.error, onUnauthorized)}
            />
          ) : null}
          {query.data && query.data.length === 0 ? (
            <StateBlock
              title="还没有下发记录"
              hint="在问卷列表里点“下发”，选择全校或班级、开放时间后即可生成填写链接。"
            />
          ) : null}
          {query.data && query.data.length > 0 ? (
            <Table
              size="small"
              rowKey="id"
              pagination={false}
              columns={columns}
              dataSource={query.data}
              scroll={{ x: 980 }}
            />
          ) : null}
        </div>
      )}
    </Drawer>
  );
}
