import { useEffect, useRef, useState } from "react";
import { Alert, Button, Input, Modal, Select, Switch } from "antd";
import { newRequestId } from "../../shared/ids";
import { errorMessage } from "../shared/commercial";
import { createSurvey, getSurvey, updateSurvey } from "./surveyApi";
import type {
  QuestionDraft,
  QuestionInput,
  QuestionType,
  Survey,
  SurveyOption,
  SurveySchoolOption,
} from "./surveyTypes";
import styles from "./surveys.module.css";

const TYPE_OPTIONS: { value: QuestionType; label: string }[] = [
  { value: "SINGLE", label: "单选" },
  { value: "MULTI", label: "多选" },
  { value: "TEXT", label: "文本" },
  { value: "RATING", label: "评分（1-5）" },
];

let questionKeySeed = 0;

function nextQuestionKey() {
  questionKeySeed += 1;
  return `q${questionKeySeed}`;
}

function isChoice(type: QuestionType) {
  return type === "SINGLE" || type === "MULTI";
}

/** 选项编码：A、B、C… 超过 26 个用 O27 这样的兜底，保证 ≤40 字符且唯一。 */
function codeAt(index: number) {
  return index < 26 ? String.fromCharCode(65 + index) : `O${index + 1}`;
}

function nextCode(options: SurveyOption[]) {
  const used = new Set(options.map((option) => option.code));
  for (let index = 0; index < 40; index += 1) {
    const candidate = codeAt(index);
    if (!used.has(candidate)) return candidate;
  }
  return `X${options.length + 1}`;
}

function blankOptions(): SurveyOption[] {
  return [
    { code: "A", label: "" },
    { code: "B", label: "" },
  ];
}

function blankQuestion(): QuestionDraft {
  return {
    key: nextQuestionKey(),
    type: "SINGLE",
    title: "",
    required: true,
    enabled: true,
    options: blankOptions(),
  };
}

function draftOf(survey: Survey): QuestionDraft[] {
  if (survey.questions.length === 0) return [blankQuestion()];
  return survey.questions.map((question) => ({
    key: nextQuestionKey(),
    type: question.type,
    title: question.title,
    required: question.required,
    enabled: question.enabled,
    options: question.options.map((option) => ({ ...option })),
  }));
}

/** 题目编辑器的入参校验：与服务端 questions() 的口径一致，先把明显错误挡在本地。 */
function validate(name: string, questions: QuestionDraft[]): string | null {
  if (!name.trim()) return "请填写问卷名称。";
  if (name.trim().length > 120) return "问卷名称最多 120 个字符。";
  if (questions.length === 0) return "至少保留一道题目。";
  if (questions.length > 50) return "一份问卷最多 50 道题目。";
  for (const [index, question] of questions.entries()) {
    const label = `第 ${index + 1} 题`;
    if (!question.title.trim()) return `${label}请填写题目内容。`;
    if (question.title.trim().length > 200)
      return `${label}的题目最多 200 个字符。`;
    if (!isChoice(question.type)) continue;
    const labels = question.options
      .map((option) => option.label.trim())
      .filter((value) => value.length > 0);
    if (labels.length === 0) return `${label}至少需要一个选项。`;
    if (labels.length > 20) return `${label}最多 20 个选项。`;
    if (labels.some((value) => value.length > 120))
      return `${label}的选项最多 120 个字符。`;
  }
  return null;
}

/** 把编辑态转成请求体：选项编码在保存时定稿，空选项直接丢弃。 */
function toInputs(questions: QuestionDraft[]): QuestionInput[] {
  return questions.map((question) => ({
    type: question.type,
    title: question.title.trim(),
    required: question.required,
    enabled: question.enabled,
    options: isChoice(question.type)
      ? question.options
          .map((option) => ({
            code: option.code,
            label: option.label.trim(),
          }))
          .filter((option) => option.label.length > 0)
      : [],
  }));
}

export function SurveyEditorModal({
  open,
  surveyId,
  schoolId,
  schools,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  open: boolean;
  surveyId?: string;
  schoolId?: string;
  schools: SurveySchoolOption[];
  onClose: () => void;
  onSaved: (survey: Survey) => void;
  onUnauthorized: () => void;
}) {
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");
  const [targetSchool, setTargetSchool] = useState<string | undefined>();
  const [questions, setQuestions] = useState<QuestionDraft[]>([
    blankQuestion(),
  ]);
  const [revision, setRevision] = useState(0);
  const [version, setVersion] = useState(1);
  const [schoolName, setSchoolName] = useState("");
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef<{ fingerprint: string; id: string } | null>(null);

  const maintainable = schools.filter(
    (school) => school.maintainable && school.active,
  );

  useEffect(() => {
    if (!open) return;
    setError("");
    pending.current = null;
    if (!surveyId) {
      setName("");
      setDescription("");
      setQuestions([blankQuestion()]);
      setRevision(0);
      setVersion(1);
      setSchoolName("");
      setTargetSchool(schoolId ?? maintainable[0]?.id);
      return;
    }
    let alive = true;
    setLoading(true);
    void getSurvey(surveyId)
      .then((survey) => {
        if (!alive) return;
        setName(survey.name);
        setDescription(survey.description);
        setQuestions(draftOf(survey));
        setRevision(survey.revision);
        setVersion(survey.version);
        setSchoolName(survey.schoolName);
        setTargetSchool(survey.schoolId);
      })
      .catch((failure: unknown) => {
        if (!alive) return;
        setError(errorMessage(failure, onUnauthorized));
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [open, surveyId]);

  function patchQuestion(index: number, patch: Partial<QuestionDraft>) {
    setQuestions((current) =>
      current.map((question, position) =>
        position === index ? { ...question, ...patch } : question,
      ),
    );
  }

  function changeType(index: number, type: QuestionType) {
    setQuestions((current) =>
      current.map((question, position) => {
        if (position !== index) return question;
        if (isChoice(type))
          return {
            ...question,
            type,
            options:
              question.options.length > 0 ? question.options : blankOptions(),
          };
        return { ...question, type, options: [] };
      }),
    );
  }

  function moveQuestion(index: number, delta: number) {
    const target = index + delta;
    if (target < 0 || target >= questions.length) return;
    setQuestions((current) => {
      const next = [...current];
      const [moved] = next.splice(index, 1);
      next.splice(target, 0, moved);
      return next;
    });
  }

  async function submit() {
    const invalid = validate(name, questions);
    if (invalid) {
      setError(invalid);
      return;
    }
    if (!surveyId && !targetSchool) {
      setError("请选择问卷所属学校。");
      return;
    }
    const inputs = toInputs(questions);
    const fingerprint = JSON.stringify({
      surveyId: surveyId ?? "",
      schoolId: targetSchool ?? "",
      name: name.trim(),
      description: description.trim(),
      questions: inputs,
      revision,
    });
    if (pending.current?.fingerprint !== fingerprint)
      pending.current = { fingerprint, id: newRequestId() };
    const requestId = pending.current.id;
    setBusy(true);
    setError("");
    try {
      const saved = surveyId
        ? await updateSurvey(surveyId, {
            requestId,
            expectedRevision: revision,
            name: name.trim(),
            description: description.trim(),
            questions: inputs,
          })
        : await createSurvey({
            requestId,
            schoolId: targetSchool!,
            name: name.trim(),
            description: description.trim(),
            questions: inputs,
          });
      onSaved(saved);
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open={open}
      title={surveyId ? `编辑问卷 v${version}` : "新建问卷"}
      width={880}
      onCancel={onClose}
      onOk={() => void submit()}
      okText={surveyId ? "保存草稿" : "创建草稿"}
      cancelText="取消"
      confirmLoading={busy}
      closable={!busy}
      mask={{ closable: !busy }}
      cancelButtonProps={{ disabled: busy }}
    >
      <div className={styles.section}>
        {error ? <Alert type="error" showIcon title={error} /> : null}
        {loading ? <p className={styles.hint}>正在读取问卷…</p> : null}
        <div className={styles.fieldGrid}>
          <label>
            <span className={styles.hint}>问卷名称</span>
            <Input
              value={name}
              maxLength={120}
              showCount
              disabled={busy || loading}
              placeholder="例如：秋季学期课程满意度调查"
              onChange={(event) => setName(event.target.value)}
            />
          </label>
          <label>
            <span className={styles.hint}>所属学校</span>
            {surveyId ? (
              <Input value={schoolName} disabled />
            ) : (
              <Select
                value={targetSchool}
                placeholder="选择学校"
                disabled={busy}
                onChange={(value: string) => setTargetSchool(value)}
                options={maintainable.map((school) => ({
                  value: school.id,
                  label: school.name,
                }))}
              />
            )}
          </label>
        </div>
        <label>
          <span className={styles.hint}>问卷说明（会显示在填写页顶部）</span>
          <Input.TextArea
            value={description}
            rows={2}
            maxLength={500}
            showCount
            disabled={busy || loading}
            placeholder="说明本次调查的目的与填写要求"
            onChange={(event) => setDescription(event.target.value)}
          />
        </label>
        <div>
          <p className={styles.sectionTitle}>题目（{questions.length} 道）</p>
          <p className={styles.sectionHint}>
            模板发布后题目不可修改；需要改题请新建版本，历史答卷保留原版本题目快照。
          </p>
        </div>
        <div className={styles.questionList}>
          {questions.map((question, index) => (
            <div className={styles.questionCard} key={question.key}>
              <div className={styles.questionHead}>
                <span className={styles.questionIndex}>第 {index + 1} 题</span>
                <Select
                  size="small"
                  value={question.type}
                  disabled={busy}
                  style={{ width: 116 }}
                  onChange={(value: QuestionType) => changeType(index, value)}
                  options={TYPE_OPTIONS}
                />
                <span className={styles.hint}>必填</span>
                <Switch
                  size="small"
                  checked={question.required}
                  disabled={busy}
                  onChange={(checked: boolean) =>
                    patchQuestion(index, { required: checked })
                  }
                />
                <span className={styles.hint}>启用</span>
                <Switch
                  size="small"
                  checked={question.enabled}
                  disabled={busy}
                  onChange={(checked: boolean) =>
                    patchQuestion(index, { enabled: checked })
                  }
                />
                <span className={styles.questionTools}>
                  <Button
                    size="small"
                    disabled={busy || index === 0}
                    onClick={() => moveQuestion(index, -1)}
                  >
                    上移
                  </Button>
                  <Button
                    size="small"
                    disabled={busy || index === questions.length - 1}
                    onClick={() => moveQuestion(index, 1)}
                  >
                    下移
                  </Button>
                  <Button
                    size="small"
                    danger
                    disabled={busy}
                    onClick={() =>
                      setQuestions((current) =>
                        current.filter((_, position) => position !== index),
                      )
                    }
                  >
                    删除
                  </Button>
                </span>
              </div>
              <Input
                value={question.title}
                maxLength={200}
                disabled={busy}
                placeholder="题目内容，例如：你对本次课程的整体满意度"
                onChange={(event) =>
                  patchQuestion(index, { title: event.target.value })
                }
              />
              {isChoice(question.type) ? (
                <div className={styles.optionList}>
                  {question.options.map((option, optionIndex) => (
                    <div className={styles.optionRow} key={option.code}>
                      <span className={styles.hint}>{option.code}</span>
                      <Input
                        value={option.label}
                        maxLength={120}
                        disabled={busy}
                        placeholder="选项内容"
                        onChange={(event) =>
                          patchQuestion(index, {
                            options: question.options.map((item, position) =>
                              position === optionIndex
                                ? { ...item, label: event.target.value }
                                : item,
                            ),
                          })
                        }
                      />
                      <Button
                        size="small"
                        danger
                        disabled={busy || question.options.length <= 1}
                        onClick={() =>
                          patchQuestion(index, {
                            options: question.options.filter(
                              (_, position) => position !== optionIndex,
                            ),
                          })
                        }
                      >
                        删除
                      </Button>
                    </div>
                  ))}
                  <div>
                    <Button
                      size="small"
                      disabled={busy || question.options.length >= 20}
                      onClick={() =>
                        patchQuestion(index, {
                          options: [
                            ...question.options,
                            { code: nextCode(question.options), label: "" },
                          ],
                        })
                      }
                    >
                      添加选项
                    </Button>
                  </div>
                </div>
              ) : (
                <p className={styles.hint}>
                  {question.type === "RATING"
                    ? "评分题按 1-5 分收集，结果页会自动计算均值与分布。"
                    : "文本题由答卷人自由填写，结果页只统计作答份数。"}
                </p>
              )}
            </div>
          ))}
        </div>
        <div>
          <Button
            block
            type="dashed"
            disabled={busy || questions.length >= 50}
            onClick={() =>
              setQuestions((current) => [...current, blankQuestion()])
            }
          >
            添加题目
          </Button>
        </div>
      </div>
    </Modal>
  );
}
