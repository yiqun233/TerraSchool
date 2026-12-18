import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Input,
  Select,
  Space,
  Switch,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { Page, PageHeader, PageState, Toolbar } from "../../shared/ui/Page";

type MigrationReport = components["schemas"]["MigrationReport"];
type MigrationIssue = components["schemas"]["MigrationIssue"];
type OpeningReport = components["schemas"]["OpeningImportHttpResponse"];
type Reconciliation = components["schemas"]["OpeningReconciliation"];

const STUDENT_HELP =
  "每行：旧主键,学员号,姓名,性别(MALE/FEMALE/UNKNOWN),生日,证件号,电话,联系人,联系人电话";
const RECEIPT_HELP = "每行：旧主键,学员号,金额,方式,收款日期";

/**
 * 旧库迁移控制台：暂存与干跑可用，旧主体确认导入暂时停用。
 */
export function MigrationConsole({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const schools = useQuery({
    queryKey: ["migration-schools"],
    queryFn: async ({ signal }) => {
      // 迁移页复用学员能力里的学校列表；真正的写权限由服务端 MIGRATION_MANAGE 校验。
      const { data, response } = await api.GET("/api/archive/capabilities", {
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取学校范围");
      return data;
    },
  });
  const options = schools.data?.maintainableSchools ?? [];
  const current = schoolId ?? options[0]?.id;
  const canManage =
    !!current && options.some((option) => option.id === current);
  const [studentCsv, setStudentCsv] = useState("");
  const [receiptCsv, setReceiptCsv] = useState("");
  const [report, setReport] = useState<MigrationReport | null>(null);
  const [openingCsv, setOpeningCsv] = useState("");
  const [batchId, setBatchId] = useState(() => `open-${Date.now()}`);
  const [openingDate, setOpeningDate] = useState("");
  const [dryRun, setDryRun] = useState(true);
  const [openingReport, setOpeningReport] = useState<OpeningReport | null>(
    null,
  );
  const [reconciliation, setReconciliation] = useState<Reconciliation | null>(
    null,
  );
  const [error, setError] = useState("");
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);

  function parse(text: string): string[][] {
    return text
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line.length > 0 && !line.startsWith("#"))
      .map((line) => line.split(",").map((cell) => cell.trim()));
  }

  /** 把 CSV 转成暂存契约；列数不足时留空，由服务端校验。 */
  function payload() {
    const students = parse(studentCsv).map((cells) => ({
      legacyId: cells[0],
      studentNo: cells[1],
      name: cells[2],
      sex: cells[3] || "UNKNOWN",
      birthday: cells[4] || undefined,
      certCode: cells[5] || undefined,
      phone: cells[6] || undefined,
      contactName: cells[7] || undefined,
      contactPhone: cells[8] || undefined,
    }));
    const receipts = parse(receiptCsv).map((cells) => ({
      legacyId: cells[0],
      studentNo: cells[1],
      amount: cells[2],
      method: cells[3] || "CASH",
      occurredOn: cells[4],
    }));
    return { students, receipts };
  }

  /** 期初导入：学员号,金额,课时,已消耗金额；逐行返回结果。 */
  async function importOpenings() {
    if (!current || !canManage || busy) {
      setError("请先选择学校");
      return;
    }
    if (!batchId.trim()) {
      setError("请填写批次号");
      return;
    }
    if (!openingDate) {
      setError("请选择期初日期；同一批次重试时必须保持日期一致。");
      return;
    }
    const rows = parse(openingCsv).map((cells) => ({
      studentNo: cells[0],
      amount: cells[1] || "0",
      hours: cells[2] || "0",
      consumedAmount: cells[3] || "0",
    }));
    if (rows.length === 0) {
      setError("请先填写期初导入行");
      return;
    }
    setBusy(true);
    setError("");
    setMessage("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST("/api/migration/openings", {
        params: { query: { schoolId: current! } },
        headers: { [token.headerName!]: token.token! },
        body: {
          batchId,
          occurredOn: openingDate,
          reason: "旧库期初迁移",
          rows,
          dryRun,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setError(
          response.status === 409
            ? "批次冲突或历史批次待核验：请核对批次号、日期与完整原始清单；勿重复导入已成功行。"
            : "期初导入失败：请核对权限、学员号与金额格式。",
        );
        return;
      }
      const imported = data as OpeningReport;
      setOpeningReport(imported);
      setMessage(
        `期初导入${imported.mode === "DRY_RUN" ? "干跑" : "完成"}：成功 ${imported.ok}、跳过 ${imported.skipped}、失败 ${imported.failed}`,
      );
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  /** 按批次对账：应有值 vs 系统当前实际值。 */
  async function reconcile() {
    if (!current || !canManage || busy) {
      setError("请先选择学校");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const { data, response } = await api.GET(
        "/api/migration/openings/reconciliation",
        {
          params: { query: { schoolId: current!, batchId } },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setError("对账失败：请核对批次号与权限。");
        return;
      }
      setReconciliation(data);
    } catch {
      setError("对账请求失败，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function call(path: string, body?: unknown) {
    if (!current || !canManage || busy) {
      setError("请先选择学校");
      return;
    }
    setBusy(true);
    setError("");
    setMessage("");
    try {
      const token = await csrf();
      const request =
        path === "/api/migration/staging"
          ? api.POST("/api/migration/staging", {
              params: { query: { schoolId: current! } },
              headers: { [token.headerName!]: token.token! },
              body: body as never,
            })
          : api.POST("/api/migration/commit", {
              params: { query: { schoolId: current! } },
              headers: { [token.headerName!]: token.token! },
            });
      const { data, response } = await request;
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setError("操作失败：请核对迁移权限与 CSV 格式。");
        return;
      }
      setReport(data);
      setMessage(
        path === "/api/migration/commit" ? "已确认导入" : "已装载暂存并干跑",
      );
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  if (schools.isPending)
    return (
      <PageState
        title="数据迁移"
        description="正在确认当前账号可迁移的学校范围…"
        loading
      />
    );
  if (schools.error)
    return (
      <PageState
        title="数据迁移"
        stateTitle="无法读取迁移学校范围"
        stateHint={schools.error.message}
        action={<Button onClick={() => void schools.refetch()}>重试</Button>}
      />
    );
  if (options.length === 0)
    return (
      <PageState
        title="数据迁移"
        stateTitle="当前范围内没有可迁移的学校"
        stateHint="需要学校维护范围与迁移权限；请联系机构管理员开通。"
      />
    );

  return (
    <Page>
      <PageHeader
        title="数据迁移"
        description="旧库数据先暂存与干跑，核对差异后再确认导入。确认导入在受控样本验证完成前保持关闭，不会因页面操作绕过。"
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="迁移学校"
            style={{ width: 220 }}
            value={current}
            options={options.map((item) => ({
              value: item.id!,
              label: item.name!,
            }))}
            disabled={busy}
            onChange={(value) => {
              setSchoolId(value);
              setReport(null);
              setOpeningReport(null);
              setReconciliation(null);
              setError("");
              setMessage("");
              setStudentCsv("");
              setReceiptCsv("");
              setOpeningCsv("");
              setOpeningDate("");
              setDryRun(true);
              setBatchId("open-" + Date.now());
            }}
            placeholder="选择学校"
          />
        )}
        <Typography.Text type="secondary">
          暂存与干跑可用；确认导入待受控导入验证完成后开放
        </Typography.Text>
      </Toolbar>
      {!canManage ? (
        <Alert
          title="当前账号只能查看"
          description="当前学校不在可迁移范围内，请切换学校或联系管理员。"
          type="info"
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {message ? <Alert title={message} type="success" showIcon /> : null}
      <Card size="small" title="学员暂存" style={{ marginTop: 12 }}>
        <Typography.Text type="secondary">{STUDENT_HELP}</Typography.Text>
        <Input.TextArea
          aria-label="学员 CSV"
          rows={4}
          value={studentCsv}
          onChange={(event) => {
            setStudentCsv(event.target.value);
            setMessage("");
            setReport(null);
          }}
          disabled={!canManage || busy}
          placeholder="S-1,L0001,张三,FEMALE,2014-05-06,110101201405061234,13900001111,张妈妈,13900002222"
        />
      </Card>
      <Card size="small" title="收款暂存" style={{ marginTop: 12 }}>
        <Typography.Text type="secondary">{RECEIPT_HELP}</Typography.Text>
        <Input.TextArea
          aria-label="收款 CSV"
          rows={3}
          value={receiptCsv}
          onChange={(event) => {
            setReceiptCsv(event.target.value);
            setMessage("");
            setReport(null);
          }}
          disabled={!canManage || busy}
          placeholder="R-1,L0001,1000.00,CASH,2026-01-10"
        />
      </Card>
      <Space wrap style={{ marginTop: 12 }}>
        <Button
          onClick={() => void call("/api/migration/staging", payload())}
          loading={busy}
          disabled={!canManage || busy}
        >
          装载并干跑
        </Button>
        <Button
          type="primary"
          onClick={() => void call("/api/migration/commit")}
          loading={busy}
          disabled
        >
          确认导入
        </Button>
        <Typography.Text type="secondary">
          暂存和干跑可用；旧库确认导入暂时停用，待受控导入及真实样本验证完成后开放。
        </Typography.Text>
      </Space>
      <Card
        size="small"
        title="期初导入（历史余额与已消耗课时）"
        style={{ marginTop: 12 }}
      >
        <Typography.Text type="secondary">
          每行：学员号,金额,课时,已消耗金额（金额可空，课时可空；批次号相同重跑不会重复导入）
        </Typography.Text>
        <Space wrap style={{ marginTop: 8 }}>
          <Input
            aria-label="批次号"
            style={{ width: 200 }}
            value={batchId}
            onChange={(event) => {
              setBatchId(event.target.value);
              setReconciliation(null);
              setOpeningReport(null);
            }}
            disabled={!canManage || busy}
          />
          <Input
            aria-label="期初日期"
            type="date"
            value={openingDate}
            onChange={(event) => {
              setOpeningDate(event.target.value);
              setMessage("");
              setOpeningReport(null);
              setReconciliation(null);
            }}
            disabled={!canManage || busy}
          />
          <Space>
            <Switch
              checked={dryRun}
              onChange={(value) => {
                setDryRun(value);
                setOpeningReport(null);
                setMessage("");
              }}
              disabled={!canManage || busy}
              aria-label="干跑"
            />
            <Typography.Text>
              {dryRun ? "干跑（不写库）" : "实际导入"}
            </Typography.Text>
          </Space>
        </Space>
        <Input.TextArea
          aria-label="期初 CSV"
          rows={3}
          style={{ marginTop: 8 }}
          value={openingCsv}
          onChange={(event) => {
            setOpeningCsv(event.target.value);
            setMessage("");
            setOpeningReport(null);
            setReconciliation(null);
          }}
          disabled={!canManage || busy}
          placeholder="L0001,500.00,4.00,400.00"
        />
        <Button
          style={{ marginTop: 8 }}
          type="primary"
          onClick={() => void importOpenings()}
          loading={busy}
          disabled={
            !canManage ||
            busy ||
            !batchId.trim() ||
            !openingDate ||
            !openingCsv.trim()
          }
        >
          导入期初
        </Button>
        <Button
          style={{ marginLeft: 8, marginTop: 8 }}
          disabled={!canManage || !batchId.trim() || busy}
          onClick={() => void reconcile()}
          loading={busy}
        >
          按批次对账
        </Button>
        {openingReport ? (
          <Table
            scroll={{ x: 840 }}
            style={{ marginTop: 8 }}
            rowKey="sourceRowNumber"
            size="small"
            dataSource={(openingReport.rows ?? []).map((row, index) => ({
              ...row,
              sourceRowNumber: index + 1,
            }))}
            pagination={false}
            columns={[
              { title: "源行号", dataIndex: "sourceRowNumber" },
              { title: "学员号", dataIndex: "studentNo" },
              { title: "结果", dataIndex: "status" },
              { title: "说明", dataIndex: "detail" },
            ]}
          />
        ) : null}
      </Card>
      {reconciliation ? (
        <Card
          size="small"
          title={`对账结果（批次 ${reconciliation.batchId}）`}
          style={{ marginTop: 12 }}
        >
          <p>
            {reconciliation.completeness === "COMPLETE"
              ? "本批清单已处理完毕；仍须检查各行差异。"
              : reconciliation.completeness === "INCOMPLETE"
                ? "本批仍有失败或待处理行。外部条件修复后可按原清单重试；若源行内容有误，应仅将失败行更正后新建批次，勿重复导入成功行。原批次仍保留未完成状态。"
                : "历史批次缺少完整清单，请对照原始数据人工核验。"}
          </p>
          <Space wrap>
            <span>
              行数 {reconciliation.rows}，对上 {reconciliation.matched}，差异{" "}
              {reconciliation.mismatched}
            </span>
            <span>
              金额：应有 {reconciliation.expectedAmount ?? "待核算"} / 实际{" "}
              {reconciliation.actualAmount}
            </span>
            <span>
              课时：应有 {reconciliation.expectedHours ?? "待核算"} / 实际{" "}
              {reconciliation.actualHours}
            </span>
          </Space>
          <Table
            scroll={{ x: 940 }}
            rowKey={(row: { studentNo?: string; rowNumber?: number }) =>
              row.rowNumber == null
                ? `历史-${row.studentNo}`
                : String(row.rowNumber)
            }
            size="small"
            style={{ marginTop: 8 }}
            dataSource={reconciliation.details ?? []}
            pagination={false}
            columns={[
              { title: "源行号", dataIndex: "rowNumber" },
              { title: "学员号", dataIndex: "studentNo" },
              { title: "应有金额", dataIndex: "expectedAmount" },
              { title: "实际金额", dataIndex: "actualAmount" },
              { title: "金额差", dataIndex: "amountDiff" },
              { title: "应有课时", dataIndex: "expectedHours" },
              { title: "实际课时", dataIndex: "actualHours" },
              { title: "目标报名", dataIndex: "enrollmentId" },
              { title: "应有消费", dataIndex: "expectedConsumedAmount" },
              { title: "实际消费", dataIndex: "actualConsumedAmount" },
              { title: "消费差", dataIndex: "consumedAmountDiff" },
              { title: "结果", dataIndex: "status" },
              { title: "说明", dataIndex: "detail" },
            ]}
          />
        </Card>
      ) : null}
      {report ? (
        <Card
          size="small"
          title={`对账结果（${report.mode === "COMMIT" ? "已确认" : "干跑"}）`}
          style={{ marginTop: 12 }}
        >
          <Space wrap>
            <span>
              学员：暂存 {report.studentsStaged}，已导入{" "}
              {report.studentsImported}，待导入 {report.studentsPending}
            </span>
            <span>
              收款金额：暂存 {report.stagedReceiptTotal}，已导入{" "}
              {report.importedReceiptTotal}
            </span>
          </Space>
          <Table
            scroll={{ x: 800 }}
            rowKey={(issue: MigrationIssue) =>
              `${issue.kind}-${issue.key}-${issue.detail}`
            }
            size="small"
            style={{ marginTop: 8 }}
            dataSource={report.issues ?? []}
            pagination={false}
            columns={[
              { title: "类型", dataIndex: "kind" },
              { title: "旧主键", dataIndex: "key" },
              { title: "说明", dataIndex: "detail" },
            ]}
            locale={{ emptyText: "没有差异" }}
          />
        </Card>
      ) : null}
    </Page>
  );
}
