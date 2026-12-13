import { useEffect, useRef, useState } from "react";
import { Alert, Input, Modal, Radio, Select, Switch } from "antd";
import { newRequestId } from "../../shared/ids";
import { errorMessage } from "../shared/commercial";
import { defaultOpenWindow, fromLocalInput, publishSurvey } from "./surveyApi";
import type { PublishStudentOption } from "./surveyApi";
import { searchPublishStudents } from "./surveyApi";
import type {
  Survey,
  SurveyPublishView,
  SurveySchoolOption,
  TargetType,
} from "./surveyTypes";
import styles from "./surveys.module.css";

/** 下发问卷：选目标（全校/班级/指定学员名单）、开放窗口与是否匿名。 */
export function SurveyPublishModal({
  open,
  survey,
  schools,
  onClose,
  onPublished,
  onUnauthorized,
}: {
  open: boolean;
  survey: Survey | null;
  schools: SurveySchoolOption[];
  onClose: () => void;
  onPublished: (publish: SurveyPublishView) => void;
  onUnauthorized: () => void;
}) {
  const [targetType, setTargetType] = useState<TargetType>("SCHOOL");
  const [classId, setClassId] = useState<string | undefined>();
  const [studentIds, setStudentIds] = useState<string[]>([]);
  const [studentOptions, setStudentOptions] = useState<PublishStudentOption[]>(
    [],
  );
  const [opensAt, setOpensAt] = useState("");
  const [closesAt, setClosesAt] = useState("");
  const [anonymous, setAnonymous] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef<{ fingerprint: string; id: string } | null>(null);

  const school = schools.find((item) => item.id === survey?.schoolId);
  const classes = school?.classes ?? [];

  useEffect(() => {
    if (!open) return;
    const range = defaultOpenWindow();
    setTargetType("SCHOOL");
    setClassId(undefined);
    setStudentIds([]);
    setStudentOptions([]);
    setOpensAt(range.opensAt);
    setClosesAt(range.closesAt);
    setAnonymous(false);
    setError("");
    pending.current = null;
  }, [open, survey?.id]);

  async function loadStudents(search: string) {
    if (!school) return;
    try {
      setStudentOptions(await searchPublishStudents(school.id, search));
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    }
  }

  async function submit() {
    if (!survey) return;
    if (!opensAt || !closesAt) {
      setError("请填写开放起止时间。");
      return;
    }
    const opens = new Date(fromLocalInput(opensAt));
    const closes = new Date(fromLocalInput(closesAt));
    if (Number.isNaN(opens.getTime()) || Number.isNaN(closes.getTime())) {
      setError("开放时间格式不正确，请重新选择。");
      return;
    }
    if (closes.getTime() <= opens.getTime()) {
      setError("结束时间必须晚于开始时间。");
      return;
    }
    if (targetType === "CLASS" && !classId) {
      setError("下发到班级时必须选择班级。");
      return;
    }
    if (targetType === "STUDENTS" && studentIds.length === 0) {
      setError("按学员名单下发时至少要选择一名学员。");
      return;
    }
    const body = {
      targetType,
      classId: targetType === "CLASS" ? classId! : null,
      studentIds: targetType === "STUDENTS" ? studentIds : [],
      opensAt: fromLocalInput(opensAt),
      closesAt: fromLocalInput(closesAt),
      anonymous,
    };
    const fingerprint = JSON.stringify({ surveyId: survey.id, ...body });
    if (pending.current?.fingerprint !== fingerprint)
      pending.current = { fingerprint, id: newRequestId() };
    setBusy(true);
    setError("");
    try {
      const published = await publishSurvey(survey.id, {
        requestId: pending.current.id,
        ...body,
      });
      onPublished(published);
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open={open}
      title={
        survey ? `下发问卷：${survey.name} v${survey.version}` : "下发问卷"
      }
      width={560}
      onCancel={onClose}
      onOk={() => void submit()}
      okText="确认下发"
      cancelText="取消"
      confirmLoading={busy}
      closable={!busy}
      mask={{ closable: !busy }}
      cancelButtonProps={{ disabled: busy }}
    >
      <div className={styles.section}>
        {error ? <Alert type="error" showIcon title={error} /> : null}
        <div>
          <p className={styles.hint}>下发范围</p>
          <Radio.Group
            value={targetType}
            disabled={busy}
            onChange={(event) =>
              setTargetType(event.target.value as TargetType)
            }
            options={[
              { value: "SCHOOL", label: "全校" },
              { value: "CLASS", label: "指定班级" },
              { value: "STUDENTS", label: "指定学员" },
            ]}
          />
        </div>
        {targetType === "CLASS" ? (
          <div>
            <p className={styles.hint}>班级</p>
            {classes.length === 0 ? (
              <Alert
                type="warning"
                showIcon
                title="该校还没有班级，只能下发到全校。"
              />
            ) : (
              <Select
                style={{ width: "100%" }}
                value={classId}
                disabled={busy}
                placeholder="选择班级"
                onChange={(value: string) => setClassId(value)}
                options={classes.map((item) => ({
                  value: item.id,
                  label: item.name,
                }))}
              />
            )}
          </div>
        ) : null}
        {targetType === "STUDENTS" ? (
          <div>
            <p className={styles.hint}>学员名单（最多 500 人）</p>
            <Select
              mode="multiple"
              style={{ width: "100%" }}
              value={studentIds}
              disabled={busy}
              placeholder="按学号或姓名搜索学员"
              filterOption={false}
              onSearch={(value: string) => void loadStudents(value)}
              onChange={(values: string[]) => setStudentIds(values)}
              options={studentOptions.map((item) => ({
                value: item.id,
                label: `${item.studentNo} ${item.name}`,
              }))}
            />
            <p className={styles.hint}>
              名单内学员与其家长可填写；匿名问卷不记录作答人，只统计份数。
            </p>
          </div>
        ) : null}
        <div className={styles.fieldGrid}>
          <label>
            <span className={styles.hint}>开放开始时间</span>
            <Input
              type="datetime-local"
              value={opensAt}
              disabled={busy}
              onChange={(event) => setOpensAt(event.target.value)}
            />
          </label>
          <label>
            <span className={styles.hint}>开放结束时间</span>
            <Input
              type="datetime-local"
              value={closesAt}
              disabled={busy}
              onChange={(event) => setClosesAt(event.target.value)}
            />
          </label>
        </div>
        <div className={styles.actions}>
          <Switch
            checked={anonymous}
            disabled={busy}
            onChange={(checked: boolean) => setAnonymous(checked)}
          />
          <span className={styles.hint}>
            匿名填写：不记录答卷人身份，但同一登录账号仍只能提交一份。
          </span>
        </div>
        <p className={styles.meta}>
          下发后系统会生成填写链接；本版本题目已固化，之后改题需要新建版本。开放窗口（上海时间）：
          {opensAt || "—"} 起，{closesAt || "—"} 止。
        </p>
      </div>
    </Modal>
  );
}
