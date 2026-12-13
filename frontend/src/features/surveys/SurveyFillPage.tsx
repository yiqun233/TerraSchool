import { useState } from "react";
import { useParams } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import { Alert, App as AntApp, Button, Checkbox, Input, Radio } from "antd";
import { useSession } from "../../app/session";
import { digestText } from "../../shared/digest";
import { newRequestId } from "../../shared/ids";
import {
  LoadingBlock,
  Page,
  PageHeader,
  PageState,
  Panel,
  StatusTag,
} from "../../shared/ui/Page";
import { errorMessage } from "../shared/commercial";
import { formatTime, getSurveyForm, submitResponse } from "./surveyApi";
import { SurveyProblem } from "./surveyApi";
import type {
  AnswerDraft,
  AnswerInput,
  SurveyForm,
  SurveyQuestion,
} from "./surveyTypes";
import styles from "./surveys.module.css";

const RATING_OPTIONS = [
  { value: 5, label: "5 分" },
  { value: 4, label: "4 分" },
  { value: 3, label: "3 分" },
  { value: 2, label: "2 分" },
  { value: 1, label: "1 分" },
];

function emptyAnswer(): AnswerDraft {
  return { values: [], text: "", score: null };
}

function scopeText(form: SurveyForm) {
  return form.targetType === "CLASS"
    ? `班级：${form.className ?? "—"}`
    : form.targetType === "STUDENTS"
      ? "指定学员名单"
      : "全校";
}

/** 答卷填写页：/surveys/:publishId。登录用户可填，按发布目标校验可见性。 */
export function SurveyFillPage({
  onUnauthorized: onUnauthorizedProp,
}: { onUnauthorized?: () => void } = {}) {
  const { publishId = "" } = useParams();
  const { permissions, onUnauthorized: sessionUnauthorized } = useSession();
  const onUnauthorized = onUnauthorizedProp ?? sessionUnauthorized;
  const { message } = AntApp.useApp();
  const [answers, setAnswers] = useState<Record<string, AnswerDraft>>({});
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [problem, setProblem] = useState("");
  const [submitted, setSubmitted] = useState(false);
  const [busy, setBusy] = useState(false);

  const query = useQuery({
    queryKey: ["survey-form", publishId],
    queryFn: () => getSurveyForm(publishId),
    enabled: Boolean(publishId),
    retry: false,
  });

  function answerOf(id: string): AnswerDraft {
    return answers[id] ?? emptyAnswer();
  }

  function patchAnswer(id: string, patch: Partial<AnswerDraft>) {
    setAnswers((current) => ({
      ...current,
      [id]: { ...emptyAnswer(), ...current[id], ...patch },
    }));
    setErrors((current) => {
      if (!(id in current)) return current;
      const next = { ...current };
      delete next[id];
      return next;
    });
  }

  if (!publishId)
    return (
      <PageState
        title="问卷"
        stateTitle="填写链接不完整"
        stateHint="请向发出问卷的老师确认完整链接后重新打开。"
      />
    );

  if (query.isPending)
    return (
      <Page>
        <PageHeader title="问卷" description="正在读取问卷内容…" />
        <Panel>
          <LoadingBlock />
        </Panel>
      </Page>
    );

  if (query.isError) {
    const failure = query.error;
    const forbidden =
      failure instanceof SurveyProblem && failure.status === 403;
    return (
      <PageState
        title="问卷"
        stateTitle={forbidden ? "这份问卷不对你的账号开放" : "无法打开这份问卷"}
        stateHint={
          forbidden
            ? "问卷只对目标学校（或班级）的在校人员开放。请确认当前登录账号所属学校，或联系发放问卷的老师。"
            : errorMessage(failure, onUnauthorized)
        }
        action={<Button onClick={() => void query.refetch()}>重新加载</Button>}
      />
    );
  }

  const form = query.data;
  const now = Date.now();
  const opens = new Date(form.opensAt).getTime();
  const closes = new Date(form.closesAt).getTime();
  const questions = form.questions.filter((question) => question.enabled);

  if (submitted || form.submitted)
    return (
      <PageState
        title={form.surveyName}
        description={`${form.schoolName} · ${scopeText(form)}`}
        stateTitle="你已经提交过这份问卷"
        stateHint={`本问卷每个账号只能提交一份，提交时间在 ${formatTime(
          form.opensAt,
        )} 之后。如需修改答案，请联系发放问卷的老师。`}
      />
    );

  if (form.status === "CLOSED" || now > closes)
    return (
      <PageState
        title={form.surveyName}
        description={`${form.schoolName} · ${scopeText(form)}`}
        stateTitle="问卷已关闭"
        stateHint={`本次问卷已在 ${formatTime(
          form.closesAt,
        )} 截止，不能再提交。如仍需反馈，请联系发放问卷的老师重新下发。`}
      />
    );

  if (now < opens)
    return (
      <PageState
        title={form.surveyName}
        description={`${form.schoolName} · ${scopeText(form)}`}
        stateTitle="问卷还未开放"
        stateHint={`开放时间为 ${formatTime(
          form.opensAt,
        )}，届时刷新本页即可填写。`}
        action={<Button onClick={() => void query.refetch()}>刷新</Button>}
      />
    );

  function labelOf(index: number, question: SurveyQuestion) {
    return `第 ${index + 1} 题「${question.title}」`;
  }

  function validateAll() {
    const found: Record<string, string> = {};
    questions.forEach((question, index) => {
      if (!question.required) return;
      const draft = answerOf(question.id);
      const label = labelOf(index, question);
      if (question.type === "SINGLE" && draft.values.length !== 1)
        found[question.id] = `${label}为必填，请选择一个选项。`;
      else if (question.type === "MULTI" && draft.values.length === 0)
        found[question.id] = `${label}为必填，请至少选择一个选项。`;
      else if (question.type === "TEXT" && draft.text.trim().length === 0)
        found[question.id] = `${label}为必填，请填写内容。`;
      else if (question.type === "RATING" && draft.score == null)
        found[question.id] = `${label}为必填，请选择 1-5 分。`;
    });
    return found;
  }

  function toPayload(): AnswerInput[] {
    const payload: AnswerInput[] = [];
    for (const question of questions) {
      const draft = answerOf(question.id);
      if (question.type === "SINGLE" && draft.values.length === 1)
        payload.push({
          questionId: question.id,
          values: [draft.values[0]],
          text: null,
          score: null,
        });
      else if (question.type === "MULTI" && draft.values.length > 0)
        payload.push({
          questionId: question.id,
          values: draft.values,
          text: null,
          score: null,
        });
      else if (question.type === "TEXT" && draft.text.trim().length > 0)
        payload.push({
          questionId: question.id,
          values: null,
          text: draft.text.trim(),
          score: null,
        });
      else if (question.type === "RATING" && draft.score != null)
        payload.push({
          questionId: question.id,
          values: null,
          text: null,
          score: draft.score,
        });
    }
    return payload;
  }

  async function submit() {
    const found = validateAll();
    setErrors(found);
    if (Object.keys(found).length > 0) {
      setProblem("还有必填题目没有完成，请按红色提示补充后再提交。");
      return;
    }
    const payload = toPayload();
    if (payload.length === 0) {
      setProblem("请至少完成一道题目后再提交。");
      return;
    }
    const storageKey = `teraschool.survey-response.${publishId}`;
    const fingerprint = await digestText(JSON.stringify(payload));
    let requestId = "";
    try {
      const stored = localStorage.getItem(storageKey);
      if (stored) {
        const parsed = JSON.parse(stored) as {
          requestId?: string;
          fingerprint?: string;
        };
        if (parsed.requestId && parsed.fingerprint === fingerprint)
          requestId = parsed.requestId;
      }
    } catch {
      requestId = "";
    }
    if (!requestId) {
      requestId = newRequestId();
      localStorage.setItem(
        storageKey,
        JSON.stringify({ requestId, fingerprint }),
      );
    }
    setBusy(true);
    setProblem("");
    try {
      await submitResponse(publishId, { requestId, answers: payload });
      localStorage.removeItem(storageKey);
      setSubmitted(true);
      message.success("答卷已提交，感谢你的反馈。");
    } catch (failure) {
      if (
        failure instanceof SurveyProblem &&
        failure.code === "SURVEY_RESPONSE_DUPLICATE"
      ) {
        localStorage.removeItem(storageKey);
        setSubmitted(true);
      }
      setProblem(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  function renderQuestion(question: SurveyQuestion, index: number) {
    const draft = answerOf(question.id);
    const error = errors[question.id];
    const last = index === questions.length - 1;
    return (
      <div
        key={question.id}
        className={`${styles.fillQuestion} ${last ? styles.fillQuestionLast : ""}`}
      >
        <p className={styles.fillTitle}>
          <span>
            {index + 1}. {question.title}
          </span>
          {question.required ? (
            <span className={styles.requiredMark} aria-label="必填">
              *
            </span>
          ) : (
            <span className={styles.hint}>选填</span>
          )}
        </p>
        {question.type === "SINGLE" ? (
          <Radio.Group
            disabled={busy}
            value={draft.values[0]}
            onChange={(event) =>
              patchAnswer(question.id, {
                values: [event.target.value as string],
              })
            }
            options={question.options.map((option) => ({
              value: option.code,
              label: option.label,
            }))}
          />
        ) : null}
        {question.type === "MULTI" ? (
          <Checkbox.Group
            disabled={busy}
            value={draft.values}
            onChange={(values) =>
              patchAnswer(question.id, { values: values as string[] })
            }
            options={question.options.map((option) => ({
              value: option.code,
              label: option.label,
            }))}
          />
        ) : null}
        {question.type === "RATING" ? (
          <Radio.Group
            disabled={busy}
            value={draft.score ?? undefined}
            onChange={(event) =>
              patchAnswer(question.id, { score: event.target.value as number })
            }
            options={RATING_OPTIONS}
          />
        ) : null}
        {question.type === "TEXT" ? (
          <Input.TextArea
            rows={3}
            maxLength={2000}
            showCount
            disabled={busy}
            value={draft.text}
            placeholder="请填写你的意见或建议"
            onChange={(event) =>
              patchAnswer(question.id, { text: event.target.value })
            }
          />
        ) : null}
        {error ? <p className={styles.fieldError}>{error}</p> : null}
      </div>
    );
  }

  return (
    <Page>
      <PageHeader
        title={form.surveyName}
        description={`${form.schoolName} · ${scopeText(form)} · v${form.version} · 截止 ${formatTime(
          form.closesAt,
        )}`}
        actions={<StatusTag tone="ok">开放中</StatusTag>}
      />
      <Panel head={<h2 className={styles.sectionTitle}>问卷说明</h2>}>
        <p className={styles.meta}>
          {form.description || "请按题目要求作答，带 * 的题目为必填。"}
        </p>
        <p className={styles.meta}>
          开放时间：{formatTime(form.opensAt)} ~ {formatTime(form.closesAt)}
          （上海时间）。
          {form.anonymous
            ? "本次为匿名填写，不记录你的身份，但同一登录账号只能提交一份。"
            : `本次为实名填写，提交后记录你的账号（${
                permissions?.accountId ?? "当前账号"
              }）。`}
        </p>
      </Panel>
      <Panel
        head={
          <h2 className={styles.sectionTitle}>题目（{questions.length} 道）</h2>
        }
        ariaLabel="问卷题目"
        footer={
          <div className={styles.actions}>
            <Button type="primary" loading={busy} onClick={() => void submit()}>
              提交答卷
            </Button>
            <span className={styles.hint}>
              提交后不能再修改；本次填写会记入问卷审计。
            </span>
          </div>
        }
      >
        {problem ? <Alert type="error" showIcon title={problem} /> : null}
        {questions.length === 0 ? (
          <p className={styles.hint}>
            这份问卷没有可填写的题目，请联系发放问卷的老师。
          </p>
        ) : (
          <div className={styles.fillList}>
            {questions.map((question, index) =>
              renderQuestion(question, index),
            )}
          </div>
        )}
      </Panel>
    </Page>
  );
}
