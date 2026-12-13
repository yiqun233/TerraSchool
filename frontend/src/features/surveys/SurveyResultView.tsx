import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, App as AntApp, Button } from "antd";
import {
  LoadingBlock,
  StatStrip,
  StateBlock,
  StatusTag,
} from "../../shared/ui/Page";
import { errorMessage } from "../shared/commercial";
import {
  exportFilename,
  exportSummary,
  formatTime,
  getRecipients,
  getSummary,
} from "./surveyApi";
import styles from "./surveys.module.css";

/** 答卷结果：回收份数 + 每题分布/均值 + 导出 CSV（导出会写审计）。 */
export function SurveyResultView({
  publishId,
  onUnauthorized,
}: {
  publishId: string;
  onUnauthorized: () => void;
}) {
  const { message } = AntApp.useApp();
  const [exporting, setExporting] = useState(false);
  const query = useQuery({
    queryKey: ["survey-summary", publishId],
    queryFn: () => getSummary(publishId),
    retry: false,
  });

  if (query.isPending) return <LoadingBlock />;
  if (query.isError)
    return (
      <Alert
        type="error"
        showIcon
        title={errorMessage(query.error, onUnauthorized)}
      />
    );
  const result = query.data;

  async function exportCsv() {
    setExporting(true);
    try {
      const saved = await exportSummary(
        publishId,
        exportFilename(result.surveyName, result.version),
      );
      if (saved) message.success("导出完成；本次导出已写入审计。");
    } finally {
      setExporting(false);
    }
  }

  return (
    <div className={styles.section}>
      <StatStrip
        items={[
          {
            label: "回收份数",
            value: result.responseCount,
            detail: "份有效答卷",
          },
          {
            label: "填写方式",
            value: result.anonymous ? "匿名" : "实名",
            detail: result.anonymous ? "不记录答卷人身份" : "按登录账号记名",
          },
          {
            label: "发布状态",
            value: (
              <StatusTag tone={result.status === "OPEN" ? "ok" : "neutral"}>
                {result.status === "OPEN" ? "开放中" : "已关闭"}
              </StatusTag>
            ),
            detail: `截止 ${formatTime(result.closesAt)}`,
          },
          { label: "版本", value: `v${result.version}`, detail: "题目已固化" },
        ]}
      />
      <div className={styles.actions}>
        <Button
          onClick={() => void exportCsv()}
          loading={exporting}
          disabled={result.responseCount === 0}
        >
          导出 CSV
        </Button>
        <span className={styles.hint}>
          导出为带 BOM 的 CSV，可用 Excel 直接打开；上限 5000 份。
        </span>
      </div>
      {result.targetType === "STUDENTS" ? (
        <RecipientList publishId={publishId} onUnauthorized={onUnauthorized} />
      ) : null}
      {result.responseCount === 0 ? (
        <StateBlock
          title="还没有答卷"
          hint="把这问卷的填写链接发给目标人员，回收后会在这里显示每题分布。"
        />
      ) : (
        <div>
          {result.questions.map((question, index) => {
            const last = index === result.questions.length - 1;
            const max = question.distribution.reduce(
              (best, item) => Math.max(best, item.count),
              0,
            );
            return (
              <div
                key={question.questionId}
                className={`${styles.resultBlock} ${last ? styles.resultBlockLast : ""}`}
              >
                <p className={styles.resultTitle}>
                  {question.seq}. {question.title}
                </p>
                <p className={styles.meta}>
                  作答 {question.answeredCount} 份
                  {question.average != null
                    ? ` · 平均 ${question.average} 分`
                    : ""}
                  {question.type === "TEXT" ? " · 文本题不统计分布" : ""}
                </p>
                {question.distribution.map((item) => {
                  const percent =
                    max === 0 ? 0 : Math.round((item.count * 100) / max);
                  return (
                    <div className={styles.distRow} key={item.code}>
                      <span>{item.label}</span>
                      <span className={styles.bar} aria-hidden>
                        <span
                          className={styles.barFill}
                          style={{ width: `${percent}%` }}
                        />
                      </span>
                      <span>
                        {item.count} 份
                        {question.answeredCount > 0
                          ? ` · ${Math.round(
                              (item.count * 100) / question.answeredCount,
                            )}%`
                          : ""}
                      </span>
                    </div>
                  );
                })}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}

/**
 * 按学员名单下发时的回收名单：谁已答、谁未答。
 * 匿名问卷服务端不记录作答人，全部标为 ANONYMOUS_UNTRACKED，只报回收份数。
 */
function RecipientList({
  publishId,
  onUnauthorized,
}: {
  publishId: string;
  onUnauthorized: () => void;
}) {
  const query = useQuery({
    queryKey: ["survey-recipients", publishId],
    queryFn: () => getRecipients(publishId),
    retry: false,
  });
  if (query.isPending) return <LoadingBlock />;
  if (query.isError)
    return (
      <Alert
        type="error"
        showIcon
        title={errorMessage(query.error, onUnauthorized)}
      />
    );
  const data = query.data;
  return (
    <div>
      <p className={styles.sectionTitle}>回收名单</p>
      <p className={styles.sectionHint}>
        {data.anonymous
          ? `名单 ${data.studentCount} 人，已回收 ${data.responseCount} 份；匿名问卷不记录作答人，无法逐人对应。`
          : `名单 ${data.studentCount} 人，已答 ${data.answeredCount} 人，未答 ${data.studentCount - data.answeredCount} 人。家长代答计入对应学员。`}
      </p>
      <div className={styles.recipientList}>
        {data.students.map((student) => (
          <div className={styles.recipientRow} key={student.studentId}>
            <span className={styles.recipientNo}>{student.studentNo}</span>
            <span>{student.studentName}</span>
            {student.answerState === "ANSWERED" ? (
              <StatusTag tone="ok">
                已答
                {student.answeredAt
                  ? ` · ${formatTime(student.answeredAt)}`
                  : ""}
              </StatusTag>
            ) : student.answerState === "ANONYMOUS_UNTRACKED" ? (
              <StatusTag tone="neutral">匿名不追踪</StatusTag>
            ) : (
              <StatusTag tone="warn">未答</StatusTag>
            )}
          </div>
        ))}
      </div>
    </div>
  );
}
